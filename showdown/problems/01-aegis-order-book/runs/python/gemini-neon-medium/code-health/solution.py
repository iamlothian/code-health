"""Aegis Limit Order Book & Continuous Clearing Engine."""

from __future__ import annotations

import heapq
import sys
from collections import deque
from collections.abc import Iterator
from dataclasses import dataclass, field

SIDE_BUY = "BUY"
SIDE_SELL = "SELL"

TYPE_LIMIT = "LIMIT"
TYPE_MARKET = "MARKET"
TYPE_IOC = "IOC"
TYPE_FOK = "FOK"
TYPE_ICEBERG = "ICEBERG"
TYPE_STOP_LIMIT = "STOP_LIMIT"

STP_NONE = "NONE"
STP_CANCEL_NEWEST = "CANCEL_NEWEST"
STP_CANCEL_OLDEST = "CANCEL_OLDEST"

RISK_CHECKED_TYPES = frozenset({TYPE_LIMIT, TYPE_ICEBERG, TYPE_STOP_LIMIT})


@dataclass(frozen=True, slots=True)
class PlaceRequest:
    """Immutable incoming order parameters for matching or resting."""

    order_id: int
    account: str
    symbol: str
    side: str
    order_type: str
    price: int
    qty: int
    extra: int
    stp: str


@dataclass(slots=True)
class Order:
    """Active resting LIMIT or ICEBERG order on a symbol book."""

    order_id: int
    account: str
    symbol: str
    side: str
    order_type: str
    price: int
    visible_qty: int
    hidden_qty: int
    display_qty: int
    stp: str
    prio: int
    active: bool = True

    @property
    def total_qty(self) -> int:
        """Return total remaining quantity including hidden reserve."""
        return self.visible_qty + self.hidden_qty

    def to_modify_request(self, new_price: int, new_qty: int) -> PlaceRequest:
        """Build a re-entry PlaceRequest for a priority-resetting MODIFY."""
        return PlaceRequest(
            self.order_id, self.account, self.symbol, self.side,
            self.order_type, new_price, new_qty, self.display_qty, self.stp,
        )


@dataclass(slots=True)
class StopOrder:
    """Pending untriggered STOP_LIMIT order."""

    order_id: int
    account: str
    symbol: str
    side: str
    price: int
    qty: int
    stop_price: int
    stp: str
    prio: int
    active: bool = True

    def to_limit_request(self) -> PlaceRequest:
        """Build a standard LIMIT PlaceRequest when this stop triggers."""
        return PlaceRequest(
            self.order_id, self.account, self.symbol, self.side,
            TYPE_LIMIT, self.price, self.qty, 0, self.stp,
        )


@dataclass(slots=True)
class SymbolStats:
    """Cumulative trade statistics for a single symbol."""

    trade_count: int = 0
    total_vol: int = 0
    total_notional: int = 0
    last_trade_price: int | None = None

    def record_trade(self, exec_price: int, fill_qty: int) -> None:
        """Update cumulative trade statistics after a fill."""
        self.trade_count += 1
        self.total_vol += fill_qty
        self.total_notional += fill_qty * exec_price
        self.last_trade_price = exec_price


@dataclass(slots=True)
class MatchOutcome:
    """Summary of an aggressive matching pass."""

    remaining_qty: int
    cancelled_by_stp: bool
    min_trade_price: int | None
    max_trade_price: int | None


@dataclass(slots=True)
class PriceLevel:
    """FIFO queue and visible depth aggregate for one price point."""

    queue: deque[tuple[Order, int]]
    total_visible: int = 0
    active_count: int = 0


class RiskLedger:
    """Tracks per-account open notional exposure and risk limits."""

    def __init__(self) -> None:
        self._limits: dict[str, int] = {}
        self._open_notional: dict[str, int] = {}

    def set_limit(self, account: str, max_notional: int) -> None:
        """Configure or update an account's maximum open notional."""
        self._limits[account] = max_notional

    def can_accept(self, account: str, delta_notional: int) -> bool:
        """Return True if adding delta_notional stays within account limit."""
        limit = self._limits.get(account)
        if limit is None:
            return True
        return self._open_notional.get(account, 0) + delta_notional <= limit

    def add_notional(self, account: str, amount: int) -> None:
        """Increase an account's tracked open notional."""
        self._open_notional[account] = self._open_notional.get(account, 0) + amount

    def release_notional(self, account: str, amount: int) -> None:
        """Decrease an account's tracked open notional."""
        self._open_notional[account] = self._open_notional.get(account, 0) - amount


