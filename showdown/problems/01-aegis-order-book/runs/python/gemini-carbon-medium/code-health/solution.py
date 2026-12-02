"""Aegis deterministic multi-symbol limit order book and clearing engine."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass, field
import heapq
import sys
from typing import Callable

_RISK_CHECKED_TYPES = frozenset(("LIMIT", "ICEBERG", "STOP_LIMIT"))
_UNFILLED_REASONS = {"IOC": "IOC", "MARKET": "MARKET_UNFILLED"}


@dataclass(slots=True, frozen=True)
class OrderMeta:
    """Immutable identity, routing, and self-trade prevention attributes."""

    order_id: int
    account: str
    symbol: str
    side: str
    order_type: str
    stp: str


@dataclass(slots=True, frozen=True)
class OrderRequest:
    """Parsed parameters for an incoming PLACE command."""

    meta: OrderMeta
    price: int
    qty: int
    extra: int


@dataclass(slots=True)
class RestingOrder:
    """Active LIMIT or ICEBERG order resting on a symbol book."""

    meta: OrderMeta
    price: int
    visible_qty: int
    hidden_qty: int
    display_qty: int
    prio: int

    def total_qty(self) -> int:
        """Return visible plus hidden remaining quantity."""
        return self.visible_qty + self.hidden_qty


@dataclass(slots=True, frozen=True)
class StopOrder:
    """Pending untriggered STOP_LIMIT order."""

    meta: OrderMeta
    price: int
    qty: int
    stop_price: int
    prio: int


@dataclass(slots=True)
class ActiveOrder:
    """Aggressive order undergoing price-time matching."""

    meta: OrderMeta
    price: int
    remaining_qty: int
    display_qty: int
    prio: int = 0


@dataclass(slots=True)
class MatchOutcome:
    """Summary of a single aggressive matching pass."""

    events: list[str] = field(default_factory=list)
    cancelled_by_stp: bool = False
    trade_bounds: tuple[int, int] | None = None

    def record_trade_price(self, exec_price: int) -> None:
        """Update observed min/max execution prices for stop triggering."""
        if self.trade_bounds is None:
            self.trade_bounds = (exec_price, exec_price)
            return
        low, high = self.trade_bounds
        self.trade_bounds = (min(low, exec_price), max(high, exec_price))


@dataclass(slots=True)
class SymbolStats:
    """Cumulative trade metrics for a single symbol."""

    trade_count: int = 0
    total_volume: int = 0
    total_notional: int = 0
    last_price: int | None = None

    def record_trade(self, exec_price: int, fill_qty: int) -> None:
        """Accumulate trade count, volume, notional, and last price."""
        self.trade_count += 1
        self.total_volume += fill_qty
        self.total_notional += fill_qty * exec_price
        self.last_price = exec_price


@dataclass(slots=True)
class PriceLevel:
    """FIFO queue of resting orders at a single price point."""

    price: int
    visible_qty: int = 0
    hidden_qty: int = 0
    orders: dict[int, RestingOrder] = field(default_factory=dict)


class RiskLedger:
    """Tracks per-account max notional caps and open notional exposure."""

    def __init__(self) -> None:
        """Initialize empty account risk caps and open notional balances."""
        self._limits: dict[str, int] = {}
        self._open_notional: dict[str, int] = {}

    def set_limit(self, account: str, max_notional: int) -> None:
        """Configure or update an account's maximum open notional."""
        self._limits[account] = max_notional

    def allows_delta(self, account: str, delta_notional: int) -> bool:
        """Check whether changing exposure by delta_notional respects the cap."""
        cap = self._limits.get(account)
        if cap is None:
            return True
        return self._open_notional.get(account, 0) + delta_notional <= cap

    def reserve(self, account: str, notional: int) -> None:
        """Add notional exposure for resting or pending stop orders."""
        if notional > 0:
            self._open_notional[account] = (
                self._open_notional.get(account, 0) + notional
            )

    def release(self, account: str, notional: int) -> None:
        """Release notional exposure after fills, cancellations, or modifications."""
        if notional <= 0:
            return
        updated = self._open_notional.get(account, 0) - notional
        if updated <= 0:
            self._open_notional.pop(account, None)
        else:
            self._open_notional[account] = updated


