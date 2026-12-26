import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {

    enum Side {
        BUY, SELL
    }

    enum OrderType {
        LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT
    }

    enum StpMode {
        NONE, CANCEL_NEWEST, CANCEL_OLDEST
    }

    enum OrderState {
        RESTING, PENDING_STOP, DONE
    }

    static final class AccountRisk {
        long openNotional = 0L;
        boolean hasLimit = false;
        long maxNotional = 0L;

        boolean canAdd(long addedNotional) {
            if (!hasLimit) {
                return true;
            }
            if (openNotional > maxNotional) {
                return false;
            }
            return addedNotional <= maxNotional - openNotional;
        }

        boolean canModify(long oldNotional, long newNotional) {
            if (!hasLimit) {
                return true;
            }
            long base = openNotional - oldNotional;
            if (base > maxNotional) {
                return false;
            }
            return newNotional <= maxNotional - base;
        }
    }

    static final class Order {
        final long id;
        final String account;
        final String symbol;
        final Side side;
        OrderType type;
        final StpMode stp;
        long price;
        final long displayQty;
        final long stopPrice;
        long visibleQty;
        long hiddenQty;
        long prio;
        OrderState state = OrderState.DONE;

        PriceLevel level;
        Order prev;
        Order next;

        Order(long id, String account, String symbol, Side side, OrderType type,
              long price, long qty, long extra, StpMode stp) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.displayQty = (type == OrderType.ICEBERG) ? extra : 0L;
            this.stopPrice = (type == OrderType.STOP_LIMIT) ? extra : 0L;
            this.visibleQty = qty;
            this.hiddenQty = 0L;
            this.stp = stp;
        }

        long totalRemainingQty() {
            return visibleQty + hiddenQty;
        }
    }

    static final class PriceLevel {
        final long price;
        long totalVisibleQty = 0L;
        Order head;
        Order tail;

        PriceLevel(long price) {
            this.price = price;
        }

        void addLast(Order order) {
            order.level = this;
            order.prev = tail;
            order.next = null;
            if (tail != null) {
                tail.next = order;
            } else {
                head = order;
            }
            tail = order;
            totalVisibleQty += order.visibleQty;
        }

        void remove(Order order) {
            totalVisibleQty -= order.visibleQty;
            if (order.prev != null) {
                order.prev.next = order.next;
            } else {
                head = order.next;
            }
            if (order.next != null) {
                order.next.prev = order.prev;
            } else {
                tail = order.prev;
            }
            order.level = null;
            order.prev = null;
            order.next = null;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class SimIceberg {
        final Order order;
        final long visibleQty;
        final long hiddenQty;

        SimIceberg(Order order, long visibleQty, long hiddenQty) {
            this.order = order;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
        }
    }

    static final class MatchResult {
        boolean traded = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;

        void recordTrade(long px) {
            traded = true;
            if (px < minPx) {
                minPx = px;
            }
            if (px > maxPx) {
                maxPx = px;
            }
        }
    }

    static final class SymbolBook {
        final String symbol;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> buyStops = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> sellStops = new TreeMap<>();

        long tradeCount = 0L;
        long totalVol = 0L;
        long totalNotional = 0L;
        long lastTradePrice = 0L;
        boolean hasTrade = false;
        int openOrderCount = 0;
        int pendingStopCount = 0;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }

        TreeMap<Long, PriceLevel> sideBook(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, PriceLevel> oppositeBook(Side side) {
            return side == Side.BUY ? asks : bids;
        }

        TreeMap<Long, LinkedHashSet<Order>> stopBook(Side side) {
            return side == Side.BUY ? buyStops : sellStops;
        }
    }

    static final class MatchingEngine {
        private static final Comparator<Order> BY_PRIO_ASC = Comparator.comparingLong(o -> o.prio);

        private long tradeSeq = 0L;
        private long prioSeq = 0L;
        private final Map<String, AccountRisk> accounts = new HashMap<>();
        private final Map<String, SymbolBook> books = new HashMap<>();
        private final Map<Long, Order> liveOrders = new HashMap<>();
        private final PrintWriter out;

        MatchingEngine(PrintWriter out) {
            this.out = out;
        }

        private AccountRisk getAccount(String name) {
            return accounts.computeIfAbsent(name, k -> new AccountRisk());
        }

        private SymbolBook getBook(String symbol) {
            return books.computeIfAbsent(symbol, SymbolBook::new);
        }

        void handleRisk(String account, long maxNotional) {
            AccountRisk risk = getAccount(account);
            risk.hasLimit = true;
            risk.maxNotional = maxNotional;
        }

        void handlePlace(long orderId, String account, String symbol, Side side, OrderType type,
                         long price, long qty, long extra, StpMode stp) {
            AccountRisk acc = getAccount(account);

            // Step A: Pre-trade risk check
            if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
                long notional = qty * price;
                if (!acc.canAdd(notional)) {
                    out.print("REJECTED ");
                    out.print(orderId);
                    out.println(" RISK_LIMIT");
                    return;
                }
            }

            SymbolBook book = getBook(symbol);
            Order order = new Order(orderId, account, symbol, side, type, price, qty, extra, stp);

            // Step B: STOP_LIMIT submission
            if (type == OrderType.STOP_LIMIT) {
                order.prio = ++prioSeq;
                order.state = OrderState.PENDING_STOP;
                addPendingStop(book, order);
                liveOrders.put(orderId, order);
                acc.openNotional += qty * price;
                return;
            }

            // Step C: FOK atomicity check
            if (type == OrderType.FOK) {
                if (!canFillFok(book, order, qty)) {
                    out.print("REJECTED ");
                    out.print(orderId);
                    out.println(" FOK_UNFILLABLE");
                    return;
                }
            }

            // Step D + Step E
            MatchResult res = executeMatchingAndRest(book, order, qty);

            // Step F: STOP_LIMIT trigger cascade
            if (res.traded) {
                triggerStopCascade(book, res.minPx, res.maxPx);
            }
        }

        void handleCancel(long orderId) {
            Order order = liveOrders.get(orderId);
            if (order == null) {
                out.print("ERR ");
                out.print(orderId);
                out.println(" NOT_FOUND");
                return;
            }
            SymbolBook book = getBook(order.symbol);
            AccountRisk acc = getAccount(order.account);
            long remNotional = order.totalRemainingQty() * order.price;
            acc.openNotional -= remNotional;

            if (order.state == OrderState.RESTING) {
                removeRestingOrder(book, order);
            } else if (order.state == OrderState.PENDING_STOP) {
                removePendingStop(book, order);
            }
            order.state = OrderState.DONE;
            liveOrders.remove(orderId);

            out.print("CANCELLED ");
            out.print(orderId);
            out.println(" USER");
        }

        void handleModify(long orderId, long newPrice, long newQty) {
            Order order = liveOrders.get(orderId);
            if (order == null || order.state != OrderState.RESTING
                    || (order.type != OrderType.LIMIT && order.type != OrderType.ICEBERG)) {
                out.print("ERR ");
                out.print(orderId);
                out.println(" NOT_MODIFIABLE");
                return;
            }

            AccountRisk acc = getAccount(order.account);
            long oldTotalQty = order.totalRemainingQty();
            long oldNotional = oldTotalQty * order.price;
            long newNotional = newQty * newPrice;

            if (!acc.canModify(oldNotional, newNotional)) {
                out.print("REJECTED ");
                out.print(orderId);
                out.println(" RISK_LIMIT");
                return;
            }

            out.print("MODIFIED ");
            out.println(orderId);

            acc.openNotional -= oldNotional;

            // Case 1: Priority preserved
            if (newPrice == order.price && newQty <= oldTotalQty) {
                if (order.type == OrderType.LIMIT) {
                    long deltaVis = newQty - order.visibleQty;
                    order.visibleQty = newQty;
                    order.level.totalVisibleQty += deltaVis;
                } else {
                    long newVis = Math.min(order.visibleQty, newQty);
                    long deltaVis = newVis - order.visibleQty;
                    order.visibleQty = newVis;
                    order.hiddenQty = newQty - newVis;
                    order.level.totalVisibleQty += deltaVis;
                }
                acc.openNotional += newNotional;
                return;
            }

            // Case 2: Priority reset & re-match
            SymbolBook book = getBook(order.symbol);
            removeRestingOrder(book, order);
            liveOrders.remove(orderId);
            order.state = OrderState.DONE;
            order.price = newPrice;
            order.visibleQty = newQty;
            order.hiddenQty = 0L;

            MatchResult res = executeMatchingAndRest(book, order, newQty);
            if (res.traded) {
                triggerStopCascade(book, res.minPx, res.maxPx);
            }
        }

        void handleBook(String symbol, long depth) {
            SymbolBook book = books.get(symbol);
            out.print("BOOK ");
            out.print(symbol);
            out.print(" BIDS ");
            if (book == null || depth <= 0 || book.bids.isEmpty()) {
                out.print("NONE");
            } else {
                writeBookSide(book.bids, depth);
            }
            out.print(" ASKS ");
            if (book == null || depth <= 0 || book.asks.isEmpty()) {
                out.println("NONE");
            } else {
                writeBookSide(book.asks, depth);
                out.println();
            }
        }

        private void writeBookSide(TreeMap<Long, PriceLevel> sideBook, long depth) {
            long count = 0;
            for (PriceLevel lvl : sideBook.values()) {
                if (count > 0) {
                    out.print(',');
                }
                out.print(lvl.price);
                out.print(':');
                out.print(lvl.totalVisibleQty);
                count++;
                if (count == depth) {
                    break;
                }
            }
        }

        void handleStats(String symbol) {
            SymbolBook book = books.get(symbol);
            out.print("STATS ");
            out.print(symbol);
            if (book == null) {
                out.println(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
                return;
            }
            out.print(" TRADES ");
            out.print(book.tradeCount);
            out.print(" VOL ");
            out.print(book.totalVol);
            out.print(" NOTIONAL ");
            out.print(book.totalNotional);
            out.print(" LAST ");
            if (book.hasTrade) {
                out.print(book.lastTradePrice);
            } else {
                out.print("NONE");
            }
            out.print(" OPEN ");
            out.print(book.openOrderCount);
            out.print(" STOPS ");
            out.println(book.pendingStopCount);
        }

        private boolean priceCrosses(Side incomingSide, OrderType incomingType, long incomingPrice, long restingPrice) {
            if (incomingType == OrderType.MARKET) {
                return true;
            }
            return incomingSide == Side.BUY ? (restingPrice <= incomingPrice) : (restingPrice >= incomingPrice);
        }

        private boolean canFillFok(SymbolBook book, Order incoming, long qty) {
            long rem = qty;
            TreeMap<Long, PriceLevel> oppBook = book.oppositeBook(incoming.side);
            ArrayDeque<SimIceberg> replenished = null;

            for (PriceLevel level : oppBook.values()) {
                if (!priceCrosses(incoming.side, incoming.type, incoming.price, level.price)) {
                    break;
                }
                Order curr = level.head;
                if (replenished != null) {
                    replenished.clear();
                }

                while (rem > 0) {
                    if (curr != null) {
                        Order resting = curr;
                        curr = curr.next;

                        if (incoming.stp != StpMode.NONE && incoming.account.equals(resting.account)) {
                            if (incoming.stp == StpMode.CANCEL_NEWEST) {
                                return false;
                            }
                            // CANCEL_OLDEST: skip resting completely
                            continue;
                        }

                        long fill = Math.min(rem, resting.visibleQty);
                        rem -= fill;
                        if (fill == resting.visibleQty && resting.hiddenQty > 0) {
                            if (replenished == null) {
                                replenished = new ArrayDeque<>();
                            }
                            long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                            long nextHid = resting.hiddenQty - nextVis;
                            replenished.addLast(new SimIceberg(resting, nextVis, nextHid));
                        }
                    } else if (replenished != null && !replenished.isEmpty()) {
                        SimIceberg sim = replenished.pollFirst();
                        long fill = Math.min(rem, sim.visibleQty);
                        rem -= fill;
                        if (fill == sim.visibleQty && sim.hiddenQty > 0) {
                            long nextVis = Math.min(sim.order.displayQty, sim.hiddenQty);
                            long nextHid = sim.hiddenQty - nextVis;
                            replenished.addLast(new SimIceberg(sim.order, nextVis, nextHid));
                        }
                    } else {
                        break;
                    }
                }

                if (rem == 0) {
                    return true;
                }
            }
            return rem == 0;
        }

        private MatchResult executeMatchingAndRest(SymbolBook book, Order incoming, long initialQty) {
            incoming.prio = ++prioSeq;
            long rem = initialQty;
            boolean cancelledByStp = false;
            MatchResult result = new MatchResult();
            TreeMap<Long, PriceLevel> oppBook = book.oppositeBook(incoming.side);

            while (rem > 0 && !oppBook.isEmpty()) {
                Map.Entry<Long, PriceLevel> bestEntry = oppBook.firstEntry();
                PriceLevel bestLevel = bestEntry.getValue();
                if (!priceCrosses(incoming.side, incoming.type, incoming.price, bestLevel.price)) {
                    break;
                }

                Order resting = bestLevel.head;
                if (incoming.stp != StpMode.NONE && incoming.account.equals(resting.account)) {
                    if (incoming.stp == StpMode.CANCEL_NEWEST) {
                        out.print("CANCELLED ");
                        out.print(incoming.id);
                        out.println(" STP");
                        rem = 0L;
                        cancelledByStp = true;
                        break;
                    } else {
                        // CANCEL_OLDEST
                        AccountRisk restAcc = getAccount(resting.account);
                        restAcc.openNotional -= resting.totalRemainingQty() * resting.price;
                        removeRestingOrder(book, resting);
                        resting.state = OrderState.DONE;
                        liveOrders.remove(resting.id);
                        out.print("CANCELLED ");
                        out.print(resting.id);
                        out.println(" STP");
                        continue;
                    }
                }

                long fillQty = Math.min(rem, resting.visibleQty);
                long execPrice = resting.price;
                long seq = ++tradeSeq;

                long buyId = incoming.side == Side.BUY ? incoming.id : resting.id;
                long sellId = incoming.side == Side.SELL ? incoming.id : resting.id;

                out.print("TRADE ");
                out.print(seq);
                out.print(' ');
                out.print(book.symbol);
                out.print(' ');
                out.print(buyId);
                out.print(' ');
                out.print(sellId);
                out.print(' ');
                out.print(execPrice);
                out.print(' ');
                out.println(fillQty);

                book.tradeCount++;
                book.totalVol += fillQty;
                book.totalNotional += fillQty * execPrice;
                book.lastTradePrice = execPrice;
                book.hasTrade = true;
                result.recordTrade(execPrice);

                rem -= fillQty;
                resting.visibleQty -= fillQty;
                bestLevel.totalVisibleQty -= fillQty;

                AccountRisk restAcc = getAccount(resting.account);
                restAcc.openNotional -= fillQty * resting.price;

                if (resting.visibleQty == 0L) {
                    if (resting.hiddenQty > 0L) {
                        // Iceberg replenishment: detach from head, replenish, assign fresh prio, append to tail
                        bestLevel.remove(resting);
                        long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                        resting.visibleQty = nextVis;
                        resting.hiddenQty -= nextVis;
                        resting.prio = ++prioSeq;
                        bestLevel.addLast(resting);
                    } else {
                        removeRestingOrder(book, resting);
                        resting.state = OrderState.DONE;
                        liveOrders.remove(resting.id);
                    }
                }
            }

            // Step E: Post-match remainder handling
            if (rem > 0L && !cancelledByStp) {
                if (incoming.type == OrderType.LIMIT) {
                    incoming.visibleQty = rem;
                    incoming.hiddenQty = 0L;
                    restOrder(book, incoming);
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                } else if (incoming.type == OrderType.ICEBERG) {
                    long vis = Math.min(incoming.displayQty, rem);
                    incoming.visibleQty = vis;
                    incoming.hiddenQty = rem - vis;
                    restOrder(book, incoming);
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                } else if (incoming.type == OrderType.IOC) {
                    out.print("CANCELLED ");
                    out.print(incoming.id);
                    out.println(" IOC");
                } else if (incoming.type == OrderType.MARKET) {
                    out.print("CANCELLED ");
                    out.print(incoming.id);
                    out.println(" MARKET_UNFILLED");
                }
            }

            return result;
        }

        private void triggerStopCascade(SymbolBook book, long initialMinPx, long initialMaxPx) {
            ArrayDeque<Order> queue = new ArrayDeque<>();
            collectTriggeredStops(book, initialMinPx, initialMaxPx, queue);

            while (!queue.isEmpty()) {
                Order stop = queue.pollFirst();
                out.print("TRIGGERED ");
                out.println(stop.id);

                // Release the stop's reserved notional before Step D+E (Step E will re-add any resting remainder)
                long stopQty = stop.totalRemainingQty();
                getAccount(stop.account).openNotional -= stopQty * stop.price;
                liveOrders.remove(stop.id);
                stop.state = OrderState.DONE;
                stop.type = OrderType.LIMIT;

                MatchResult res = executeMatchingAndRest(book, stop, stopQty);
                if (res.traded) {
                    collectTriggeredStops(book, res.minPx, res.maxPx, queue);
                }
            }
        }

        private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
            List<Order> triggered = null;

            // BUY stops trigger iff stopPrice <= maxPx
            if (!book.buyStops.isEmpty()) {
                Iterator<Map.Entry<Long, LinkedHashSet<Order>>> it =
                        book.buyStops.headMap(maxPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    LinkedHashSet<Order> set = it.next().getValue();
                    if (triggered == null) {
                        triggered = new ArrayList<>();
                    }
                    triggered.addAll(set);
                    book.pendingStopCount -= set.size();
                    it.remove();
                }
            }

            // SELL stops trigger iff stopPrice >= minPx
            if (!book.sellStops.isEmpty()) {
                Iterator<Map.Entry<Long, LinkedHashSet<Order>>> it =
                        book.sellStops.tailMap(minPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    LinkedHashSet<Order> set = it.next().getValue();
                    if (triggered == null) {
                        triggered = new ArrayList<>();
                    }
                    triggered.addAll(set);
                    book.pendingStopCount -= set.size();
                    it.remove();
                }
            }

            if (triggered != null && !triggered.isEmpty()) {
                triggered.sort(BY_PRIO_ASC);
                for (Order o : triggered) {
                    queue.addLast(o);
                }
            }
        }

        private void restOrder(SymbolBook book, Order order) {
            TreeMap<Long, PriceLevel> sideBook = book.sideBook(order.side);
            PriceLevel level = sideBook.computeIfAbsent(order.price, PriceLevel::new);
            level.addLast(order);
            order.state = OrderState.RESTING;
            book.openOrderCount++;
            liveOrders.put(order.id, order);
        }

        private void removeRestingOrder(SymbolBook book, Order order) {
            PriceLevel level = order.level;
            level.remove(order);
            if (level.isEmpty()) {
                book.sideBook(order.side).remove(level.price);
            }
            book.openOrderCount--;
        }

        private void addPendingStop(SymbolBook book, Order order) {
            TreeMap<Long, LinkedHashSet<Order>> stopBook = book.stopBook(order.side);
            stopBook.computeIfAbsent(order.stopPrice, k -> new LinkedHashSet<>()).add(order);
            book.pendingStopCount++;
        }

        private void removePendingStop(SymbolBook book, Order order) {
            TreeMap<Long, LinkedHashSet<Order>> stopBook = book.stopBook(order.side);
            LinkedHashSet<Order> set = stopBook.get(order.stopPrice);
            if (set != null) {
                set.remove(order);
                if (set.isEmpty()) {
                    stopBook.remove(order.stopPrice);
                }
            }
            book.pendingStopCount--;
        }
    }

    public static void main(String[] args) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8), 65536);
        PrintWriter out = new PrintWriter(new BufferedOutputStream(System.out, 65536), false);
        MatchingEngine engine = new MatchingEngine(out);

        String line;
        while ((line = br.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if ("END".equals(cmd)) {
                break;
            }
            switch (cmd) {
                case "RISK" -> {
                    String account = st.nextToken();
                    long maxNotional = Long.parseLong(st.nextToken());
                    engine.handleRisk(account, maxNotional);
                }
                case "PLACE" -> {
                    long orderId = Long.parseLong(st.nextToken());
                    String account = st.nextToken();
                    String symbol = st.nextToken();
                    Side side = Side.valueOf(st.nextToken());
                    OrderType type = OrderType.valueOf(st.nextToken());
                    long price = Long.parseLong(st.nextToken());
                    long qty = Long.parseLong(st.nextToken());
                    long extra = Long.parseLong(st.nextToken());
                    StpMode stp = StpMode.valueOf(st.nextToken());
                    engine.handlePlace(orderId, account, symbol, side, type, price, qty, extra, stp);
                }
                case "CANCEL" -> {
                    long orderId = Long.parseLong(st.nextToken());
                    engine.handleCancel(orderId);
                }
                case "MODIFY" -> {
                    long orderId = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    engine.handleModify(orderId, newPrice, newQty);
                }
                case "BOOK" -> {
                    String symbol = st.nextToken();
                    long depth = Long.parseLong(st.nextToken());
                    engine.handleBook(symbol, depth);
                }
                case "STATS" -> {
                    String symbol = st.nextToken();
                    engine.handleStats(symbol);
                }
                default -> throw new IllegalArgumentException("Unknown command: " + cmd);
            }
        }
        out.flush();
    }
}