class SideBook:
    """One side (bids or asks) of a symbol's limit order book."""

    def __init__(self, is_bid: bool) -> None:
        self._sign = -1 if is_bid else 1
        self._levels: dict[int, PriceLevel] = {}
        self._heap: list[int] = []
        self.open_count = 0

    def add_order(self, order: Order) -> None:
        """Insert a resting order at its price level's FIFO tail."""
        level = self._levels.get(order.price)
        if level is None:
            level = PriceLevel(queue=deque())
            self._levels[order.price] = level
            heapq.heappush(self._heap, self._sign * order.price)
        level.queue.append((order, order.prio))
        level.total_visible += order.visible_qty
        level.active_count += 1
        self.open_count += 1

    def remove_order(self, order: Order) -> None:
        """Lazily remove an active resting order from its price level."""
        order.active = False
        level = self._levels[order.price]
        level.total_visible -= order.visible_qty
        level.active_count -= 1
        self.open_count -= 1
        if level.active_count == 0:
            del self._levels[order.price]

    def reduce_visible(self, order: Order, fill_qty: int) -> None:
        """Reduce visible quantity of an active resting order after a fill."""
        order.visible_qty -= fill_qty
        self._levels[order.price].total_visible -= fill_qty

    def replenish_iceberg(self, order: Order, new_prio: int) -> None:
        """Replenish an iceberg's visible slice and move it to the FIFO tail."""
        replenish = min(order.display_qty, order.hidden_qty)
        order.visible_qty = replenish
        order.hidden_qty -= replenish
        order.prio = new_prio
        level = self._levels[order.price]
        level.total_visible += replenish
        level.queue.append((order, new_prio))

    def modify_in_place(self, order: Order, new_qty: int) -> None:
        """Shrink an order in place while preserving its FIFO priority."""
        old_vis = order.visible_qty
        new_vis = min(old_vis, new_qty)
        order.visible_qty = new_vis
        order.hidden_qty = new_qty - new_vis
        self._levels[order.price].total_visible += new_vis - old_vis

    def peek_best_order(self) -> Order | None:
        """Return the highest-priority active resting order, or None."""
        while self._heap:
            price = self._sign * self._heap[0]
            level = self._levels.get(price)
            if level is None:
                heapq.heappop(self._heap)
                continue
            return _front_active_order(level.queue)
        return None

    def iter_levels(self) -> Iterator[tuple[int, PriceLevel]]:
        """Yield active (price, level) pairs in priority order, restoring heap."""
        popped_keys: list[int] = []
        seen: set[int] = set()
        try:
            while self._heap:
                key = heapq.heappop(self._heap)
                price = self._sign * key
                level = self._levels.get(price)
                if level is None or price in seen:
                    continue
                seen.add(price)
                popped_keys.append(key)
                yield price, level
        finally:
            for key in popped_keys:
                heapq.heappush(self._heap, key)

    def top_levels(self, depth: int) -> list[tuple[int, int]]:
        """Return up to depth best (price, visible_qty) levels in priority order."""
        result: list[tuple[int, int]] = []
        if depth <= 0:
            return result
        for price, level in self.iter_levels():
            result.append((price, level.total_visible))
            if len(result) >= depth:
                break
        return result


