# Blinded Neutral 3rd-Party Judging Packet

## Model: `gemini-carbon-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2037.7 ms | **Stress Time:** 462.3 ms
- **Single-File Compliant:** True

```python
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1260.7 ms | **Stress Time:** 273.9 ms
- **Single-File Compliant:** True

```python
from __future__ import annotations

import sys
from bisect import bisect_left
from collections import deque
from heapq import heappop, heappush

SIDE_BUY = 0
SIDE_SELL = 1

TYPE_LIMIT = 0
TYPE_MARKET = 1
TYPE_IOC = 2
TYPE_FOK = 3
TYPE_ICEBERG = 4
TYPE_STOP_LIMIT = 5

STP_NONE = 0
STP_CANCEL_NEWEST = 1
STP_CANCEL_OLDEST = 2

STATE_INCOMING = 0
STATE_RESTING = 1
STATE_PENDING_STOP = 2
STATE_TRIGGER_QUEUED = 3
STATE_DONE = 4

SIDE_MAP = {
    "BUY": SIDE_BUY,
    "SELL": SIDE_SELL,
}

TYPE_MAP = {
    "LIMIT": TYPE_LIMIT,
    "MARKET": TYPE_MARKET,
    "IOC": TYPE_IOC,
    "FOK": TYPE_FOK,
    "ICEBERG": TYPE_ICEBERG,
    "STOP_LIMIT": TYPE_STOP_LIMIT,
}

STP_MAP = {
    "NONE": STP_NONE,
    "CANCEL_NEWEST": STP_CANCEL_NEWEST,
    "CANCEL_OLDEST": STP_CANCEL_OLDEST,
}


class Order:
    __slots__ = (
        "order_id",
        "account",
        "symbol",
        "side",
        "order_type",
        "price",
        "visible_qty",
        "hidden_qty",
        "display_qty",
        "stop_price",
        "stp",
        "prio",
        "state",
        "prev_order",
        "next_order",
    )

    def __init__(
        self,
        order_id: int,
        account: str,
        symbol: str,
        side: int,
        order_type: int,
        price: int,
        visible_qty: int,
        hidden_qty: int,
        display_qty: int,
        stop_price: int,
        stp: int,
        prio: int,
        state: int,
    ) -> None:
        self.order_id = order_id
        self.account = account
        self.symbol = symbol
        self.side = side
        self.order_type = order_type
        self.price = price
        self.visible_qty = visible_qty
        self.hidden_qty = hidden_qty
        self.display_qty = display_qty
        self.stop_price = stop_price
        self.stp = stp
        self.prio = prio
        self.state = state
        self.prev_order: Order | None = None
        self.next_order: Order | None = None


class PriceLevel:
    __slots__ = (
        "price",
        "head",
        "tail",
        "order_count",
        "visible_total",
        "hidden_total",
        "acct_counts",
        "acct_total_qty",
    )

    def __init__(self, price: int) -> None:
        self.price = price
        self.head: Order | None = None
        self.tail: Order | None = None
        self.order_count = 0
        self.visible_total = 0
        self.hidden_total = 0
        self.acct_counts: dict[str, int] = {}
        self.acct_total_qty: dict[str, int] = {}


class BookSide:
    __slots__ = (
        "sign",
        "levels",
        "sort_keys",
        "order_count",
        "total_qty",
        "acct_qty",
    )

    def __init__(self, is_bid: bool) -> None:
        # sign = 1 for bids (best = max price = sort_keys[-1])
        # sign = -1 for asks (best = min price = -sort_keys[-1])
        self.sign = 1 if is_bid else -1
        self.levels: dict[int, PriceLevel] = {}
        self.sort_keys: list[int] = []
        self.order_count = 0
        self.total_qty = 0
        self.acct_qty: dict[str, int] = {}

    def add_order(self, order: Order) -> None:
        price = order.price
        level = self.levels.get(price)
        if level is None:
            level = PriceLevel(price)
            self.levels[price] = level
            key = self.sign * price
            idx = bisect_left(self.sort_keys, key)
            self.sort_keys.insert(idx, key)

        order.prev_order = level.tail
        order.next_order = None
        if level.tail is None:
            level.head = order
            level.tail = order
        else:
            level.tail.next_order = order
            level.tail = order

        vis = order.visible_qty
        hid = order.hidden_qty
        total = vis + hid
        acct = order.account

        level.order_count += 1
        level.visible_total += vis
        level.hidden_total += hid
        level.acct_counts[acct] = level.acct_counts.get(acct, 0) + 1
        level.acct_total_qty[acct] = level.acct_total_qty.get(acct, 0) + total

        self.order_count += 1
        self.total_qty += total
        self.acct_qty[acct] = self.acct_qty.get(acct, 0) + total
        order.state = STATE_RESTING

    def remove_order(self, order: Order) -> None:
        price = order.price
        level = self.levels[price]

        prev_o = order.prev_order
        next_o = order.next_order
        if prev_o is None:
            level.head = next_o
        else:
            prev_o.next_order = next_o
        if next_o is None:
            level.tail = prev_o
        else:
            next_o.prev_order = prev_o
        order.prev_order = None
        order.next_order = None

        vis = order.visible_qty
        hid = order.hidden_qty
        total = vis + hid
        acct = order.account

        level.order_count -= 1
        level.visible_total -= vis
        level.hidden_total -= hid

        cnt = level.acct_counts[acct] - 1
        if cnt == 0:
            del level.acct_counts[acct]
            del level.acct_total_qty[acct]
        else:
            level.acct_counts[acct] = cnt
            level.acct_total_qty[acct] -= total

        if level.order_count == 0:
            del self.levels[price]
            key = self.sign * price
            if self.sort_keys[-1] == key:
                self.sort_keys.pop()
            else:
                self.sort_keys.pop(bisect_left(self.sort_keys, key))

        self.order_count -= 1
        self.total_qty -= total
        rem_acct = self.acct_qty[acct] - total
        if rem_acct == 0:
            del self.acct_qty[acct]
        else:
            self.acct_qty[acct] = rem_acct
        order.state = STATE_DONE

    def partial_fill_or_replenish(self, order: Order, fill_qty: int, next_prio_fn) -> None:
        level = self.levels[order.price]
        acct = order.account

        order.visible_qty -= fill_qty
        level.visible_total -= fill_qty
        level.acct_total_qty[acct] -= fill_qty
        self.total_qty -= fill_qty
        self.acct_qty[acct] -= fill_qty

        if order.visible_qty == 0:
            rep = order.display_qty if order.display_qty <= order.hidden_qty else order.hidden_qty
            order.visible_qty = rep
            order.hidden_qty -= rep
            level.visible_total += rep
            level.hidden_total -= rep
            order.prio = next_prio_fn()

            if level.tail is not order:
                nxt = order.next_order
                if nxt is not None:
                    nxt.prev_order = None
                level.head = nxt
                old_tail = level.tail
                if old_tail is not None:
                    old_tail.next_order = order
                order.prev_order = old_tail
                order.next_order = None
                level.tail = order

    def shrink_in_place(self, order: Order, new_qty: int) -> None:
        old_vis = order.visible_qty
        old_hid = order.hidden_qty
        delta = (old_vis + old_hid) - new_qty

        if order.order_type == TYPE_ICEBERG:
            new_vis = old_vis if old_vis <= new_qty else new_qty
            new_hid = new_qty - new_vis
        else:
            new_vis = new_qty
            new_hid = 0

        order.visible_qty = new_vis
        order.hidden_qty = new_hid

        level = self.levels[order.price]
        acct = order.account
        level.visible_total += new_vis - old_vis
        level.hidden_total += new_hid - old_hid
        level.acct_total_qty[acct] -= delta
        self.total_qty -= delta
        self.acct_qty[acct] -= delta

    def can_fill_fok(self, account: str, limit_price: int, qty: int, stp: int) -> bool:
        if stp == STP_NONE:
            avail_side = self.total_qty
        else:
            avail_side = self.total_qty - self.acct_qty.get(account, 0)
        if avail_side < qty:
            return False

        rem = qty
        sign = self.sign
        min_key = sign * limit_price
        sort_keys = self.sort_keys
        levels = self.levels

        for i in range(len(sort_keys) - 1, -1, -1):
            key = sort_keys[i]
            if key < min_key:
                break
            level = levels[sign * key]
            if stp == STP_NONE:
                rem -= level.visible_total + level.hidden_total
                if rem <= 0:
                    return True
            elif stp == STP_CANCEL_OLDEST:
                rem -= (level.visible_total + level.hidden_total) - level.acct_total_qty.get(account, 0)
                if rem <= 0:
                    return True
            else:
                if account not in level.acct_counts:
                    rem -= level.visible_total + level.hidden_total
                    if rem <= 0:
                        return True
                else:
                    curr = level.head
                    while curr is not None:
                        if curr.account == account:
                            return False
                        rem -= curr.visible_qty
                        if rem <= 0:
                            return True
                        curr = curr.next_order
                    return False
        return False

    def format_depth(self, depth: int) -> str:
        if depth <= 0 or not self.sort_keys:
            return "NONE"
        n = len(self.sort_keys)
        stop = n - depth if n > depth else 0
        sign = self.sign
        levels = self.levels
        sort_keys = self.sort_keys
        parts: list[str] = []
        for i in range(n - 1, stop - 1, -1):
            px = sign * sort_keys[i]
            parts.append(f"{px}:{levels[px].visible_total}")
        return ",".join(parts)


class SymbolBook:
    __slots__ = (
        "symbol",
        "bids",
        "asks",
        "buy_stops",
        "sell_stops",
        "pending_stops_count",
        "trade_count",
        "total_vol",
        "total_notional",
        "last_trade_price",
    )

    def __init__(self, symbol: str) -> None:
        self.symbol = symbol
        self.bids = BookSide(True)
        self.asks = BookSide(False)
        self.buy_stops: list[tuple[int, int, Order]] = []
        self.sell_stops: list[tuple[int, int, Order]] = []
        self.pending_stops_count = 0
        self.trade_count = 0
        self.total_vol = 0
        self.total_notional = 0
        self.last_trade_price: int | None = None


