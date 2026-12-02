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