class StopBook:
    """Pending STOP_LIMIT orders for a single symbol indexed by trigger price."""

    def __init__(self) -> None:
        self._buy_heap: list[tuple[int, int, StopOrder]] = []
        self._sell_heap: list[tuple[int, int, StopOrder]] = []
        self.count = 0

    def add(self, stop: StopOrder) -> None:
        """Register a pending STOP_LIMIT order."""
        if stop.side == SIDE_BUY:
            heapq.heappush(self._buy_heap, (stop.stop_price, stop.prio, stop))
        else:
            heapq.heappush(self._sell_heap, (-stop.stop_price, stop.prio, stop))
        self.count += 1

    def cancel(self, stop: StopOrder) -> None:
        """Lazily cancel an active pending STOP_LIMIT order."""
        stop.active = False
        self.count -= 1

    def pop_triggered(self, min_px: int, max_px: int) -> list[StopOrder]:
        """Pop all pending stops triggered by trades in [min_px, max_px]."""
        triggered: list[StopOrder] = []
        self._drain_heap(self._buy_heap, max_px, triggered)
        self._drain_heap(self._sell_heap, -min_px, triggered)
        triggered.sort(key=lambda s: s.prio)
        return triggered

    def _drain_heap(
        self,
        heap: list[tuple[int, int, StopOrder]],
        threshold: int,
        out: list[StopOrder],
    ) -> None:
        while heap and heap[0][0] <= threshold:
            _, _, stop = heapq.heappop(heap)
            if stop.active:
                stop.active = False
                self.count -= 1
                out.append(stop)


class SymbolBook:
    """Aggregates bids, asks, pending stops, and stats for one symbol."""

    def __init__(self, symbol: str) -> None:
        self.symbol = symbol
        self.bids = SideBook(is_bid=True)
        self.asks = SideBook(is_bid=False)
        self.stops = StopBook()
        self.stats = SymbolStats()

    def opposite_side(self, side: str) -> SideBook:
        """Return the resting book side opposite to the incoming side."""
        return self.asks if side == SIDE_BUY else self.bids

    def same_side(self, side: str) -> SideBook:
        """Return the resting book side matching the incoming side."""
        return self.bids if side == SIDE_BUY else self.asks

    def open_order_count(self) -> int:
        """Return total active resting orders across bids and asks."""
        return self.bids.open_count + self.asks.open_count


@dataclass(slots=True)
class ClearingState:
    """Shared mutable state across command routing and matching execution."""

    risk: RiskLedger = field(default_factory=RiskLedger)
    books: dict[str, SymbolBook] = field(default_factory=dict)
    resting_orders: dict[int, Order] = field(default_factory=dict)
    pending_stops: dict[int, StopOrder] = field(default_factory=dict)
    events: list[str] = field(default_factory=list)
    trade_seq: int = 0
    prio_seq: int = 0

    def get_book(self, symbol: str) -> SymbolBook:
        """Fetch or lazily initialize the SymbolBook for symbol."""
        book = self.books.get(symbol)
        if book is None:
            book = SymbolBook(symbol)
            self.books[symbol] = book
        return book

    def next_prio(self) -> int:
        """Increment and return the global time-priority sequence."""
        self.prio_seq += 1
        return self.prio_seq

    def next_trade_seq(self) -> int:
        """Increment and return the global trade sequence."""
        self.trade_seq += 1
        return self.trade_seq


def _front_active_order(queue: deque[tuple[Order, int]]) -> Order | None:
    """Pop stale entries and return the front active order of a price level."""
    while queue:
        order, expected_prio = queue[0]
        if order.active and order.prio == expected_prio:
            return order
        queue.popleft()
    return None


def _crosses_price(req: PlaceRequest, resting_price: int) -> bool:
    """Return True if an incoming order crosses a resting order's price."""
    if req.order_type == TYPE_MARKET:
        return True
    if req.side == SIDE_BUY:
        return resting_price <= req.price
    return resting_price >= req.price


def _simulate_cancel_newest_level(
    level: PriceLevel, account: str, rem: int
) -> tuple[int, bool]:
    """Simulate FOK against one price level under CANCEL_NEWEST STP."""
    rem_vis = rem
    rem_all = rem
    for order, expected_prio in level.queue:
        if not order.active or order.prio != expected_prio:
            continue
        if order.account == account:
            return (0, False) if rem_vis <= 0 else (rem_vis, True)
        rem_vis -= order.visible_qty
        rem_all -= order.total_qty
    return max(0, rem_all), False


