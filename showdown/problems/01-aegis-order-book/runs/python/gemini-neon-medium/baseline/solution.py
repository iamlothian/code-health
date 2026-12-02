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