class MatchingEngine:
    __slots__ = (
        "trade_seq",
        "prio",
        "max_notional",
        "open_notional",
        "books",
        "active_orders",
        "out",
    )

    def __init__(self) -> None:
        self.trade_seq = 0
        self.prio = 0
        self.max_notional: dict[str, int] = {}
        self.open_notional: dict[str, int] = {}
        self.books: dict[str, SymbolBook] = {}
        self.active_orders: dict[int, Order] = {}
        self.out: list[str] = []

    def _next_prio(self) -> int:
        self.prio += 1
        return self.prio

    def _get_book(self, symbol: str) -> SymbolBook:
        book = self.books.get(symbol)
        if book is None:
            book = SymbolBook(symbol)
            self.books[symbol] = book
        return book

    def handle_risk(self, account: str, limit_val: int) -> None:
        self.max_notional[account] = limit_val

    def handle_place(
        self,
        order_id: int,
        account: str,
        symbol: str,
        side: int,
        order_type: int,
        price: int,
        qty: int,
        extra: int,
        stp: int,
    ) -> None:
        # Step A: Pre-trade risk check for LIMIT, ICEBERG, STOP_LIMIT
        if order_type in (TYPE_LIMIT, TYPE_ICEBERG, TYPE_STOP_LIMIT):
            cap = self.max_notional.get(account)
            if cap is not None:
                curr_notional = self.open_notional.get(account, 0)
                if curr_notional + qty * price > cap:
                    self.out.append(f"REJECTED {order_id} RISK_LIMIT")
                    return

        book = self._get_book(symbol)

        # Step B: STOP_LIMIT submission
        if order_type == TYPE_STOP_LIMIT:
            prio = self._next_prio()
            order = Order(
                order_id=order_id,
                account=account,
                symbol=symbol,
                side=side,
                order_type=TYPE_STOP_LIMIT,
                price=price,
                visible_qty=qty,
                hidden_qty=0,
                display_qty=0,
                stop_price=extra,
                stp=stp,
                prio=prio,
                state=STATE_PENDING_STOP,
            )
            self.active_orders[order_id] = order
            book.pending_stops_count += 1
            if side == SIDE_BUY:
                heappush(book.buy_stops, (extra, prio, order))
            else:
                heappush(book.sell_stops, (-extra, prio, order))
            self.open_notional[account] = self.open_notional.get(account, 0) + qty * price
            return

        # Step C: FOK atomicity check
        opp_side = book.asks if side == SIDE_BUY else book.bids
        if order_type == TYPE_FOK:
            if not opp_side.can_fill_fok(account, price, qty, stp):
                self.out.append(f"REJECTED {order_id} FOK_UNFILLABLE")
                return

        # Step D + Step E: Price-time priority matching and remainder handling
        display_qty = extra if order_type == TYPE_ICEBERG else 0
        order = Order(
            order_id=order_id,
            account=account,
            symbol=symbol,
            side=side,
            order_type=order_type,
            price=price,
            visible_qty=0,
            hidden_qty=0,
            display_qty=display_qty,
            stop_price=0,
            stp=stp,
            prio=0,
            state=STATE_INCOMING,
        )
        traded, min_px, max_px = self._execute_aggressor(book, order, qty)

        # Step F: STOP_LIMIT trigger cascade
        if traded:
            self._run_stop_cascade(book, min_px, max_px)

    def handle_cancel(self, order_id: int) -> None:
        order = self.active_orders.pop(order_id, None)
        if order is None:
            self.out.append(f"ERR {order_id} NOT_FOUND")
            return

        book = self.books[order.symbol]
        if order.state == STATE_RESTING:
            rem_total = order.visible_qty + order.hidden_qty
            self.open_notional[order.account] -= rem_total * order.price
            side_book = book.bids if order.side == SIDE_BUY else book.asks
            side_book.remove_order(order)
            self.out.append(f"CANCELLED {order_id} USER")
        elif order.state == STATE_PENDING_STOP:
            self.open_notional[order.account] -= order.visible_qty * order.price
            order.state = STATE_DONE
            book.pending_stops_count -= 1
            self.out.append(f"CANCELLED {order_id} USER")
        else:
            self.out.append(f"ERR {order_id} NOT_FOUND")

    def handle_modify(self, order_id: int, new_price: int, new_qty: int) -> None:
        if new_price < 1 or new_qty < 1:
            self.out.append(f"ERR {order_id} NOT_MODIFIABLE")
            return

        order = self.active_orders.get(order_id)
        if order is None or order.state != STATE_RESTING:
            self.out.append(f"ERR {order_id} NOT_MODIFIABLE")
            return

        old_total = order.visible_qty + order.hidden_qty
        old_price = order.price
        acct = order.account
        old_notional = old_total * old_price
        new_notional = new_qty * new_price

        cap = self.max_notional.get(acct)
        if cap is not None:
            if self.open_notional.get(acct, 0) - old_notional + new_notional > cap:
                self.out.append(f"REJECTED {order_id} RISK_LIMIT")
                return

        self.out.append(f"MODIFIED {order_id}")
        self.open_notional[acct] = self.open_notional.get(acct, 0) - old_notional

        book = self.books[order.symbol]
        own_side = book.bids if order.side == SIDE_BUY else book.asks

        # Case 1: Priority Preserved
        if new_price == old_price and new_qty <= old_total:
            own_side.shrink_in_place(order, new_qty)
            self.open_notional[acct] += new_notional
            return

        # Case 2: Priority Reset & Re-Match
        own_side.remove_order(order)
        del self.active_orders[order_id]
        order.price = new_price
        order.visible_qty = 0
        order.hidden_qty = 0
        order.state = STATE_INCOMING

        traded, min_px, max_px = self._execute_aggressor(book, order, new_qty)
        if traded:
            self._run_stop_cascade(book, min_px, max_px)

    def handle_book(self, symbol: str, depth: int) -> None:
        book = self.books.get(symbol)
        if book is None or depth <= 0:
            self.out.append(f"BOOK {symbol} BIDS NONE ASKS NONE")
            return
        bids_str = book.bids.format_depth(depth)
        asks_str = book.asks.format_depth(depth)
        self.out.append(f"BOOK {symbol} BIDS {bids_str} ASKS {asks_str}")

    def handle_stats(self, symbol: str) -> None:
        book = self.books.get(symbol)
        if book is None:
            self.out.append(
                f"STATS {symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0"
            )
            return
        last_str = "NONE" if book.last_trade_price is None else str(book.last_trade_price)
        open_cnt = book.bids.order_count + book.asks.order_count
        self.out.append(
            f"STATS {symbol} TRADES {book.trade_count} VOL {book.total_vol} "
            f"NOTIONAL {book.total_notional} LAST {last_str} "
            f"OPEN {open_cnt} STOPS {book.pending_stops_count}"
        )

    def _execute_aggressor(
        self, book: SymbolBook, order: Order, rem: int
    ) -> tuple[bool, int, int]:
        order.prio = self._next_prio()
        is_buy = order.side == SIDE_BUY
        opp_side = book.asks if is_buy else book.bids
        own_side = book.bids if is_buy else book.asks
        is_market = order.order_type == TYPE_MARKET
        opp_sign = opp_side.sign
        min_key = opp_sign * order.price

        traded = False
        min_px = 0
        max_px = 0
        cancelled_by_stp = False

        opp_keys = opp_side.sort_keys
        opp_levels = opp_side.levels
        order_stp = order.stp
        order_acct = order.account
        order_id = order.order_id
        sym = book.symbol

        while rem > 0 and opp_keys:
            best_key = opp_keys[-1]
            if not is_market and best_key < min_key:
                break
            best_px = opp_sign * best_key
            resting = opp_levels[best_px].head
            if resting is None:
                break

            if order_stp != STP_NONE and order_acct == resting.account:
                if order_stp == STP_CANCEL_NEWEST:
                    self.out.append(f"CANCELLED {order_id} STP")
                    cancelled_by_stp = True
                    rem = 0
                    break
                rest_rem = resting.visible_qty + resting.hidden_qty
                self.open_notional[resting.account] -= rest_rem * resting.price
                opp_side.remove_order(resting)
                self.active_orders.pop(resting.order_id, None)
                self.out.append(f"CANCELLED {resting.order_id} STP")
                continue

            fill_qty = rem if rem <= resting.visible_qty else resting.visible_qty
            exec_price = resting.price
            self.trade_seq += 1
            if is_buy:
                buy_id = order_id
                sell_id = resting.order_id
            else:
                buy_id = resting.order_id
                sell_id = order_id

            self.out.append(
                f"TRADE {self.trade_seq} {sym} {buy_id} {sell_id} {exec_price} {fill_qty}"
            )

            book.trade_count += 1
            book.total_vol += fill_qty
            book.total_notional += fill_qty * exec_price
            book.last_trade_price = exec_price
            if not traded:
                traded = True
                min_px = exec_price
                max_px = exec_price
            else:
                if exec_price < min_px:
                    min_px = exec_price
                if exec_price > max_px:
                    max_px = exec_price

            rem -= fill_qty
            self.open_notional[resting.account] -= fill_qty * resting.price

            if fill_qty == resting.visible_qty and resting.hidden_qty == 0:
                opp_side.remove_order(resting)
                resting.visible_qty = 0
                self.active_orders.pop(resting.order_id, None)
            else:
                opp_side.partial_fill_or_replenish(resting, fill_qty, self._next_prio)

        if rem > 0 and not cancelled_by_stp:
            otype = order.order_type
            if otype == TYPE_LIMIT:
                order.visible_qty = rem
                order.hidden_qty = 0
                own_side.add_order(order)
                self.active_orders[order_id] = order
                self.open_notional[order_acct] = (
                    self.open_notional.get(order_acct, 0) + rem * order.price
                )
            elif otype == TYPE_ICEBERG:
                vis = order.display_qty if order.display_qty <= rem else rem
                order.visible_qty = vis
                order.hidden_qty = rem - vis
                own_side.add_order(order)
                self.active_orders[order_id] = order
                self.open_notional[order_acct] = (
                    self.open_notional.get(order_acct, 0) + rem * order.price
                )
            elif otype == TYPE_IOC:
                self.out.append(f"CANCELLED {order_id} IOC")
                order.state = STATE_DONE
            elif otype == TYPE_MARKET:
                self.out.append(f"CANCELLED {order_id} MARKET_UNFILLED")
                order.state = STATE_DONE
        else:
            order.state = STATE_DONE

        return traded, min_px, max_px

    def _collect_triggered_stops(
        self, book: SymbolBook, min_px: int, max_px: int, queue: deque[Order]
    ) -> None:
        triggered: list[Order] = []
        buy_stops = book.buy_stops
        while buy_stops and buy_stops[0][0] <= max_px:
            _, _, s = heappop(buy_stops)
            if s.state == STATE_PENDING_STOP:
                s.state = STATE_TRIGGER_QUEUED
                book.pending_stops_count -= 1
                self.active_orders.pop(s.order_id, None)
                triggered.append(s)

        sell_stops = book.sell_stops
        while sell_stops and -sell_stops[0][0] >= min_px:
            _, _, s = heappop(sell_stops)
            if s.state == STATE_PENDING_STOP:
                s.state = STATE_TRIGGER_QUEUED
                book.pending_stops_count -= 1
                self.active_orders.pop(s.order_id, None)
                triggered.append(s)

        if triggered:
            if len(triggered) > 1:
                triggered.sort(key=lambda o: o.prio)
            queue.extend(triggered)

    def _run_stop_cascade(self, book: SymbolBook, min_px: int, max_px: int) -> None:
        if book.pending_stops_count == 0:
            return
        queue: deque[Order] = deque()
        self._collect_triggered_stops(book, min_px, max_px, queue)
        while queue:
            s = queue.popleft()
            self.out.append(f"TRIGGERED {s.order_id}")
            qty = s.visible_qty
            s.visible_qty = 0
            s.order_type = TYPE_LIMIT
            self.open_notional[s.account] -= qty * s.price
            traded, s_min_px, s_max_px = self._execute_aggressor(book, s, qty)
            if traded and book.pending_stops_count > 0:
                self._collect_triggered_stops(book, s_min_px, s_max_px, queue)