def _simulate_level_fok(
    level: PriceLevel, req: PlaceRequest, rem: int
) -> tuple[int, bool]:
    """Return (remaining_qty, blocked_by_stp) after simulating one price level."""
    if req.stp == STP_CANCEL_NEWEST:
        return _simulate_cancel_newest_level(level, req.account, rem)
    for order, expected_prio in level.queue:
        if not order.active or order.prio != expected_prio:
            continue
        if req.stp == STP_CANCEL_OLDEST and order.account == req.account:
            continue
        rem -= order.total_qty
        if rem <= 0:
            return 0, False
    return rem, False


def _can_fill_fok(opp_side: SideBook, req: PlaceRequest) -> bool:
    """Non-mutating simulation checking if a FOK order can fill completely."""
    rem = req.qty
    for price, level in opp_side.iter_levels():
        if not _crosses_price(req, price):
            break
        rem, blocked = _simulate_level_fok(level, req, rem)
        if blocked or rem <= 0:
            return not blocked
    return False


def _format_levels(levels: list[tuple[int, int]]) -> str:
    """Format aggregated L2 price levels or NONE when empty."""
    if not levels:
        return "NONE"
    return ",".join(f"{price}:{qty}" for price, qty in levels)


def _parse_place_request(tokens: list[str]) -> PlaceRequest:
    """Parse a PLACE command token list into a PlaceRequest."""
    return PlaceRequest(
        int(tokens[1]), tokens[2], tokens[3], tokens[4],
        tokens[5], int(tokens[6]), int(tokens[7]), int(tokens[8]), tokens[9],
    )


class MatchingExecutor:
    """Executes aggressive matching, fills, resting, and BFS stop cascades."""

    def __init__(self, state: ClearingState) -> None:
        self._state = state

    def execute_aggressive(self, book: SymbolBook, req: PlaceRequest) -> None:
        """Match an incoming order, handle remainder, and trigger stop cascade."""
        prio = self._state.next_prio()
        outcome = self._match_incoming(book, req)
        self._handle_remainder(book, req, outcome, prio)
        if outcome.min_trade_price is not None and outcome.max_trade_price is not None:
            self._run_stop_cascade(book, outcome.min_trade_price, outcome.max_trade_price)

    def _match_incoming(self, book: SymbolBook, req: PlaceRequest) -> MatchOutcome:
        opp_side = book.opposite_side(req.side)
        rem = req.qty
        min_px: int | None = None
        max_px: int | None = None
        while rem > 0:
            resting = opp_side.peek_best_order()
            if resting is None or not _crosses_price(req, resting.price):
                break
            stp_action = self._check_stp(opp_side, req, resting)
            if stp_action == STP_CANCEL_NEWEST:
                return MatchOutcome(rem, True, min_px, max_px)
            if stp_action == STP_CANCEL_OLDEST:
                continue
            fill_qty = min(rem, resting.visible_qty)
            exec_price = resting.price
            self._execute_fill(book, req, resting, fill_qty)
            rem -= fill_qty
            min_px = exec_price if min_px is None else min(min_px, exec_price)
            max_px = exec_price if max_px is None else max(max_px, exec_price)
        return MatchOutcome(rem, False, min_px, max_px)

    def _check_stp(
        self, opp_side: SideBook, req: PlaceRequest, resting: Order
    ) -> str:
        if resting.account != req.account or req.stp == STP_NONE:
            return STP_NONE
        if req.stp == STP_CANCEL_NEWEST:
            self._state.events.append(f"CANCELLED {req.order_id} STP")
            return STP_CANCEL_NEWEST
        opp_side.remove_order(resting)
        del self._state.resting_orders[resting.order_id]
        self._state.risk.release_notional(
            resting.account, resting.total_qty * resting.price
        )
        self._state.events.append(f"CANCELLED {resting.order_id} STP")
        return STP_CANCEL_OLDEST

    def _execute_fill(
        self, book: SymbolBook, req: PlaceRequest, resting: Order, fill_qty: int
    ) -> None:
        exec_price = resting.price
        trade_seq = self._state.next_trade_seq()
        buy_id = req.order_id if req.side == SIDE_BUY else resting.order_id
        sell_id = resting.order_id if req.side == SIDE_BUY else req.order_id
        self._state.events.append(
            f"TRADE {trade_seq} {book.symbol} {buy_id} {sell_id} {exec_price} {fill_qty}"
        )
        book.stats.record_trade(exec_price, fill_qty)
        opp_side = book.opposite_side(req.side)
        opp_side.reduce_visible(resting, fill_qty)
        self._state.risk.release_notional(resting.account, fill_qty * exec_price)
        if resting.visible_qty > 0:
            return
        if resting.hidden_qty > 0:
            opp_side.replenish_iceberg(resting, self._state.next_prio())
        else:
            opp_side.remove_order(resting)
            del self._state.resting_orders[resting.order_id]

    def _handle_remainder(
        self, book: SymbolBook, req: PlaceRequest, outcome: MatchOutcome, prio: int
    ) -> None:
        rem = outcome.remaining_qty
        if rem <= 0 or outcome.cancelled_by_stp:
            return
        if req.order_type in (TYPE_LIMIT, TYPE_ICEBERG):
            vis = min(req.extra, rem) if req.order_type == TYPE_ICEBERG else rem
            self._rest_order(book, req, vis, rem - vis, prio)
            return
        reason = "IOC" if req.order_type == TYPE_IOC else "MARKET_UNFILLED"
        self._state.events.append(f"CANCELLED {req.order_id} {reason}")

    def _rest_order(
        self, book: SymbolBook, req: PlaceRequest, vis: int, hid: int, prio: int
    ) -> None:
        disp = req.extra if req.order_type == TYPE_ICEBERG else 0
        order = Order(
            req.order_id, req.account, req.symbol, req.side, req.order_type,
            req.price, vis, hid, disp, req.stp, prio,
        )
        book.same_side(req.side).add_order(order)
        self._state.resting_orders[order.order_id] = order
        self._state.risk.add_notional(order.account, order.total_qty * order.price)

    def _run_stop_cascade(self, book: SymbolBook, min_px: int, max_px: int) -> None:
        queue = deque(book.stops.pop_triggered(min_px, max_px))
        while queue:
            stop = queue.popleft()
            del self._state.pending_stops[stop.order_id]
            self._state.events.append(f"TRIGGERED {stop.order_id}")
            self._state.risk.release_notional(stop.account, stop.qty * stop.price)
            req = stop.to_limit_request()
            prio = self._state.next_prio()
            outcome = self._match_incoming(book, req)
            self._handle_remainder(book, req, outcome, prio)
            if outcome.min_trade_price is not None and outcome.max_trade_price is not None:
                queue.extend(
                    book.stops.pop_triggered(
                        outcome.min_trade_price, outcome.max_trade_price
                    )
                )