class SideBook:
    """One side (BUY or SELL) of a symbol's price-time limit order book."""

    def __init__(self, is_buy: bool) -> None:
        """Initialize empty price levels and lazy-deletion price heap."""
        self.is_buy: bool = is_buy
        self.levels: dict[int, PriceLevel] = {}
        self.heap: list[int] = []
        self.in_heap: set[int] = set()
        self.order_count: int = 0

    def add_order(self, order: RestingOrder) -> None:
        """Insert a resting order at the back of its price level FIFO queue."""
        level = self.levels.get(order.price)
        if level is None:
            level = PriceLevel(price=order.price)
            self.levels[order.price] = level
            if order.price not in self.in_heap:
                heapq.heappush(
                    self.heap, -order.price if self.is_buy else order.price
                )
                self.in_heap.add(order.price)
        level.orders[order.meta.order_id] = order
        level.visible_qty += order.visible_qty
        level.hidden_qty += order.hidden_qty
        self.order_count += 1

    def remove_order(self, order: RestingOrder) -> None:
        """Remove an active resting order from its price level."""
        level = self.levels.get(order.price)
        if level is None or order.meta.order_id not in level.orders:
            return
        del level.orders[order.meta.order_id]
        level.visible_qty -= order.visible_qty
        level.hidden_qty -= order.hidden_qty
        self.order_count -= 1
        if not level.orders:
            del self.levels[order.price]

    def consume_visible(
        self, order: RestingOrder, fill_qty: int, next_prio: Callable[[], int]
    ) -> bool:
        """Deduct fill_qty from visible slice; replenish iceberg or remove if empty."""
        level = self.levels[order.price]
        order.visible_qty -= fill_qty
        level.visible_qty -= fill_qty
        if order.visible_qty > 0:
            return True
        if order.hidden_qty > 0:
            slice_qty = min(order.display_qty, order.hidden_qty)
            order.visible_qty = slice_qty
            order.hidden_qty -= slice_qty
            order.prio = next_prio()
            level.visible_qty += slice_qty
            level.hidden_qty -= slice_qty
            del level.orders[order.meta.order_id]
            level.orders[order.meta.order_id] = order
            return True
        del level.orders[order.meta.order_id]
        self.order_count -= 1
        if not level.orders:
            del self.levels[order.price]
        return False

    def shrink_in_place(self, order: RestingOrder, new_qty: int) -> None:
        """Update quantities for priority-preserving MODIFY (Case 1)."""
        level = self.levels[order.price]
        if order.meta.order_type == "LIMIT":
            new_vis, new_hid = new_qty, 0
        else:
            new_vis = min(order.visible_qty, new_qty)
            new_hid = new_qty - new_vis
        level.visible_qty += new_vis - order.visible_qty
        level.hidden_qty += new_hid - order.hidden_qty
        order.visible_qty = new_vis
        order.hidden_qty = new_hid

    def best_crossing_level(
        self, taker_price: int, order_type: str
    ) -> PriceLevel | None:
        """Return the best PriceLevel if its price crosses taker_price."""
        level = self.best_level()
        if level is None or not self._crosses(level.price, taker_price, order_type):
            return None
        return level

    def best_level(self) -> PriceLevel | None:
        """Return the top active PriceLevel, purging stale prices from heap."""
        while self.heap:
            price = -self.heap[0] if self.is_buy else self.heap[0]
            level = self.levels.get(price)
            if level is not None:
                return level
            heapq.heappop(self.heap)
            self.in_heap.discard(price)
        return None

    def _crosses(
        self, maker_price: int, taker_price: int, order_type: str
    ) -> bool:
        """Check whether maker_price crosses taker_price."""
        if order_type == "MARKET":
            return True
        return maker_price >= taker_price if self.is_buy else maker_price <= taker_price


def can_fill_fok(side: SideBook, req: OrderRequest) -> bool:
    """Simulate whether an incoming FOK order can fill its full quantity."""
    rem = req.qty
    popped_keys: list[int] = []
    while rem > 0:
        level = side.best_crossing_level(req.price, "FOK")
        if level is None:
            break
        popped_keys.append(heapq.heappop(side.heap))
        rem, stp_blocked = _simulate_level_fok(level, req, rem)
        if stp_blocked:
            break
    for key in popped_keys:
        heapq.heappush(side.heap, key)
    return rem == 0