def main() -> None:
    engine = MatchingEngine()
    data = sys.stdin.read()
    for raw_line in data.splitlines():
        tokens = raw_line.split()
        if not tokens:
            continue
        cmd = tokens[0]
        if cmd == "END":
            break
        if cmd == "PLACE":
            engine.handle_place(
                int(tokens[1]),
                tokens[2],
                tokens[3],
                SIDE_MAP[tokens[4]],
                TYPE_MAP[tokens[5]],
                int(tokens[6]),
                int(tokens[7]),
                int(tokens[8]),
                STP_MAP[tokens[9]],
            )
        elif cmd == "CANCEL":
            engine.handle_cancel(int(tokens[1]))
        elif cmd == "MODIFY":
            engine.handle_modify(int(tokens[1]), int(tokens[2]), int(tokens[3]))
        elif cmd == "BOOK":
            engine.handle_book(tokens[1], int(tokens[2]))
        elif cmd == "STATS":
            engine.handle_stats(tokens[1])
        elif cmd == "RISK":
            engine.handle_risk(tokens[1], int(tokens[2]))

    if engine.out:
        sys.stdout.write("\n".join(engine.out) + "\n")


if __name__ == "__main__":
    main()
```

## Model: `gemini-hydrogen-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1219.0 ms | **Stress Time:** 278.0 ms
- **Single-File Compliant:** True