class OrderBookEngine:
    """Command router and lifecycle manager for the clearing engine."""

    def __init__(self) -> None:
        self._state = ClearingState()
        self._matcher = MatchingExecutor(self._state)
        self._handlers = {
            "RISK": self.handle_risk,
            "PLACE": self.handle_place,
            "CANCEL": self.handle_cancel,
            "MODIFY": self.handle_modify,
            "BOOK": self.handle_book,
            "STATS": self.handle_stats,
        }

    def process_line(self, line: str) -> bool:
        """Process one input command line; return False on END."""
        tokens = line.split()
        if not tokens:
            return True
        if tokens[0] == "END":
            return False
        handler = self._handlers.get(tokens[0])
        if handler is not None:
            handler(tokens)
        return True

    def drain_events(self) -> list[str]:
        """Return and clear all emitted output lines."""
        events = self._state.events
        self._state.events = []
        return events

    def handle_risk(self, tokens: list[str]) -> None:
        """Handle RISK <account> <max_notional>."""
        self._state.risk.set_limit(tokens[1], int(tokens[2]))

    def handle_place(self, tokens: list[str]) -> None:
        """Handle PLACE command with risk check, FOK check, matching, and stops."""
        req = _parse_place_request(tokens)
        if req.order_type in RISK_CHECKED_TYPES:
            if not self._state.risk.can_accept(req.account, req.qty * req.price):
                self._state.events.append(f"REJECTED {req.order_id} RISK_LIMIT")
                return
        book = self._state.get_book(req.symbol)
        if req.order_type == TYPE_STOP_LIMIT:
            self._submit_stop_order(book, req)
            return
        if req.order_type == TYPE_FOK and not _can_fill_fok(
            book.opposite_side(req.side), req
        ):
            self._state.events.append(f"REJECTED {req.order_id} FOK_UNFILLABLE")
            return
        self._matcher.execute_aggressive(book, req)

    def handle_cancel(self, tokens: list[str]) -> None:
        """Handle CANCEL <order_id> for resting orders or pending stops."""
        order_id = int(tokens[1])
        resting = self._state.resting_orders.pop(order_id, None)
        if resting is not None:
            book = self._state.books[resting.symbol]
            book.same_side(resting.side).remove_order(resting)
            self._state.risk.release_notional(
                resting.account, resting.total_qty * resting.price
            )
            self._state.events.append(f"CANCELLED {order_id} USER")
            return
        stop = self._state.pending_stops.pop(order_id, None)
        if stop is not None:
            self._state.books[stop.symbol].stops.cancel(stop)
            self._state.risk.release_notional(stop.account, stop.qty * stop.price)
            self._state.events.append(f"CANCELLED {order_id} USER")
            return
        self._state.events.append(f"ERR {order_id} NOT_FOUND")

    def handle_modify(self, tokens: list[str]) -> None:
        """Handle MODIFY <order_id> <new_price> <new_qty>."""
        order_id, new_price, new_qty = int(tokens[1]), int(tokens[2]), int(tokens[3])
        order = self._state.resting_orders.get(order_id)
        if order is None:
            self._state.events.append(f"ERR {order_id} NOT_MODIFIABLE")
            return
        old_notional = order.total_qty * order.price
        new_notional = new_qty * new_price
        if not self._state.risk.can_accept(order.account, new_notional - old_notional):
            self._state.events.append(f"REJECTED {order_id} RISK_LIMIT")
            return
        self._state.events.append(f"MODIFIED {order_id}")
        self._state.risk.release_notional(order.account, old_notional)
        book = self._state.books[order.symbol]
        if new_price == order.price and new_qty <= order.total_qty:
            book.same_side(order.side).modify_in_place(order, new_qty)
            self._state.risk.add_notional(order.account, new_notional)
            return
        book.same_side(order.side).remove_order(order)
        del self._state.resting_orders[order_id]
        self._matcher.execute_aggressive(book, order.to_modify_request(new_price, new_qty))

    def handle_book(self, tokens: list[str]) -> None:
        """Handle BOOK <symbol> <depth>."""
        symbol, depth = tokens[1], int(tokens[2])
        book = self._state.books.get(symbol)
        if book is None or depth == 0:
            self._state.events.append(f"BOOK {symbol} BIDS NONE ASKS NONE")
            return
        bids_str = _format_levels(book.bids.top_levels(depth))
        asks_str = _format_levels(book.asks.top_levels(depth))
        self._state.events.append(f"BOOK {symbol} BIDS {bids_str} ASKS {asks_str}")

    def handle_stats(self, tokens: list[str]) -> None:
        """Handle STATS <symbol>."""
        symbol = tokens[1]
        book = self._state.books.get(symbol)
        if book is None:
            self._state.events.append(
                f"STATS {symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0"
            )
            return
        stats = book.stats
        last_str = "NONE" if stats.last_trade_price is None else str(stats.last_trade_price)
        self._state.events.append(
            f"STATS {symbol} TRADES {stats.trade_count} VOL {stats.total_vol} "
            f"NOTIONAL {stats.total_notional} LAST {last_str} "
            f"OPEN {book.open_order_count()} STOPS {book.stops.count}"
        )

    def _submit_stop_order(self, book: SymbolBook, req: PlaceRequest) -> None:
        stop = StopOrder(
            req.order_id, req.account, req.symbol, req.side,
            req.price, req.qty, req.extra, req.stp, self._state.next_prio(),
        )
        book.stops.add(stop)
        self._state.pending_stops[stop.order_id] = stop
        self._state.risk.add_notional(stop.account, stop.qty * stop.price)


def main() -> None:
    """Read commands from stdin and write clearing engine events to stdout."""
    engine = OrderBookEngine()
    for line in sys.stdin:
        if not engine.process_line(line):
            break
    events = engine.drain_events()
    if events:
        sys.stdout.write("\n".join(events) + "\n")


if __name__ == "__main__":
    main()
