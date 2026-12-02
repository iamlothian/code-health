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