```python
import heapq
import sys
from collections import deque


class Order:
    __slots__ = (
        "order_id",
        "account",
        "symbol",
        "side",
        "otype",
        "price",
        "visible_qty",
        "hidden_qty",
        "display_qty",
        "stop_price",
        "stp",
        "prio",
        "active",
    )

    def __init__(
        self,
        order_id: int,
        account: str,
        symbol: str,
        side: str,
        otype: str,
        price: int,
        visible_qty: int,
        hidden_qty: int,
        display_qty: int,
        stop_price: int,
        stp: str,
        prio: int,
    ) -> None:
        self.order_id = order_id
        self.account = account
        self.symbol = symbol
        self.side = side
        self.otype = otype
        self.price = price
        self.visible_qty = visible_qty
        self.hidden_qty = hidden_qty
        self.display_qty = display_qty
        self.stop_price = stop_price
        self.stp = stp
        self.prio = prio
        self.active = True


class SymbolBook:
    __slots__ = (
        "symbol",
        "bids_heap",
        "asks_heap",
        "bid_levels",
        "ask_levels",
        "bid_price_heap",
        "ask_price_heap",
        "buy_stops_heap",
        "sell_stops_heap",
        "trade_count",
        "total_vol",
        "total_notional",
        "last_trade_price",
        "open_count",
        "stop_count",
    )

    def __init__(self, symbol: str) -> None:
        self.symbol = symbol
        self.bids_heap: list[tuple[int, int, int]] = []
        self.asks_heap: list[tuple[int, int, int]] = []
        self.bid_levels: dict[int, int] = {}
        self.ask_levels: dict[int, int] = {}
        self.bid_price_heap: list[int] = []
        self.ask_price_heap: list[int] = []
        self.buy_stops_heap: list[tuple[int, int, Order]] = []
        self.sell_stops_heap: list[tuple[int, int, Order]] = []
        self.trade_count = 0
        self.total_vol = 0
        self.total_notional = 0
        self.last_trade_price: int | None = None
        self.open_count = 0
        self.stop_count = 0

    def add_visible(self, side: str, price: int, qty: int) -> None:
        if qty <= 0:
            return
        if side == "BUY":
            prev = self.bid_levels.get(price, 0)
            if prev == 0:
                heapq.heappush(self.bid_price_heap, -price)
            self.bid_levels[price] = prev + qty
        else:
            prev = self.ask_levels.get(price, 0)
            if prev == 0:
                heapq.heappush(self.ask_price_heap, price)
            self.ask_levels[price] = prev + qty

    def remove_visible(self, side: str, price: int, qty: int) -> None:
        if qty <= 0:
            return
        levels = self.bid_levels if side == "BUY" else self.ask_levels
        new_qty = levels[price] - qty
        if new_qty <= 0:
            del levels[price]
        else:
            levels[price] = new_qty

    def push_resting(self, order: Order) -> None:
        if order.side == "BUY":
            heapq.heappush(self.bids_heap, (-order.price, order.prio, order.order_id))
        else:
            heapq.heappush(self.asks_heap, (order.price, order.prio, order.order_id))

    def get_book_str(self, depth: int) -> str:
        if depth <= 0:
            return f"BOOK {self.symbol} BIDS NONE ASKS NONE"

        bids_parts: list[str] = []
        popped_bids: list[int] = []
        seen_bids: set[int] = set()
        while self.bid_price_heap and len(bids_parts) < depth:
            neg_p = heapq.heappop(self.bid_price_heap)
            p = -neg_p
            if p in self.bid_levels and p not in seen_bids:
                seen_bids.add(p)
                bids_parts.append(f"{p}:{self.bid_levels[p]}")
                popped_bids.append(neg_p)
        for neg_p in popped_bids:
            heapq.heappush(self.bid_price_heap, neg_p)

        asks_parts: list[str] = []
        popped_asks: list[int] = []
        seen_asks: set[int] = set()
        while self.ask_price_heap and len(asks_parts) < depth:
            p = heapq.heappop(self.ask_price_heap)
            if p in self.ask_levels and p not in seen_asks:
                seen_asks.add(p)
                asks_parts.append(f"{p}:{self.ask_levels[p]}")
                popped_asks.append(p)
        for p in popped_asks:
            heapq.heappush(self.ask_price_heap, p)

        bids_str = ",".join(bids_parts) if bids_parts else "NONE"
        asks_str = ",".join(asks_parts) if asks_parts else "NONE"
        return f"BOOK {self.symbol} BIDS {bids_str} ASKS {asks_str}"


class MatchingEngine:
    def __init__(self) -> None:
        self.trade_seq = 0
        self.prio_seq = 0
        self.books: dict[str, SymbolBook] = {}
        self.orders_by_id: dict[int, Order] = {}
        self.max_notional: dict[str, int] = {}
        self.open_notional: dict[str, int] = {}
        self.out: list[str] = []

    def next_prio(self) -> int:
        self.prio_seq += 1
        return self.prio_seq

    def get_book(self, symbol: str) -> SymbolBook:
        book = self.books.get(symbol)
        if book is None:
            book = SymbolBook(symbol)
            self.books[symbol] = book
        return book

    def _can_fill_fok(
        self,
        book: SymbolBook,
        side: str,
        price: int,
        qty: int,
        account: str,
        stp: str,
    ) -> bool:
        opp_heap = book.asks_heap if side == "BUY" else book.bids_heap
        is_buy = side == "BUY"
        rem = qty
        saved_pops: list[tuple[int, int, int]] = []
        extra_heap: list[tuple[int, int, int]] = []
        sim_state: dict[int, tuple[int, int]] = {}  # order_id -> (vis, hid)
        cancelled_in_sim: set[int] = set()
        sim_prio = self.prio_seq + 1

        try:
            while rem > 0:
                while opp_heap:
                    top_key, top_prio, top_id = opp_heap[0]
                    o = self.orders_by_id.get(top_id)
                    if o is None or not o.active or o.prio != top_prio:
                        heapq.heappop(opp_heap)
                    else:
                        break

                use_extra = False
                if opp_heap and extra_heap:
                    if extra_heap[0] < opp_heap[0]:
                        use_extra = True
                elif extra_heap:
                    use_extra = True
                elif not opp_heap:
                    break

                if use_extra:
                    entry = heapq.heappop(extra_heap)
                else:
                    entry = heapq.heappop(opp_heap)
                    saved_pops.append(entry)

                key_price, _, oid = entry
                resting = self.orders_by_id[oid]
                if oid in cancelled_in_sim:
                    continue

                rest_price = resting.price
                if is_buy:
                    if rest_price > price:
                        break
                else:
                    if rest_price < price:
                        break

                if resting.account == account and stp != "NONE":
                    if stp == "CANCEL_NEWEST":
                        return False
                    if stp == "CANCEL_OLDEST":
                        cancelled_in_sim.add(oid)
                        continue

                if oid in sim_state:
                    vis, hid = sim_state[oid]
                else:
                    vis, hid = resting.visible_qty, resting.hidden_qty

                fill_qty = rem if rem < vis else vis
                rem -= fill_qty
                vis -= fill_qty

                if vis == 0 and hid > 0:
                    replenish = resting.display_qty if resting.display_qty < hid else hid
                    vis = replenish
                    hid -= replenish
                    sim_state[oid] = (vis, hid)
                    sim_prio += 1
                    heapq.heappush(extra_heap, (key_price, sim_prio, oid))
                else:
                    sim_state[oid] = (vis, hid)

            return rem == 0
        finally:
            for entry in saved_pops:
                heapq.heappush(opp_heap, entry)

    def _match_order(
        self,
        book: SymbolBook,
        order_id: int,
        account: str,
        side: str,
        otype: str,
        price: int,
        rem: int,
        display_qty: int,
        stp: str,
        prio: int,
        existing_order: Order | None = None,
    ) -> tuple[bool, int, int]:
        opp_heap = book.asks_heap if side == "BUY" else book.bids_heap
        is_buy = side == "BUY"
        is_market = otype == "MARKET"
        traded = False
        min_px = 0
        max_px = 0
        terminated_stp = False

        while rem > 0 and opp_heap:
            top_key, top_prio, top_id = opp_heap[0]
            resting = self.orders_by_id.get(top_id)
            if resting is None or not resting.active or resting.prio != top_prio:
                heapq.heappop(opp_heap)
                continue

            rest_price = resting.price
            if not is_market:
                if is_buy:
                    if rest_price > price:
                        break
                else:
                    if rest_price < price:
                        break

            if resting.account == account and stp != "NONE":
                if stp == "CANCEL_NEWEST":
                    self.out.append(f"CANCELLED {order_id} STP")
                    terminated_stp = True
                    rem = 0
                    break
                elif stp == "CANCEL_OLDEST":
                    heapq.heappop(opp_heap)
                    resting.active = False
                    del self.orders_by_id[top_id]
                    book.open_count -= 1
                    book.remove_visible(resting.side, rest_price, resting.visible_qty)
                    total_rem = resting.visible_qty + resting.hidden_qty
                    self.open_notional[resting.account] -= total_rem * rest_price
                    self.out.append(f"CANCELLED {top_id} STP")
                    continue

            fill_qty = rem if rem < resting.visible_qty else resting.visible_qty
            exec_price = rest_price

            self.trade_seq += 1
            if is_buy:
                buy_id, sell_id = order_id, top_id
            else:
                buy_id, sell_id = top_id, order_id
            self.out.append(
                f"TRADE {self.trade_seq} {book.symbol} {buy_id} {sell_id} {exec_price} {fill_qty}"
            )

            book.trade_count += 1
            book.total_vol += fill_qty
            book.total_notional += fill_qty * exec_price
            book.last_trade_price = exec_price

            if not traded:
                traded = True
                min_px = exec_price
                max_px = exec_price
            else:
                if exec_price < min_px:
                    min_px = exec_price
                if exec_price > max_px:
                    max_px = exec_price

            rem -= fill_qty
            resting.visible_qty -= fill_qty
            book.remove_visible(resting.side, rest_price, fill_qty)
            self.open_notional[resting.account] -= fill_qty * rest_price

            if resting.visible_qty == 0:
                heapq.heappop(opp_heap)
                if resting.hidden_qty > 0:
                    replenish = (
                        resting.display_qty
                        if resting.display_qty < resting.hidden_qty
                        else resting.hidden_qty
                    )
                    resting.visible_qty = replenish
                    resting.hidden_qty -= replenish
                    resting.prio = self.next_prio()
                    book.add_visible(resting.side, rest_price, replenish)
                    book.push_resting(resting)
                else:
                    resting.active = False
                    del self.orders_by_id[top_id]
                    book.open_count -= 1

        if rem > 0 and not terminated_stp:
            if otype == "LIMIT" or otype == "ICEBERG":
                if otype == "LIMIT":
                    vis = rem
                    hid = 0
                else:
                    vis = display_qty if display_qty < rem else rem
                    hid = rem - vis

                if existing_order is not None:
                    order = existing_order
                    order.price = price
                    order.visible_qty = vis
                    order.hidden_qty = hid
                    order.prio = prio
                    order.active = True
                else:
                    order = Order(
                        order_id=order_id,
                        account=account,
                        symbol=book.symbol,
                        side=side,
                        otype=otype,
                        price=price,
                        visible_qty=vis,
                        hidden_qty=hid,
                        display_qty=display_qty,
                        stop_price=0,
                        stp=stp,
                        prio=prio,
                    )
                self.orders_by_id[order_id] = order
                book.open_count += 1
                book.add_visible(side, price, vis)
                book.push_resting(order)
                self.open_notional[account] = (
                    self.open_notional.get(account, 0) + rem * price
                )
            elif otype == "IOC":
                self.out.append(f"CANCELLED {order_id} IOC")
            elif otype == "MARKET":
                self.out.append(f"CANCELLED {order_id} MARKET_UNFILLED")

        return traded, min_px, max_px

    def _collect_triggered_stops(
        self, book: SymbolBook, min_px: int, max_px: int
    ) -> list[Order]:
        triggered: list[Order] = []

        while book.buy_stops_heap and book.buy_stops_heap[0][0] <= max_px:
            _, _, s = heapq.heappop(book.buy_stops_heap)
            if s.active:
                s.active = False
                del self.orders_by_id[s.order_id]
                book.stop_count -= 1
                triggered.append(s)

        while book.sell_stops_heap and -book.sell_stops_heap[0][0] >= min_px:
            _, _, s = heapq.heappop(book.sell_stops_heap)
            if s.active:
                s.active = False
                del self.orders_by_id[s.order_id]
                book.stop_count -= 1
                triggered.append(s)

        if len(triggered) > 1:
            triggered.sort(key=lambda o: o.prio)
        return triggered

    def _run_stop_cascade(
        self, book: SymbolBook, init_min_px: int, init_max_px: int
    ) -> None:
        queue = deque(self._collect_triggered_stops(book, init_min_px, init_max_px))
        while queue:
            s = queue.popleft()
            self.out.append(f"TRIGGERED {s.order_id}")
            # Release stop's submitted open_notional; _match_order will add back any resting remainder.
            qty = s.visible_qty
            self.open_notional[s.account] -= qty * s.price
            new_prio = self.next_prio()
            traded, min_px, max_px = self._match_order(
                book=book,
                order_id=s.order_id,
                account=s.account,
                side=s.side,
                otype="LIMIT",
                price=s.price,
                rem=qty,
                display_qty=0,
                stp=s.stp,
                prio=new_prio,
                existing_order=None,
            )
            if traded:
                more = self._collect_triggered_stops(book, min_px, max_px)
                queue.extend(more)

    def handle_risk(self, account: str, max_notional: int) -> None:
        self.max_notional[account] = max_notional

    def handle_place(
        self,
        order_id: int,
        account: str,
        symbol: str,
        side: str,
        otype: str,
        price: int,
        qty: int,
        extra: int,
        stp: str,
    ) -> None:
        if otype in ("LIMIT", "ICEBERG", "STOP_LIMIT"):
            cap = self.max_notional.get(account)
            if cap is not None:
                cur = self.open_notional.get(account, 0)
                if cur + qty * price > cap:
                    self.out.append(f"REJECTED {order_id} RISK_LIMIT")
                    return

        book = self.get_book(symbol)

        if otype == "STOP_LIMIT":
            prio = self.next_prio()
            order = Order(
                order_id=order_id,
                account=account,
                symbol=symbol,
                side=side,
                otype="STOP_LIMIT",
                price=price,
                visible_qty=qty,
                hidden_qty=0,
                display_qty=0,
                stop_price=extra,
                stp=stp,
                prio=prio,
            )
            self.orders_by_id[order_id] = order
            book.stop_count += 1
            self.open_notional[account] = self.open_notional.get(account, 0) + qty * price
            if side == "BUY":
                heapq.heappush(book.buy_stops_heap, (extra, prio, order))
            else:
                heapq.heappush(book.sell_stops_heap, (-extra, prio, order))
            return

        if otype == "FOK":
            if not self._can_fill_fok(book, side, price, qty, account, stp):
                self.out.append(f"REJECTED {order_id} FOK_UNFILLABLE")
                return

        prio = self.next_prio()
        traded, min_px, max_px = self._match_order(
            book=book,
            order_id=order_id,
            account=account,
            side=side,
            otype=otype,
            price=price,
            rem=qty,
            display_qty=extra if otype == "ICEBERG" else 0,
            stp=stp,
            prio=prio,
        )
        if traded:
            self._run_stop_cascade(book, min_px, max_px)

    def handle_cancel(self, order_id: int) -> None:
        order = self.orders_by_id.get(order_id)
        if order is None or not order.active:
            self.out.append(f"ERR {order_id} NOT_FOUND")
            return

        order.active = False
        del self.orders_by_id[order_id]
        book = self.books[order.symbol]
        if order.otype == "STOP_LIMIT":
            book.stop_count -= 1
            self.open_notional[order.account] -= order.visible_qty * order.price
        else:
            book.open_count -= 1
            book.remove_visible(order.side, order.price, order.visible_qty)
            total_rem = order.visible_qty + order.hidden_qty
            self.open_notional[order.account] -= total_rem * order.price
        self.out.append(f"CANCELLED {order_id} USER")

    def handle_modify(self, order_id: int, new_price: int, new_qty: int) -> None:
        order = self.orders_by_id.get(order_id)
        if order is None or not order.active or order.otype == "STOP_LIMIT":
            self.out.append(f"ERR {order_id} NOT_MODIFIABLE")
            return

        old_price = order.price
        old_total_qty = order.visible_qty + order.hidden_qty
        account = order.account

        cap = self.max_notional.get(account)
        if cap is not None:
            cur = self.open_notional.get(account, 0)
            if cur - old_total_qty * old_price + new_qty * new_price > cap:
                self.out.append(f"REJECTED {order_id} RISK_LIMIT")
                return

        self.out.append(f"MODIFIED {order_id}")
        self.open_notional[account] -= old_total_qty * old_price
        book = self.books[order.symbol]

        if new_price == old_price and new_qty <= old_total_qty:
            if order.otype == "LIMIT":
                diff_vis = order.visible_qty - new_qty
                order.visible_qty = new_qty
                book.remove_visible(order.side, old_price, diff_vis)
            else:
                new_vis = order.visible_qty if order.visible_qty < new_qty else new_qty
                new_hid = new_qty - new_vis
                diff_vis = order.visible_qty - new_vis
                order.visible_qty = new_vis
                order.hidden_qty = new_hid
                if diff_vis > 0:
                    book.remove_visible(order.side, old_price, diff_vis)
            self.open_notional[account] += new_qty * new_price
        else:
            order.active = False
            del self.orders_by_id[order_id]
            book.open_count -= 1
            book.remove_visible(order.side, old_price, order.visible_qty)

            new_prio = self.next_prio()
            traded, min_px, max_px = self._match_order(
                book=book,
                order_id=order_id,
                account=account,
                side=order.side,
                otype=order.otype,
                price=new_price,
                rem=new_qty,
                display_qty=order.display_qty,
                stp=order.stp,
                prio=new_prio,
                existing_order=order,
            )
            if traded:
                self._run_stop_cascade(book, min_px, max_px)

    def handle_book(self, symbol: str, depth: int) -> None:
        book = self.books.get(symbol)
        if book is None:
            self.out.append(f"BOOK {symbol} BIDS NONE ASKS NONE")
        else:
            self.out.append(book.get_book_str(depth))

    def handle_stats(self, symbol: str) -> None:
        book = self.books.get(symbol)
        if book is None:
            self.out.append(
                f"STATS {symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0"
            )
        else:
            last_str = str(book.last_trade_price) if book.last_trade_price is not None else "NONE"
            self.out.append(
                f"STATS {symbol} TRADES {book.trade_count} VOL {book.total_vol} "
                f"NOTIONAL {book.total_notional} LAST {last_str} "
                f"OPEN {book.open_count} STOPS {book.stop_count}"
            )


def main() -> None:
    engine = MatchingEngine()
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        parts = line.split()
        cmd = parts[0]
        if cmd == "END":
            break
        elif cmd == "RISK":
            engine.handle_risk(parts[1], int(parts[2]))
        elif cmd == "PLACE":
            engine.handle_place(
                order_id=int(parts[1]),
                account=parts[2],
                symbol=parts[3],
                side=parts[4],
                otype=parts[5],
                price=int(parts[6]),
                qty=int(parts[7]),
                extra=int(parts[8]),
                stp=parts[9],
            )
        elif cmd == "CANCEL":
            engine.handle_cancel(int(parts[1]))
        elif cmd == "MODIFY":
            engine.handle_modify(int(parts[1]), int(parts[2]), int(parts[3]))
        elif cmd == "BOOK":
            engine.handle_book(parts[1], int(parts[2]))
        elif cmd == "STATS":
            engine.handle_stats(parts[1])

    if engine.out:
        sys.stdout.write("\n".join(engine.out) + "\n")


if __name__ == "__main__":
    main()
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1867.7 ms | **Stress Time:** 360.2 ms
- **Single-File Compliant:** True

```python
"""Aegis Limit Order Book & Continuous Clearing Engine."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
import heapq
import sys


@dataclass(slots=True)
class Order:
    """Represents a resting limit/iceberg order or pending stop-limit order."""

    order_id: int
    account: str
    symbol: str
    side: str
    order_type: str
    price: int
    visible_qty: int
    hidden_qty: int
    display_qty: int
    stop_price: int
    stp: str
    prio: int
    active: bool = True

    @property
    def total_qty(self) -> int:
        """Return total remaining quantity including hidden reserve."""
        return self.visible_qty + self.hidden_qty


@dataclass(slots=True)
class SymbolStats:
    """Cumulative trade statistics for a single symbol."""

    trade_count: int = 0
    total_vol: int = 0
    total_notional: int = 0
    last_price: int | None = None


class RiskLedger:
    """Tracks per-account max notional caps and open notional exposure."""

    def __init__(self) -> None:
        self.max_notional: dict[str, int] = {}
        self.open_notional: dict[str, int] = {}

    def set_limit(self, account: str, limit: int) -> None:
        """Set or update an account's maximum open notional limit."""
        self.max_notional[account] = limit

    def adjust(self, account: str, delta: int) -> None:
        """Adjust an account's current open notional by delta."""
        self.open_notional[account] = self.open_notional.get(account, 0) + delta

    def exceeds(self, account: str, delta: int) -> bool:
        """Return True if adding delta would exceed the account's cap."""
        cap = self.max_notional.get(account)
        if cap is None:
            return False
        return self.open_notional.get(account, 0) + delta > cap