def _simulate_level_fok(
    level: PriceLevel, req: OrderRequest, rem: int
) -> tuple[int, bool]:
    """Simulate matching rem quantity against a single crossing price level."""
    if req.meta.stp == "NONE":
        return max(0, rem - level.visible_qty - level.hidden_qty), False
    deferred_hidden = 0
    for resting in level.orders.values():
        if rem == 0:
            break
        if resting.meta.account != req.meta.account:
            rem = max(0, rem - resting.visible_qty)
            deferred_hidden += resting.hidden_qty
        elif req.meta.stp == "CANCEL_NEWEST":
            return rem, True
    return max(0, rem - deferred_hidden), False


def format_side_depth(side: SideBook, depth: int) -> str:
    """Format aggregated visible liquidity up to depth price levels."""
    if depth <= 0 or not side.levels:
        return "NONE"
    selector = heapq.nlargest if side.is_buy else heapq.nsmallest
    top_levels = selector(depth, side.levels.values(), key=lambda lvl: lvl.price)
    return ",".join(f"{lvl.price}:{lvl.visible_qty}" for lvl in top_levels)


class StopBook:
    """Manages pending untriggered STOP_LIMIT orders for one symbol."""

    def __init__(self) -> None:
        """Initialize pending stop map and trigger-price heaps."""
        self.orders: dict[int, StopOrder] = {}
        self._buy_heap: list[tuple[int, int, int]] = []
        self._sell_heap: list[tuple[int, int, int]] = []

    def add(self, stop: StopOrder) -> None:
        """Store a pending STOP_LIMIT order and index its stop_price."""
        self.orders[stop.meta.order_id] = stop
        if stop.meta.side == "BUY":
            heapq.heappush(
                self._buy_heap, (stop.stop_price, stop.prio, stop.meta.order_id)
            )
        else:
            heapq.heappush(
                self._sell_heap, (-stop.stop_price, stop.prio, stop.meta.order_id)
            )

    def remove(self, order_id: int) -> StopOrder | None:
        """Remove and return a pending stop order if still active."""
        return self.orders.pop(order_id, None)

    def pop_triggered(self, min_px: int, max_px: int) -> list[StopOrder]:
        """Pop all stops triggered by [min_px, max_px] sorted by submission prio."""
        triggered = self._pop_heap(self._buy_heap, max_px)
        triggered.extend(self._pop_heap(self._sell_heap, -min_px))
        triggered.sort(key=lambda item: item.prio)
        return triggered

    def _pop_heap(
        self, heap: list[tuple[int, int, int]], threshold: int
    ) -> list[StopOrder]:
        """Pop active stop orders from heap whose key is at most threshold."""
        popped: list[StopOrder] = []
        while heap and heap[0][0] <= threshold:
            _, _, oid = heapq.heappop(heap)
            stop = self.orders.pop(oid, None)
            if stop is not None:
                popped.append(stop)
        return popped


@dataclass(slots=True)
class SymbolBook:
    """Aggregates order sides, pending stops, and trade stats for one symbol."""

    symbol: str
    bids: SideBook = field(default_factory=lambda: SideBook(is_buy=True))
    asks: SideBook = field(default_factory=lambda: SideBook(is_buy=False))
    stops: StopBook = field(default_factory=StopBook)
    stats: SymbolStats = field(default_factory=SymbolStats)

    def own_side(self, side: str) -> SideBook:
        """Return the SideBook matching side."""
        return self.bids if side == "BUY" else self.asks

    def opposite_side(self, side: str) -> SideBook:
        """Return the opposite SideBook for matching."""
        return self.asks if side == "BUY" else self.bids

    def format_book(self, depth: int) -> str:
        """Format aggregated L2 visible order book snapshot."""
        bids_str = format_side_depth(self.bids, depth)
        asks_str = format_side_depth(self.asks, depth)
        return f"BOOK {self.symbol} BIDS {bids_str} ASKS {asks_str}"

    def format_stats(self) -> str:
        """Format cumulative statistics and open order counts."""
        st = self.stats
        last_str = "NONE" if st.last_price is None else str(st.last_price)
        open_cnt = self.bids.order_count + self.asks.order_count
        return (
            f"STATS {self.symbol} TRADES {st.trade_count} VOL {st.total_volume} "
            f"NOTIONAL {st.total_notional} LAST {last_str} "
            f"OPEN {open_cnt} STOPS {len(self.stops.orders)}"
        )


