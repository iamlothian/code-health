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