class BookSide:
    """One side (bids or asks) of a symbol's limit order book."""

    def __init__(self, is_bid: bool) -> None:
        self.is_bid = is_bid
        self.order_heap: list[tuple[int, int, Order]] = []
        self.price_heap: list[int] = []
        self.levels: dict[int, int] = {}
        self.open_count = 0

    def price_key(self, price: int) -> int:
        """Return heap sort key for a price on this side."""
        return -price if self.is_bid else price

    def adjust_visible(self, price: int, delta: int) -> None:
        """Adjust visible liquidity at a price level and maintain price heap."""
        prev = self.levels.get(price, 0)
        nxt = prev + delta
        if nxt <= 0:
            self.levels.pop(price, None)
            return
        self.levels[price] = nxt
        if prev == 0:
            heapq.heappush(self.price_heap, self.price_key(price))

    def add_order(self, order: Order) -> None:
        """Insert a resting order onto this side of the book."""
        heapq.heappush(
            self.order_heap, (self.price_key(order.price), order.prio, order)
        )
        self.adjust_visible(order.price, order.visible_qty)
        self.open_count += 1

    def remove_order(self, order: Order) -> None:
        """Mark a resting order inactive and remove its visible quantity."""
        order.active = False
        self.adjust_visible(order.price, -order.visible_qty)
        self.open_count -= 1

    def peek_best(self) -> Order | None:
        """Return the highest-priority active resting order without popping."""
        while self.order_heap:
            _, prio, order = self.order_heap[0]
            if order.active and order.prio == prio:
                return order
            heapq.heappop(self.order_heap)
        return None

    def top_levels(self, depth: int) -> list[tuple[int, int]]:
        """Return up to depth aggregated visible price levels."""
        result: list[tuple[int, int]] = []
        repush: list[int] = []
        while self.price_heap and len(result) < depth:
            key = heapq.heappop(self.price_heap)
            px = -key if self.is_bid else key
            qty = self.levels.get(px, 0)
            if qty > 0 and (not result or result[-1][0] != px):
                result.append((px, qty))
                repush.append(key)
        for key in repush:
            heapq.heappush(self.price_heap, key)
        return result


class StopBook:
    """Pending STOP_LIMIT orders for a single symbol."""

    def __init__(self) -> None:
        self.buy_stops: list[tuple[int, int, Order]] = []
        self.sell_stops: list[tuple[int, int, Order]] = []
        self.stop_count = 0

    def add(self, order: Order) -> None:
        """Register a pending STOP_LIMIT order."""
        if order.side == "BUY":
            heapq.heappush(self.buy_stops, (order.stop_price, order.prio, order))
        else:
            heapq.heappush(self.sell_stops, (-order.stop_price, order.prio, order))
        self.stop_count += 1

    def pop_triggered(self, min_px: int, max_px: int) -> list[Order]:
        """Pop all pending stops triggered by [min_px, max_px] in prio order."""
        triggered: list[Order] = []
        for heap, threshold in ((self.buy_stops, max_px), (self.sell_stops, -min_px)):
            while heap and heap[0][0] <= threshold:
                _, _, order = heapq.heappop(heap)
                if order.active:
                    order.active = False
                    self.stop_count -= 1
                    triggered.append(order)
        triggered.sort(key=lambda o: o.prio)
        return triggered


class SymbolBook:
    """Order book, pending stops, and statistics for a single symbol."""

    def __init__(self, symbol: str) -> None:
        self.symbol = symbol
        self.bids = BookSide(is_bid=True)
        self.asks = BookSide(is_bid=False)
        self.stops = StopBook()
        self.stats = SymbolStats()

    def side_for(self, side: str) -> BookSide:
        """Return the BookSide matching the given side string."""
        return self.bids if side == "BUY" else self.asks

    def opposite_for(self, side: str) -> BookSide:
        """Return the opposite BookSide for matching."""
        return self.asks if side == "BUY" else self.bids

    def open_order_count(self) -> int:
        """Return total active resting orders across bids and asks."""
        return self.bids.open_count + self.asks.open_count


def _prices_cross(side: str, order_type: str, incoming_px: int, rest_px: int) -> bool:
    """Return True if an incoming order crosses a resting order's price."""
    if order_type == "MARKET":
        return True
    if side == "BUY":
        return rest_px <= incoming_px
    return rest_px >= incoming_px


def _pop_sim_best(
    opp_heap: list[tuple[int, int, Order]],
    sim_heap: list[tuple[int, int, Order]],
    popped: list[tuple[int, int, Order]],
) -> Order | None:
    """Pop the best active order across the real heap and simulation heap."""
    while opp_heap:
        _, prio, order = opp_heap[0]
        if order.active and order.prio == prio:
            break
        heapq.heappop(opp_heap)
    if not opp_heap and not sim_heap:
        return None
    if sim_heap and (not opp_heap or sim_heap[0][:2] < opp_heap[0][:2]):
        return heapq.heappop(sim_heap)[2]
    entry = heapq.heappop(opp_heap)
    popped.append(entry)
    return entry[2]


def _can_fill_fok(book: SymbolBook, incoming: Order, base_prio: int) -> bool:
    """Simulate FOK matching without mutating engine state."""
    opp = book.opposite_for(incoming.side)
    popped: list[tuple[int, int, Order]] = []
    sim_heap: list[tuple[int, int, Order]] = []
    sim_qty: dict[int, tuple[int, int]] = {}
    sim_prio = base_prio
    rem = incoming.visible_qty
    try:
        while rem > 0:
            best = _pop_sim_best(opp.order_heap, sim_heap, popped)
            if best is None or not _prices_cross(
                incoming.side, "FOK", incoming.price, best.price
            ):
                return False
            if incoming.account == best.account and incoming.stp != "NONE":
                if incoming.stp == "CANCEL_NEWEST":
                    return False
                continue
            rem, sim_prio = _sim_fill_step(
                opp, best, rem, sim_prio, sim_qty, sim_heap
            )
        return True
    finally:
        for entry in popped:
            heapq.heappush(opp.order_heap, entry)


def _sim_fill_step(
    opp: BookSide,
    best: Order,
    rem: int,
    sim_prio: int,
    sim_qty: dict[int, tuple[int, int]],
    sim_heap: list[tuple[int, int, Order]],
) -> tuple[int, int]:
    """Advance one simulated fill and replenish simulated iceberg if needed."""
    vis, hid = sim_qty.get(best.order_id, (best.visible_qty, best.hidden_qty))
    fill = min(rem, vis)
    rem -= fill
    vis -= fill
    if vis == 0 and hid > 0:
        new_vis = min(best.display_qty, hid)
        sim_qty[best.order_id] = (new_vis, hid - new_vis)
        sim_prio += 1
        heapq.heappush(sim_heap, (opp.price_key(best.price), sim_prio, best))
    return rem, sim_prio