class OrderMatcher:
    """Executes price-time matching, STP, resting placement, and stop cascades."""

    def __init__(self, risk: RiskLedger) -> None:
        """Initialize sequence counters, risk reference, and active order maps."""
        self._trade_seq: int = 0
        self._prio_seq: int = 0
        self._risk: RiskLedger = risk
        self.resting_index: dict[int, RestingOrder] = {}
        self.stop_index: dict[int, StopOrder] = {}

    def next_prio(self) -> int:
        """Advance and return the global 1-based time-priority sequence."""
        self._prio_seq += 1
        return self._prio_seq

    def execute_with_stops(
        self, book: SymbolBook, active: ActiveOrder
    ) -> list[str]:
        """Run matching + remainder handling, followed by BFS stop cascades."""
        outcome = self._match_and_rest(book, active)
        events = outcome.events
        if outcome.trade_bounds is None:
            return events
        queue: deque[StopOrder] = deque(
            self._pop_triggered(book, outcome.trade_bounds)
        )
        while queue:
            stop = queue.popleft()
            events.append(f"TRIGGERED {stop.meta.order_id}")
            self._risk.release(stop.meta.account, stop.qty * stop.price)
            limit_meta = OrderMeta(
                stop.meta.order_id,
                stop.meta.account,
                stop.meta.symbol,
                stop.meta.side,
                "LIMIT",
                stop.meta.stp,
            )
            stop_active = ActiveOrder(limit_meta, stop.price, stop.qty, stop.qty)
            sub = self._match_and_rest(book, stop_active)
            events.extend(sub.events)
            if sub.trade_bounds is not None:
                queue.extend(self._pop_triggered(book, sub.trade_bounds))
        return events

    def _pop_triggered(
        self, book: SymbolBook, bounds: tuple[int, int]
    ) -> list[StopOrder]:
        """Pop triggered stops from book and remove them from global stop_index."""
        triggered = book.stops.pop_triggered(bounds[0], bounds[1])
        for stop in triggered:
            self.stop_index.pop(stop.meta.order_id, None)
        return triggered

    def _match_and_rest(
        self, book: SymbolBook, active: ActiveOrder
    ) -> MatchOutcome:
        """Assign fresh prio, run Step D matching, then Step E remainder handling."""
        active.prio = self.next_prio()
        outcome = MatchOutcome()
        while active.remaining_qty > 0 and self._match_step(book, active, outcome):
            pass
        if active.remaining_qty > 0 and not outcome.cancelled_by_stp:
            self._rest_or_expire(book, active, outcome)
        return outcome

    def _match_step(
        self, book: SymbolBook, active: ActiveOrder, outcome: MatchOutcome
    ) -> bool:
        """Execute one maker-taker step; return False when matching stops."""
        maker_side = book.opposite_side(active.meta.side)
        level = maker_side.best_crossing_level(active.price, active.meta.order_type)
        if level is None:
            return False
        resting = next(iter(level.orders.values()))
        if resting.meta.account == active.meta.account and active.meta.stp != "NONE":
            return self._resolve_stp(maker_side, active, resting, outcome)
        self._execute_fill(book, active, resting, outcome)
        return True

    def _resolve_stp(
        self,
        maker_side: SideBook,
        active: ActiveOrder,
        resting: RestingOrder,
        outcome: MatchOutcome,
    ) -> bool:
        """Apply STP mode; return False on CANCEL_NEWEST, True on CANCEL_OLDEST."""
        if active.meta.stp == "CANCEL_NEWEST":
            outcome.events.append(f"CANCELLED {active.meta.order_id} STP")
            active.remaining_qty = 0
            outcome.cancelled_by_stp = True
            return False
        self.resting_index.pop(resting.meta.order_id, None)
        maker_side.remove_order(resting)
        self._risk.release(resting.meta.account, resting.total_qty() * resting.price)
        outcome.events.append(f"CANCELLED {resting.meta.order_id} STP")
        return True

    def _execute_fill(
        self,
        book: SymbolBook,
        active: ActiveOrder,
        resting: RestingOrder,
        outcome: MatchOutcome,
    ) -> None:
        """Execute a single maker-taker fill and update book, risk, and stats."""
        fill_qty = min(active.remaining_qty, resting.visible_qty)
        exec_price = resting.price
        self._trade_seq += 1
        buy_id, sell_id = (
            (active.meta.order_id, resting.meta.order_id)
            if active.meta.side == "BUY"
            else (resting.meta.order_id, active.meta.order_id)
        )
        outcome.events.append(
            f"TRADE {self._trade_seq} {book.symbol} {buy_id} {sell_id} {exec_price} {fill_qty}"
        )
        book.stats.record_trade(exec_price, fill_qty)
        outcome.record_trade_price(exec_price)
        active.remaining_qty -= fill_qty
        self._risk.release(resting.meta.account, fill_qty * resting.price)
        maker_side = book.opposite_side(active.meta.side)
        if not maker_side.consume_visible(resting, fill_qty, self.next_prio):
            self.resting_index.pop(resting.meta.order_id, None)

    def _rest_or_expire(
        self, book: SymbolBook, active: ActiveOrder, outcome: MatchOutcome
    ) -> None:
        """Rest unfilled LIMIT/ICEBERG remainder or emit IOC/MARKET cancellation."""
        reason = _UNFILLED_REASONS.get(active.meta.order_type)
        if reason is not None:
            outcome.events.append(f"CANCELLED {active.meta.order_id} {reason}")
            return
        vis_qty = (
            min(active.display_qty, active.remaining_qty)
            if active.meta.order_type == "ICEBERG"
            else active.remaining_qty
        )
        resting = RestingOrder(
            meta=active.meta,
            price=active.price,
            visible_qty=vis_qty,
            hidden_qty=active.remaining_qty - vis_qty,
            display_qty=active.display_qty,
            prio=active.prio,
        )
        book.own_side(active.meta.side).add_order(resting)
        self.resting_index[resting.meta.order_id] = resting
        self._risk.reserve(resting.meta.account, active.remaining_qty * active.price)