class OrderMatcher:
    """Executes matching, iceberg replenishment, STP, and stop cascades."""

    def __init__(
        self,
        risk: RiskLedger,
        books: dict[str, SymbolBook],
        orders: dict[int, Order],
        out: list[str],
    ) -> None:
        self.risk = risk
        self.books = books
        self.orders = orders
        self.out = out
        self.trade_seq = 0
        self.prio_seq = 0

    def next_prio(self) -> int:
        """Advance and return the global monotonic priority sequence."""
        self.prio_seq += 1
        return self.prio_seq

    def _consume_resting(self, book: SymbolBook, resting: Order, fill: int) -> None:
        """Reduce resting order visible qty and replenish iceberg or remove."""
        opp = book.side_for(resting.side)
        opp.adjust_visible(resting.price, -fill)
        resting.visible_qty -= fill
        if resting.visible_qty > 0:
            return
        if resting.hidden_qty > 0:
            rep = min(resting.display_qty, resting.hidden_qty)
            resting.visible_qty = rep
            resting.hidden_qty -= rep
            resting.prio = self.next_prio()
            heapq.heappush(
                opp.order_heap, (opp.price_key(resting.price), resting.prio, resting)
            )
            opp.adjust_visible(resting.price, rep)
            return
        resting.active = False
        opp.open_count -= 1
        self.orders.pop(resting.order_id, None)

    def _execute_fill(self, book: SymbolBook, incoming: Order, resting: Order) -> int:
        """Execute a single fill between incoming and resting orders."""
        fill = min(incoming.visible_qty, resting.visible_qty)
        exec_px = resting.price
        self.trade_seq += 1
        buy_id = incoming.order_id if incoming.side == "BUY" else resting.order_id
        sell_id = resting.order_id if incoming.side == "BUY" else incoming.order_id
        self.out.append(
            f"TRADE {self.trade_seq} {book.symbol} {buy_id} {sell_id} {exec_px} {fill}"
        )
        stats = book.stats
        stats.trade_count += 1
        stats.total_vol += fill
        stats.total_notional += fill * exec_px
        stats.last_price = exec_px
        incoming.visible_qty -= fill
        self.risk.adjust(resting.account, -(fill * resting.price))
        self._consume_resting(book, resting, fill)
        return exec_px

    def _cancel_resting_stp(self, book: SymbolBook, resting: Order) -> None:
        """Cancel a resting order due to STP CANCEL_OLDEST."""
        book.side_for(resting.side).remove_order(resting)
        self.orders.pop(resting.order_id, None)
        self.risk.adjust(resting.account, -(resting.total_qty * resting.price))
        self.out.append(f"CANCELLED {resting.order_id} STP")

    def match_and_rest(self, book: SymbolBook, incoming: Order) -> tuple[int, int]:
        """Match incoming order against opposite book and handle remainder."""
        opp = book.opposite_for(incoming.side)
        min_px, max_px = 0, 0
        while incoming.visible_qty > 0:
            best = opp.peek_best()
            if best is None or not _prices_cross(
                incoming.side, incoming.order_type, incoming.price, best.price
            ):
                break
            if incoming.account == best.account and incoming.stp != "NONE":
                if incoming.stp == "CANCEL_NEWEST":
                    self.out.append(f"CANCELLED {incoming.order_id} STP")
                    return min_px, max_px
                self._cancel_resting_stp(book, best)
                continue
            exec_px = self._execute_fill(book, incoming, best)
            min_px = exec_px if min_px == 0 else min(min_px, exec_px)
            max_px = max(max_px, exec_px)
        self._rest_or_cancel(book, incoming)
        return min_px, max_px

    def _rest_or_cancel(self, book: SymbolBook, order: Order) -> None:
        """Handle post-match remainder for LIMIT, ICEBERG, IOC, and MARKET."""
        rem = order.visible_qty
        if rem <= 0:
            return
        if order.order_type == "IOC":
            self.out.append(f"CANCELLED {order.order_id} IOC")
            return
        if order.order_type == "MARKET":
            self.out.append(f"CANCELLED {order.order_id} MARKET_UNFILLED")
            return
        if order.order_type == "ICEBERG":
            vis = min(order.display_qty, rem)
            order.visible_qty = vis
            order.hidden_qty = rem - vis
        self.risk.adjust(order.account, rem * order.price)
        self.orders[order.order_id] = order
        book.side_for(order.side).add_order(order)

    def submit_and_cascade(self, book: SymbolBook, order: Order) -> None:
        """Match an order, rest any remainder, and run BFS stop cascade."""
        min_px, max_px = self.match_and_rest(book, order)
        if min_px == 0:
            return
        queue: deque[Order] = deque(book.stops.pop_triggered(min_px, max_px))
        while queue:
            stop = queue.popleft()
            self.orders.pop(stop.order_id, None)
            self.out.append(f"TRIGGERED {stop.order_id}")
            self.risk.adjust(stop.account, -(stop.visible_qty * stop.price))
            limit_order = Order(
                stop.order_id, stop.account, stop.symbol, stop.side, "LIMIT",
                stop.price, stop.visible_qty, 0, 0, 0, stop.stp, self.next_prio(),
            )
            s_min, s_max = self.match_and_rest(book, limit_order)
            if s_min > 0:
                queue.extend(book.stops.pop_triggered(s_min, s_max))


class MatchingEngine:
    """Command router and state container for the Aegis order book."""

    def __init__(self) -> None:
        self.risk = RiskLedger()
        self.books: dict[str, SymbolBook] = {}
        self.orders: dict[int, Order] = {}
        self.out: list[str] = []
        self.matcher = OrderMatcher(self.risk, self.books, self.orders, self.out)

    def _get_book(self, symbol: str) -> SymbolBook:
        book = self.books.get(symbol)
        if book is None:
            book = SymbolBook(symbol)
            self.books[symbol] = book
        return book

    def cmd_risk(self, tokens: list[str]) -> None:
        """Handle RISK <account> <max_notional>."""
        self.risk.set_limit(tokens[1], int(tokens[2]))

    def cmd_place(self, tokens: list[str]) -> None:
        """Handle PLACE command."""
        order_id = int(tokens[1])
        account, symbol, side, otype = tokens[2], tokens[3], tokens[4], tokens[5]
        price, qty, extra, stp = int(tokens[6]), int(tokens[7]), int(tokens[8]), tokens[9]
        if otype in ("LIMIT", "ICEBERG", "STOP_LIMIT") and self.risk.exceeds(
            account, qty * price
        ):
            self.out.append(f"REJECTED {order_id} RISK_LIMIT")
            return
        book = self._get_book(symbol)
        order = Order(
            order_id, account, symbol, side, otype, price, qty, 0,
            extra if otype == "ICEBERG" else 0,
            extra if otype == "STOP_LIMIT" else 0,
            stp, 0,
        )
        if otype == "FOK" and not _can_fill_fok(book, order, self.matcher.prio_seq):
            self.out.append(f"REJECTED {order_id} FOK_UNFILLABLE")
            return
        order.prio = self.matcher.next_prio()
        if otype == "STOP_LIMIT":
            self.risk.adjust(account, qty * price)
            self.orders[order_id] = order
            book.stops.add(order)
            return
        self.matcher.submit_and_cascade(book, order)

    def cmd_cancel(self, tokens: list[str]) -> None:
        """Handle CANCEL <order_id>."""
        order_id = int(tokens[1])
        order = self.orders.pop(order_id, None)
        if order is None or not order.active:
            self.out.append(f"ERR {order_id} NOT_FOUND")
            return
        book = self._get_book(order.symbol)
        if order.order_type == "STOP_LIMIT":
            order.active = False
            book.stops.stop_count -= 1
        else:
            book.side_for(order.side).remove_order(order)
        self.risk.adjust(order.account, -(order.total_qty * order.price))
        self.out.append(f"CANCELLED {order_id} USER")

    def cmd_modify(self, tokens: list[str]) -> None:
        """Handle MODIFY <order_id> <new_price> <new_qty>."""
        order_id, new_px, new_qty = int(tokens[1]), int(tokens[2]), int(tokens[3])
        order = self.orders.get(order_id)
        if order is None or not order.active or order.order_type == "STOP_LIMIT":
            self.out.append(f"ERR {order_id} NOT_MODIFIABLE")
            return
        old_total = order.total_qty
        delta_notional = (new_qty * new_px) - (old_total * order.price)
        if self.risk.exceeds(order.account, delta_notional):
            self.out.append(f"REJECTED {order_id} RISK_LIMIT")
            return
        self.out.append(f"MODIFIED {order_id}")
        book = self._get_book(order.symbol)
        if new_px == order.price and new_qty <= old_total:
            self._modify_in_place(book, order, new_qty, delta_notional)
            return
        self._modify_reset(book, order, new_px, new_qty)

    def _modify_in_place(
        self, book: SymbolBook, order: Order, new_qty: int, delta_notional: int
    ) -> None:
        """Shrink order quantity in place while preserving time priority."""
        self.risk.adjust(order.account, delta_notional)
        new_vis = new_qty if order.order_type == "LIMIT" else min(order.visible_qty, new_qty)
        book.side_for(order.side).adjust_visible(order.price, new_vis - order.visible_qty)
        order.visible_qty = new_vis
        order.hidden_qty = new_qty - new_vis

    def _modify_reset(
        self, book: SymbolBook, order: Order, new_px: int, new_qty: int
    ) -> None:
        """Cancel old resting order and re-submit with fresh priority."""
        self.risk.adjust(order.account, -(order.total_qty * order.price))
        book.side_for(order.side).remove_order(order)
        self.orders.pop(order.order_id, None)
        new_order = Order(
            order.order_id, order.account, order.symbol, order.side, order.order_type,
            new_px, new_qty, 0, order.display_qty, 0, order.stp, self.matcher.next_prio(),
        )
        self.matcher.submit_and_cascade(book, new_order)

    def cmd_book(self, tokens: list[str]) -> None:
        """Handle BOOK <symbol> <depth>."""
        symbol, depth = tokens[1], int(tokens[2])
        book = self.books.get(symbol)
        if book is None or depth == 0:
            self.out.append(f"BOOK {symbol} BIDS NONE ASKS NONE")
            return
        bids = book.bids.top_levels(depth)
        asks = book.asks.top_levels(depth)
        bids_str = ",".join(f"{px}:{qty}" for px, qty in bids) if bids else "NONE"
        asks_str = ",".join(f"{px}:{qty}" for px, qty in asks) if asks else "NONE"
        self.out.append(f"BOOK {symbol} BIDS {bids_str} ASKS {asks_str}")

    def cmd_stats(self, tokens: list[str]) -> None:
        """Handle STATS <symbol>."""
        symbol = tokens[1]
        book = self.books.get(symbol)
        if book is None:
            self.out.append(
                f"STATS {symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0"
            )
            return
        s = book.stats
        last_str = str(s.last_price) if s.last_price is not None else "NONE"
        self.out.append(
            f"STATS {symbol} TRADES {s.trade_count} VOL {s.total_vol} "
            f"NOTIONAL {s.total_notional} LAST {last_str} "
            f"OPEN {book.open_order_count()} STOPS {book.stops.stop_count}"
        )

    def process_line(self, line: str) -> bool:
        """Parse and execute a single command line; return False on END."""
        tokens = line.split()
        if not tokens:
            return True
        cmd = tokens[0]
        if cmd == "END":
            return False
        handlers = {
            "RISK": self.cmd_risk,
            "PLACE": self.cmd_place,
            "CANCEL": self.cmd_cancel,
            "MODIFY": self.cmd_modify,
            "BOOK": self.cmd_book,
            "STATS": self.cmd_stats,
        }
        handlers[cmd](tokens)
        return True


def main() -> None:
    """Read commands from stdin and write outputs to stdout."""
    engine = MatchingEngine()
    for line in sys.stdin:
        if not engine.process_line(line):
            break
    if engine.out:
        sys.stdout.write("\n".join(engine.out) + "\n")


if __name__ == "__main__":
    main()
```

## Model: `gemini-neon-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1998.9 ms | **Stress Time:** 383.2 ms
- **Single-File Compliant:** True