class ClearingEngine:
    """Multi-symbol risk-checked order lifecycle and query coordinator."""

    def __init__(self) -> None:
        """Initialize risk ledger, order matcher, and symbol book map."""
        self._risk: RiskLedger = RiskLedger()
        self._matcher: OrderMatcher = OrderMatcher(self._risk)
        self._books: dict[str, SymbolBook] = {}

    def set_risk(self, account: str, max_notional: int) -> None:
        """Set or update an account's maximum open-notional cap."""
        self._risk.set_limit(account, max_notional)

    def place_order(self, req: OrderRequest) -> list[str]:
        """Process a PLACE command across risk, stops, FOK check, and matching."""
        rejection = self._validate_place(req)
        if rejection is not None:
            return [rejection]
        book = self._get_book(req.meta.symbol)
        if req.meta.order_type == "STOP_LIMIT":
            stop = StopOrder(
                req.meta, req.price, req.qty, req.extra, self._matcher.next_prio()
            )
            book.stops.add(stop)
            self._matcher.stop_index[stop.meta.order_id] = stop
            self._risk.reserve(stop.meta.account, stop.qty * stop.price)
            return []
        disp = req.extra if req.meta.order_type == "ICEBERG" else req.qty
        active = ActiveOrder(req.meta, req.price, req.qty, disp)
        return self._matcher.execute_with_stops(book, active)

    def cancel_order(self, order_id: int) -> str:
        """Cancel an active resting or pending stop order by ID."""
        resting = self._matcher.resting_index.pop(order_id, None)
        if resting is not None:
            book = self._books[resting.meta.symbol]
            book.own_side(resting.meta.side).remove_order(resting)
            self._risk.release(
                resting.meta.account, resting.total_qty() * resting.price
            )
            return f"CANCELLED {order_id} USER"
        stop = self._matcher.stop_index.pop(order_id, None)
        if stop is not None:
            self._books[stop.meta.symbol].stops.remove(order_id)
            self._risk.release(stop.meta.account, stop.qty * stop.price)
            return f"CANCELLED {order_id} USER"
        return f"ERR {order_id} NOT_FOUND"

    def modify_order(
        self, order_id: int, new_price: int, new_qty: int
    ) -> list[str]:
        """Modify price and/or quantity of an active resting LIMIT or ICEBERG order."""
        order = self._matcher.resting_index.get(order_id)
        if order is None or min(new_price, new_qty) < 1:
            return [f"ERR {order_id} NOT_MODIFIABLE"]
        old_notional = order.total_qty() * order.price
        new_notional = new_qty * new_price
        if not self._risk.allows_delta(order.meta.account, new_notional - old_notional):
            return [f"REJECTED {order_id} RISK_LIMIT"]
        return self._apply_modify(order, new_price, new_qty)

    def query_book(self, symbol: str, depth: int) -> str:
        """Return formatted visible L2 order book snapshot for symbol."""
        return self._get_book(symbol).format_book(depth)

    def query_stats(self, symbol: str) -> str:
        """Return formatted cumulative statistics for symbol."""
        return self._get_book(symbol).format_stats()

    def _validate_place(self, req: OrderRequest) -> str | None:
        """Validate pre-trade risk limits and FOK fillability."""
        if req.meta.order_type in _RISK_CHECKED_TYPES:
            if not self._risk.allows_delta(req.meta.account, req.qty * req.price):
                return f"REJECTED {req.meta.order_id} RISK_LIMIT"
        book = self._get_book(req.meta.symbol)
        if req.meta.order_type == "FOK" and not can_fill_fok(
            book.opposite_side(req.meta.side), req
        ):
            return f"REJECTED {req.meta.order_id} FOK_UNFILLABLE"
        return None

    def _apply_modify(
        self, order: RestingOrder, new_price: int, new_qty: int
    ) -> list[str]:
        """Execute Case 1 in-place shrink or Case 2 priority-resetting re-entry."""
        old_total = order.total_qty()
        self._risk.release(order.meta.account, old_total * order.price)
        book = self._books[order.meta.symbol]
        if new_price == order.price and new_qty <= old_total:
            book.own_side(order.meta.side).shrink_in_place(order, new_qty)
            self._risk.reserve(order.meta.account, new_qty * new_price)
            return [f"MODIFIED {order.meta.order_id}"]
        self._matcher.resting_index.pop(order.meta.order_id, None)
        book.own_side(order.meta.side).remove_order(order)
        active = ActiveOrder(order.meta, new_price, new_qty, order.display_qty)
        events = self._matcher.execute_with_stops(book, active)
        return [f"MODIFIED {order.meta.order_id}", *events]

    def _get_book(self, symbol: str) -> SymbolBook:
        """Fetch or create the SymbolBook for symbol."""
        book = self._books.get(symbol)
        if book is None:
            book = SymbolBook(symbol=symbol)
            self._books[symbol] = book
        return book