```python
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1218.9 ms | **Stress Time:** 255.8 ms
- **Single-File Compliant:** True

```python
from collections import deque
import heapq
import sys

STP_NONE = 0
STP_CANCEL_NEWEST = 1
STP_CANCEL_OLDEST = 2

STP_MAP = {
    "NONE": STP_NONE,
    "CANCEL_NEWEST": STP_CANCEL_NEWEST,
    "CANCEL_OLDEST": STP_CANCEL_OLDEST,
}


class Order:
    __slots__ = (
        "order_id",
        "account",
        "symbol",
        "is_buy",
        "is_iceberg",
        "price",
        "visible_qty",
        "hidden_qty",
        "display_qty",
        "stop_price",
        "stp",
        "prio",
        "prev",
        "next",
        "level",
    )

    def __init__(
        self,
        order_id: int,
        account: str,
        symbol: str,
        is_buy: bool,
        is_iceberg: bool,
        price: int,
        visible_qty: int,
        hidden_qty: int,
        display_qty: int,
        stop_price: int,
        stp: int,
        prio: int,
    ) -> None:
        self.order_id = order_id
        self.account = account
        self.symbol = symbol
        self.is_buy = is_buy
        self.is_iceberg = is_iceberg
        self.price = price
        self.visible_qty = visible_qty
        self.hidden_qty = hidden_qty
        self.display_qty = display_qty
        self.stop_price = stop_price
        self.stp = stp
        self.prio = prio
        self.prev: Order | None = None
        self.next: Order | None = None
        self.level: PriceLevel | None = None


class PriceLevel:
    __slots__ = ("price", "total_visible", "count", "head", "tail")

    def __init__(self, price: int) -> None:
        self.price = price
        self.total_visible = 0
        self.count = 0
        self.head: Order | None = None
        self.tail: Order | None = None

    def append(self, order: Order) -> None:
        order.prev = self.tail
        order.next = None
        order.level = self
        if self.tail is not None:
            self.tail.next = order
        else:
            self.head = order
        self.tail = order
        self.total_visible += order.visible_qty
        self.count += 1

    def remove(self, order: Order) -> None:
        prev_o = order.prev
        next_o = order.next
        if prev_o is not None:
            prev_o.next = next_o
        else:
            self.head = next_o
        if next_o is not None:
            next_o.prev = prev_o
        else:
            self.tail = prev_o
        order.prev = None
        order.next = None
        order.level = None
        self.total_visible -= order.visible_qty
        self.count -= 1

    def move_to_back(self, order: Order) -> None:
        if self.tail is order:
            return
        prev_o = order.prev
        next_o = order.next
        if prev_o is not None:
            prev_o.next = next_o
        else:
            self.head = next_o
        if next_o is not None:
            next_o.prev = prev_o
        order.prev = self.tail
        order.next = None
        if self.tail is not None:
            self.tail.next = order
        else:
            self.head = order
        self.tail = order


class SymbolBook:
    __slots__ = (
        "symbol",
        "bids",
        "asks",
        "bid_heap",
        "ask_heap",
        "buy_stop_heap",
        "sell_stop_heap",
        "open_count",
        "stop_count",
        "trade_count",
        "total_vol",
        "total_notional",
        "last_trade_price",
    )

    def __init__(self, symbol: str) -> None:
        self.symbol = symbol
        self.bids: dict[int, PriceLevel] = {}
        self.asks: dict[int, PriceLevel] = {}
        self.bid_heap: list[int] = []  # max-heap via negated prices
        self.ask_heap: list[int] = []  # min-heap of prices
        self.buy_stop_heap: list[tuple[int, int, int]] = []  # (stop_price, prio, order_id)
        self.sell_stop_heap: list[tuple[int, int, int]] = []  # (-stop_price, prio, order_id)
        self.open_count = 0
        self.stop_count = 0
        self.trade_count = 0
        self.total_vol = 0
        self.total_notional = 0
        self.last_trade_price: int | None = None

    def add_resting(self, order: Order) -> None:
        price = order.price
        if order.is_buy:
            level = self.bids.get(price)
            if level is None:
                level = PriceLevel(price)
                self.bids[price] = level
                heapq.heappush(self.bid_heap, -price)
        else:
            level = self.asks.get(price)
            if level is None:
                level = PriceLevel(price)
                self.asks[price] = level
                heapq.heappush(self.ask_heap, price)
        level.append(order)
        self.open_count += 1

    def remove_resting(self, order: Order) -> None:
        level = order.level
        if level is None:
            return
        level.remove(order)
        if level.count == 0:
            if order.is_buy:
                del self.bids[order.price]
            else:
                del self.asks[order.price]
        self.open_count -= 1

    def best_ask_level(self) -> PriceLevel | None:
        asks = self.asks
        heap = self.ask_heap
        while heap:
            px = heap[0]
            level = asks.get(px)
            if level is not None:
                return level
            heapq.heappop(heap)
        return None

    def best_bid_level(self) -> PriceLevel | None:
        bids = self.bids
        heap = self.bid_heap
        while heap:
            px = -heap[0]
            level = bids.get(px)
            if level is not None:
                return level
            heapq.heappop(heap)
        return None

    def top_levels_str(self, is_buy: bool, depth: int) -> str:
        levels = self.bids if is_buy else self.asks
        if depth <= 0 or not levels:
            return "NONE"
        n = len(levels)
        if depth <= 32 or depth < (n >> 2):
            heap = self.bid_heap if is_buy else self.ask_heap
            popped: list[int] = []
            seen: set[int] = set()
            parts: list[str] = []
            while heap and len(parts) < depth:
                raw = heapq.heappop(heap)
                px = -raw if is_buy else raw
                if px in seen:
                    continue
                level = levels.get(px)
                if level is None:
                    continue
                seen.add(px)
                popped.append(raw)
                parts.append(f"{px}:{level.total_visible}")
            for raw in popped:
                heapq.heappush(heap, raw)
            return ",".join(parts) if parts else "NONE"
        prices = sorted(levels.keys(), reverse=is_buy)
        return ",".join(f"{px}:{levels[px].total_visible}" for px in prices[:depth])


class MatchingEngine:
    __slots__ = (
        "books",
        "risk_limits",
        "open_notional",
        "active_orders",
        "pending_stops",
        "trade_seq",
        "prio_seq",
        "out",
    )

    def __init__(self) -> None:
        self.books: dict[str, SymbolBook] = {}
        self.risk_limits: dict[str, int] = {}
        self.open_notional: dict[str, int] = {}
        self.active_orders: dict[int, Order] = {}
        self.pending_stops: dict[int, Order] = {}
        self.trade_seq = 0
        self.prio_seq = 0
        self.out: list[str] = []

    def _get_book(self, symbol: str) -> SymbolBook:
        book = self.books.get(symbol)
        if book is None:
            book = SymbolBook(symbol)
            self.books[symbol] = book
        return book

    def _next_prio(self) -> int:
        self.prio_seq += 1
        return self.prio_seq

    def _simulate_fok(
        self, book: SymbolBook, account: str, is_buy: bool, price: int, qty: int, stp: int
    ) -> bool:
        rem = qty
        opp_levels = book.asks if is_buy else book.bids
        opp_heap = book.ask_heap if is_buy else book.bid_heap
        popped: list[int] = []
        seen: set[int] = set()
        fillable = False
        try:
            while opp_heap and rem > 0:
                raw = heapq.heappop(opp_heap)
                px = raw if is_buy else -raw
                if px in seen:
                    continue
                level = opp_levels.get(px)
                if level is None:
                    continue
                seen.add(px)
                popped.append(raw)
                if is_buy:
                    if px > price:
                        break
                else:
                    if px < price:
                        break

                extra_hidden = 0
                cur = level.head
                while cur is not None and rem > 0:
                    if cur.account == account and stp != STP_NONE:
                        if stp == STP_CANCEL_NEWEST:
                            return False
                        # STP_CANCEL_OLDEST skips this resting order completely
                        cur = cur.next
                        continue
                    vis = cur.visible_qty
                    if rem <= vis:
                        rem = 0
                        fillable = True
                        return True
                    rem -= vis
                    if cur.hidden_qty > 0:
                        extra_hidden += cur.hidden_qty
                    cur = cur.next

                if rem <= extra_hidden:
                    rem = 0
                    fillable = True
                    return True
                rem -= extra_hidden
            fillable = rem == 0
            return fillable
        finally:
            for raw in popped:
                heapq.heappush(opp_heap, raw)

    def _match_and_rest(
        self,
        book: SymbolBook,
        order_id: int,
        account: str,
        symbol: str,
        is_buy: bool,
        order_type: str,
        price: int,
        qty: int,
        display_qty: int,
        stp: int,
    ) -> tuple[int, int] | None:
        prio = self._next_prio()
        rem = qty
        is_market = order_type == "MARKET"
        cancelled_newest = False
        min_px = -1
        max_px = -1

        open_notional = self.open_notional
        active_orders = self.active_orders
        out = self.out

        while rem > 0:
            level = book.best_ask_level() if is_buy else book.best_bid_level()
            if level is None:
                break
            resting = level.head
            if resting is None:
                break
            r_price = resting.price
            if not is_market:
                if is_buy:
                    if r_price > price:
                        break
                else:
                    if r_price < price:
                        break

            if resting.account == account and stp != STP_NONE:
                if stp == STP_CANCEL_NEWEST:
                    out.append(f"CANCELLED {order_id} STP")
                    rem = 0
                    cancelled_newest = True
                    break
                # STP_CANCEL_OLDEST
                rem_total = resting.visible_qty + resting.hidden_qty
                open_notional[resting.account] = open_notional.get(resting.account, 0) - rem_total * r_price
                book.remove_resting(resting)
                del active_orders[resting.order_id]
                out.append(f"CANCELLED {resting.order_id} STP")
                continue

            fill_qty = rem if rem < resting.visible_qty else resting.visible_qty
            exec_price = r_price
            self.trade_seq += 1
            if is_buy:
                out.append(f"TRADE {self.trade_seq} {symbol} {order_id} {resting.order_id} {exec_price} {fill_qty}")
            else:
                out.append(f"TRADE {self.trade_seq} {symbol} {resting.order_id} {order_id} {exec_price} {fill_qty}")

            book.trade_count += 1
            book.total_vol += fill_qty
            book.total_notional += fill_qty * exec_price
            book.last_trade_price = exec_price

            if min_px == -1:
                min_px = exec_price
                max_px = exec_price
            else:
                if exec_price < min_px:
                    min_px = exec_price
                if exec_price > max_px:
                    max_px = exec_price

            rem -= fill_qty
            resting.visible_qty -= fill_qty
            level.total_visible -= fill_qty
            open_notional[resting.account] = open_notional.get(resting.account, 0) - fill_qty * r_price

            if resting.visible_qty == 0:
                if resting.hidden_qty > 0:
                    new_vis = resting.display_qty if resting.display_qty < resting.hidden_qty else resting.hidden_qty
                    resting.visible_qty = new_vis
                    resting.hidden_qty -= new_vis
                    level.total_visible += new_vis
                    resting.prio = self._next_prio()
                    level.move_to_back(resting)
                else:
                    book.remove_resting(resting)
                    del active_orders[resting.order_id]

        if rem > 0 and not cancelled_newest:
            if order_type == "LIMIT":
                new_order = Order(
                    order_id=order_id,
                    account=account,
                    symbol=symbol,
                    is_buy=is_buy,
                    is_iceberg=False,
                    price=price,
                    visible_qty=rem,
                    hidden_qty=0,
                    display_qty=0,
                    stop_price=0,
                    stp=stp,
                    prio=prio,
                )
                book.add_resting(new_order)
                active_orders[order_id] = new_order
                open_notional[account] = open_notional.get(account, 0) + rem * price
            elif order_type == "ICEBERG":
                vis = display_qty if display_qty < rem else rem
                hid = rem - vis
                new_order = Order(
                    order_id=order_id,
                    account=account,
                    symbol=symbol,
                    is_buy=is_buy,
                    is_iceberg=True,
                    price=price,
                    visible_qty=vis,
                    hidden_qty=hid,
                    display_qty=display_qty,
                    stop_price=0,
                    stp=stp,
                    prio=prio,
                )
                book.add_resting(new_order)
                active_orders[order_id] = new_order
                open_notional[account] = open_notional.get(account, 0) + rem * price
            elif order_type == "IOC":
                out.append(f"CANCELLED {order_id} IOC")
            elif order_type == "MARKET":
                out.append(f"CANCELLED {order_id} MARKET_UNFILLED")

        if min_px != -1:
            return (min_px, max_px)
        return None

    def _collect_triggered_stops(self, book: SymbolBook, min_px: int, max_px: int) -> list[Order]:
        triggered: list[Order] = []
        pending_stops = self.pending_stops

        buy_heap = book.buy_stop_heap
        while buy_heap and buy_heap[0][0] <= max_px:
            _, _, oid = heapq.heappop(buy_heap)
            stop_order = pending_stops.pop(oid, None)
            if stop_order is not None:
                book.stop_count -= 1
                triggered.append(stop_order)

        sell_heap = book.sell_stop_heap
        while sell_heap and -sell_heap[0][0] >= min_px:
            _, _, oid = heapq.heappop(sell_heap)
            stop_order = pending_stops.pop(oid, None)
            if stop_order is not None:
                book.stop_count -= 1
                triggered.append(stop_order)

        if len(triggered) > 1:
            triggered.sort(key=lambda o: o.prio)
        return triggered

    def _trigger_stops_bfs(self, book: SymbolBook, min_px: int, max_px: int) -> None:
        initial = self._collect_triggered_stops(book, min_px, max_px)
        if not initial:
            return
        queue = deque(initial)
        open_notional = self.open_notional
        out = self.out
        while queue:
            s = queue.popleft()
            out.append(f"TRIGGERED {s.order_id}")
            # Release pre-reserved stop notional before matching; _match_and_rest re-adds any resting remainder.
            open_notional[s.account] = open_notional.get(s.account, 0) - s.visible_qty * s.price
            px_range = self._match_and_rest(
                book=book,
                order_id=s.order_id,
                account=s.account,
                symbol=s.symbol,
                is_buy=s.is_buy,
                order_type="LIMIT",
                price=s.price,
                qty=s.visible_qty,
                display_qty=0,
                stp=s.stp,
            )
            if px_range is not None:
                more = self._collect_triggered_stops(book, px_range[0], px_range[1])
                if more:
                    queue.extend(more)

    def handle_risk(self, tokens: list[str]) -> None:
        account = tokens[1]
        max_notional = int(tokens[2])
        self.risk_limits[account] = max_notional

    def handle_place(self, tokens: list[str]) -> None:
        order_id = int(tokens[1])
        account = tokens[2]
        symbol = tokens[3]
        is_buy = tokens[4] == "BUY"
        order_type = tokens[5]
        price = int(tokens[6])
        qty = int(tokens[7])
        extra = int(tokens[8])
        stp = STP_MAP[tokens[9]]

        # Step A: Risk Check
        if order_type in ("LIMIT", "ICEBERG", "STOP_LIMIT"):
            limit = self.risk_limits.get(account)
            if limit is not None:
                if self.open_notional.get(account, 0) + qty * price > limit:
                    self.out.append(f"REJECTED {order_id} RISK_LIMIT")
                    return

        book = self._get_book(symbol)

        # Step B: STOP_LIMIT Submission
        if order_type == "STOP_LIMIT":
            prio = self._next_prio()
            stop_order = Order(
                order_id=order_id,
                account=account,
                symbol=symbol,
                is_buy=is_buy,
                is_iceberg=False,
                price=price,
                visible_qty=qty,
                hidden_qty=0,
                display_qty=0,
                stop_price=extra,
                stp=stp,
                prio=prio,
            )
            self.pending_stops[order_id] = stop_order
            book.stop_count += 1
            if is_buy:
                heapq.heappush(book.buy_stop_heap, (extra, prio, order_id))
            else:
                heapq.heappush(book.sell_stop_heap, (-extra, prio, order_id))
            self.open_notional[account] = self.open_notional.get(account, 0) + qty * price
            return

        # Step C: FOK Atomicity Check
        if order_type == "FOK":
            if not self._simulate_fok(book, account, is_buy, price, qty, stp):
                self.out.append(f"REJECTED {order_id} FOK_UNFILLABLE")
                return

        # Step D & E: Matching & Remainder Handling
        display_qty = extra if order_type == "ICEBERG" else 0
        px_range = self._match_and_rest(
            book=book,
            order_id=order_id,
            account=account,
            symbol=symbol,
            is_buy=is_buy,
            order_type=order_type,
            price=price,
            qty=qty,
            display_qty=display_qty,
            stp=stp,
        )

        # Step F: STOP_LIMIT Trigger Cascade (BFS)
        if px_range is not None:
            self._trigger_stops_bfs(book, px_range[0], px_range[1])

    def handle_cancel(self, tokens: list[str]) -> None:
        order_id = int(tokens[1])
        order = self.active_orders.pop(order_id, None)
        if order is not None:
            book = self.books[order.symbol]
            total_qty = order.visible_qty + order.hidden_qty
            self.open_notional[order.account] = self.open_notional.get(order.account, 0) - total_qty * order.price
            book.remove_resting(order)
            self.out.append(f"CANCELLED {order_id} USER")
            return

        stop_order = self.pending_stops.pop(order_id, None)
        if stop_order is not None:
            book = self.books[stop_order.symbol]
            book.stop_count -= 1
            self.open_notional[stop_order.account] = (
                self.open_notional.get(stop_order.account, 0) - stop_order.visible_qty * stop_order.price
            )
            self.out.append(f"CANCELLED {order_id} USER")
            return

        self.out.append(f"ERR {order_id} NOT_FOUND")

    def handle_modify(self, tokens: list[str]) -> None:
        order_id = int(tokens[1])
        new_price = int(tokens[2])
        new_qty = int(tokens[3])

        order = self.active_orders.get(order_id)
        if order is None:
            self.out.append(f"ERR {order_id} NOT_MODIFIABLE")
            return

        old_price = order.price
        old_total_qty = order.visible_qty + order.hidden_qty
        account = order.account
        cur_notional = self.open_notional.get(account, 0)

        limit = self.risk_limits.get(account)
        if limit is not None:
            if cur_notional - old_total_qty * old_price + new_qty * new_price > limit:
                self.out.append(f"REJECTED {order_id} RISK_LIMIT")
                return

        self.out.append(f"MODIFIED {order_id}")
        self.open_notional[account] = cur_notional - old_total_qty * old_price

        # Case 1: Priority Preserved
        if new_price == old_price and new_qty <= old_total_qty:
            level = order.level
            old_vis = order.visible_qty
            if order.is_iceberg:
                new_vis = old_vis if old_vis < new_qty else new_qty
                order.visible_qty = new_vis
                order.hidden_qty = new_qty - new_vis
            else:
                order.visible_qty = new_qty
            if level is not None:
                level.total_visible += order.visible_qty - old_vis
            self.open_notional[account] = self.open_notional[account] + new_qty * new_price
            return

        # Case 2: Priority Reset & Re-Match
        book = self.books[order.symbol]
        book.remove_resting(order)
        del self.active_orders[order_id]

        order_type = "ICEBERG" if order.is_iceberg else "LIMIT"
        px_range = self._match_and_rest(
            book=book,
            order_id=order_id,
            account=account,
            symbol=order.symbol,
            is_buy=order.is_buy,
            order_type=order_type,
            price=new_price,
            qty=new_qty,
            display_qty=order.display_qty,
            stp=order.stp,
        )
        if px_range is not None:
            self._trigger_stops_bfs(book, px_range[0], px_range[1])

    def handle_book(self, tokens: list[str]) -> None:
        symbol = tokens[1]
        depth = int(tokens[2])
        book = self.books.get(symbol)
        if book is None:
            self.out.append(f"BOOK {symbol} BIDS NONE ASKS NONE")
            return
        bids_str = book.top_levels_str(True, depth)
        asks_str = book.top_levels_str(False, depth)
        self.out.append(f"BOOK {symbol} BIDS {bids_str} ASKS {asks_str}")

    def handle_stats(self, tokens: list[str]) -> None:
        symbol = tokens[1]
        book = self.books.get(symbol)
        if book is None:
            self.out.append(f"STATS {symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0")
            return
        last_str = "NONE" if book.last_trade_price is None else str(book.last_trade_price)
        self.out.append(
            f"STATS {symbol} TRADES {book.trade_count} VOL {book.total_vol} "
            f"NOTIONAL {book.total_notional} LAST {last_str} OPEN {book.open_count} STOPS {book.stop_count}"
        )

    def run(self) -> None:
        for line in sys.stdin:
            tokens = line.split()
            if not tokens:
                continue
            cmd = tokens[0]
            if cmd == "END":
                break
            elif cmd == "PLACE":
                self.handle_place(tokens)
            elif cmd == "CANCEL":
                self.handle_cancel(tokens)
            elif cmd == "MODIFY":
                self.handle_modify(tokens)
            elif cmd == "BOOK":
                self.handle_book(tokens)
            elif cmd == "STATS":
                self.handle_stats(tokens)
            elif cmd == "RISK":
                self.handle_risk(tokens)

        if self.out:
            sys.stdout.write("\n".join(self.out) + "\n")


if __name__ == "__main__":
    MatchingEngine().run()
```