def parse_place_request(tokens: list[str]) -> OrderRequest:
    """Parse tokenized PLACE command arguments into an OrderRequest."""
    meta = OrderMeta(
        order_id=int(tokens[1]),
        account=tokens[2],
        symbol=tokens[3],
        side=tokens[4],
        order_type=tokens[5],
        stp=tokens[9],
    )
    return OrderRequest(
        meta=meta,
        price=int(tokens[6]),
        qty=int(tokens[7]),
        extra=int(tokens[8]),
    )


def dispatch_command(engine: ClearingEngine, tokens: list[str]) -> list[str]:
    """Route a tokenized stdin command to the appropriate ClearingEngine method."""
    cmd = tokens[0]
    if cmd == "RISK":
        engine.set_risk(tokens[1], int(tokens[2]))
        return []
    if cmd == "PLACE":
        return engine.place_order(parse_place_request(tokens))
    if cmd == "CANCEL":
        return [engine.cancel_order(int(tokens[1]))]
    return _dispatch_modify_or_query(engine, cmd, tokens)


def _dispatch_modify_or_query(
    engine: ClearingEngine, cmd: str, tokens: list[str]
) -> list[str]:
    """Route MODIFY, BOOK, and STATS commands to ClearingEngine."""
    if cmd == "MODIFY":
        return engine.modify_order(int(tokens[1]), int(tokens[2]), int(tokens[3]))
    if cmd == "BOOK":
        return [engine.query_book(tokens[1], int(tokens[2]))]
    if cmd == "STATS":
        return [engine.query_stats(tokens[1])]
    return []


def main() -> None:
    """Read commands from stdin until END or EOF and write events to stdout."""
    engine = ClearingEngine()
    for raw_line in sys.stdin:
        tokens = raw_line.split()
        if not tokens:
            continue
        if tokens[0] == "END":
            break
        events = dispatch_command(engine, tokens)
        if events:
            sys.stdout.write("\n".join(events) + "\n")


if __name__ == "__main__":
    main()
