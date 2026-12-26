import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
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

    static final class Account {
        final String name;
        boolean hasMaxNotional;
        long maxNotional;
        long openNotional;

        Account(String name) {
            this.name = name;
        }
    }

    static final class Order {
        final long id;
        final Account account;
        final SymbolBook symbol;
        final Side side;
        OrderType type;
        long price;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final StpMode stp;
        long prio;

        boolean activeResting;
        boolean pendingStop;
        PriceLevel level;
        Order prev;
        Order next;

        Order(long id, Account account, SymbolBook symbol, Side side, OrderType type,
              long price, long visibleQty, long hiddenQty, long displayQty,
              long stopPrice, StpMode stp, long prio) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
            this.stopPrice = stopPrice;
            this.stp = stp;
            this.prio = prio;
        }

        long totalQty() {
            return visibleQty + hiddenQty;
        }
    }

    static final class PriceLevel {
        final long price;
        long totalVisibleQty;
        Order head;
        Order tail;

        PriceLevel(long price) {
            this.price = price;
        }

        void addLast(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
            totalVisibleQty += o.visibleQty;
        }

        void remove(Order o) {
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            } else {
                tail = o.prev;
            }
            o.prev = null;
            o.next = null;
            o.level = null;
            totalVisibleQty -= o.visibleQty;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class StopBucket {
        Order head;
        Order tail;

        void addLast(Order o) {
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
        }

        void remove(Order o) {
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            } else {
                tail = o.prev;
            }
            o.prev = null;
            o.next = null;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class SymbolBook {
        final String name;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, StopBucket> buyStops = new TreeMap<>();
        final TreeMap<Long, StopBucket> sellStops = new TreeMap<>();

        long tradeCount;
        long totalVol;
        long totalNotional;
        boolean hasLastTrade;
        long lastTradePrice;
        long openRestingCount;
        long pendingStopCount;

        SymbolBook(String name) {
            this.name = name;
        }

        TreeMap<Long, PriceLevel> sideMap(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, PriceLevel> oppositeMap(Side side) {
            return side == Side.BUY ? asks : bids;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.addLast(o);
            o.activeResting = true;
            openRestingCount++;
        }

        void removeResting(Order o) {
            PriceLevel lvl = o.level;
            lvl.remove(o);
            if (lvl.isEmpty()) {
                sideMap(o.side).remove(lvl.price);
            }
            o.activeResting = false;
            openRestingCount--;
        }

        void addPendingStop(Order o) {
            TreeMap<Long, StopBucket> map = (o.side == Side.BUY) ? buyStops : sellStops;
            StopBucket bucket = map.get(o.stopPrice);
            if (bucket == null) {
                bucket = new StopBucket();
                map.put(o.stopPrice, bucket);
            }
            bucket.addLast(o);
            o.pendingStop = true;
            pendingStopCount++;
        }

        void removePendingStop(Order o) {
            TreeMap<Long, StopBucket> map = (o.side == Side.BUY) ? buyStops : sellStops;
            StopBucket bucket = map.get(o.stopPrice);
            bucket.remove(o);
            if (bucket.isEmpty()) {
                map.remove(o.stopPrice);
            }
            o.pendingStop = false;
            pendingStopCount--;
        }
    }

    static final class SimOrder {
        final Account account;
        long visible;
        long hidden;
        final long display;

        SimOrder(Order o) {
            this.account = o.account;
            this.visible = o.visibleQty;
            this.hidden = o.hiddenQty;
            this.display = o.displayQty;
        }
    }

    static final class Engine {
        long tradeSeq = 0;
        long prioSeq = 0;
        final Map<String, Account> accounts = new HashMap<>();
        final Map<String, SymbolBook> symbols = new HashMap<>();
        final Map<Long, Order> orders = new HashMap<>();
        final StringBuilder out = new StringBuilder(1 << 16);

        Account getOrCreateAccount(String name) {
            Account acc = accounts.get(name);
            if (acc == null) {
                acc = new Account(name);
                accounts.put(name, acc);
            }
            return acc;
        }

        SymbolBook getOrCreateSymbol(String name) {
            SymbolBook sym = symbols.get(name);
            if (sym == null) {
                sym = new SymbolBook(name);
                symbols.put(name, sym);
            }
            return sym;
        }

        boolean exceedsRisk(Account acc, long addNotional) {
            return acc.hasMaxNotional && acc.openNotional > acc.maxNotional - addNotional;
        }

        void handleRisk(String accountName, long maxNotional) {
            Account acc = getOrCreateAccount(accountName);
            acc.hasMaxNotional = true;
            acc.maxNotional = maxNotional;
        }

        void handlePlace(long orderId, String accountName, String symbolName, Side side,
                         OrderType type, long price, long qty, long extra, StpMode stp) {
            Account acc = getOrCreateAccount(accountName);
            SymbolBook sym = getOrCreateSymbol(symbolName);

            if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
                long orderNotional = qty * price;
                if (exceedsRisk(acc, orderNotional)) {
                    out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                    return;
                }
            }

            if (type == OrderType.STOP_LIMIT) {
                long prio = ++prioSeq;
                Order order = new Order(orderId, acc, sym, side, OrderType.STOP_LIMIT,
                        price, qty, 0L, 0L, extra, stp, prio);
                acc.openNotional += qty * price;
                sym.addPendingStop(order);
                orders.put(orderId, order);
                return;
            }

            if (type == OrderType.FOK) {
                if (!canFillFok(sym, acc, side, price, qty, stp)) {
                    out.append("REJECTED ").append(orderId).append(" FOK_UNFILLABLE\n");
                    return;
                }
            }

            long prio = ++prioSeq;
            long displayQty = (type == OrderType.ICEBERG) ? extra : 0L;
            Order incoming = new Order(orderId, acc, sym, side, type,
                    price, qty, 0L, displayQty, 0L, stp, prio);

            long[] tradeBounds = matchAndRest(incoming);
            if (tradeBounds != null) {
                runStopCascade(sym, tradeBounds[0], tradeBounds[1]);
            }
        }

        boolean canFillFok(SymbolBook sym, Account acc, Side side, long limitPrice, long qty, StpMode stp) {
            long rem = qty;
            TreeMap<Long, PriceLevel> opp = sym.oppositeMap(side);
            for (Map.Entry<Long, PriceLevel> entry : opp.entrySet()) {
                long levelPrice = entry.getKey();
                if (side == Side.BUY && levelPrice > limitPrice) {
                    break;
                }
                if (side == Side.SELL && levelPrice < limitPrice) {
                    break;
                }
                PriceLevel lvl = entry.getValue();
                if (stp == StpMode.NONE) {
                    for (Order o = lvl.head; o != null; o = o.next) {
                        rem -= o.totalQty();
                        if (rem <= 0) {
                            return true;
                        }
                    }
                } else if (stp == StpMode.CANCEL_OLDEST) {
                    for (Order o = lvl.head; o != null; o = o.next) {
                        if (o.account != acc) {
                            rem -= o.totalQty();
                            if (rem <= 0) {
                                return true;
                            }
                        }
                    }
                } else {
                    // CANCEL_NEWEST: exact FIFO + iceberg replenishment simulation
                    ArrayDeque<SimOrder> q = new ArrayDeque<>();
                    for (Order o = lvl.head; o != null; o = o.next) {
                        q.addLast(new SimOrder(o));
                    }
                    while (rem > 0 && !q.isEmpty()) {
                        SimOrder cur = q.pollFirst();
                        if (cur.account == acc) {
                            return false;
                        }
                        long fill = Math.min(rem, cur.visible);
                        rem -= fill;
                        cur.visible -= fill;
                        if (cur.visible == 0 && cur.hidden > 0) {
                            cur.visible = Math.min(cur.display, cur.hidden);
                            cur.hidden -= cur.visible;
                            q.addLast(cur);
                        }
                    }
                    if (rem <= 0) {
                        return true;
                    }
                }
            }
            return rem <= 0;
        }

        // Returns null if no trades executed; otherwise [minExecPrice, maxExecPrice].
        long[] matchAndRest(Order incoming) {
            SymbolBook sym = incoming.symbol;
            TreeMap<Long, PriceLevel> opp = sym.oppositeMap(incoming.side);

            long rem = incoming.visibleQty;
            boolean cancelledNewest = false;
            boolean anyTrade = false;
            long minPx = Long.MAX_VALUE;
            long maxPx = Long.MIN_VALUE;

            while (rem > 0 && !opp.isEmpty()) {
                Map.Entry<Long, PriceLevel> bestEntry = opp.firstEntry();
                long bestPrice = bestEntry.getKey();

                if (incoming.type != OrderType.MARKET) {
                    if (incoming.side == Side.BUY && bestPrice > incoming.price) {
                        break;
                    }
                    if (incoming.side == Side.SELL && bestPrice < incoming.price) {
                        break;
                    }
                }

                PriceLevel lvl = bestEntry.getValue();
                Order resting = lvl.head;

                if (incoming.account == resting.account && incoming.stp != StpMode.NONE) {
                    if (incoming.stp == StpMode.CANCEL_NEWEST) {
                        out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                        cancelledNewest = true;
                        rem = 0;
                        break;
                    } else {
                        // CANCEL_OLDEST
                        long released = resting.totalQty() * resting.price;
                        resting.account.openNotional -= released;
                        sym.removeResting(resting);
                        orders.remove(resting.id);
                        out.append("CANCELLED ").append(resting.id).append(" STP\n");
                        continue;
                    }
                }

                long fillQty = Math.min(rem, resting.visibleQty);
                long execPrice = resting.price;

                long seq = ++tradeSeq;
                long buyId = (incoming.side == Side.BUY) ? incoming.id : resting.id;
                long sellId = (incoming.side == Side.SELL) ? incoming.id : resting.id;

                out.append("TRADE ").append(seq).append(' ').append(sym.name)
                        .append(' ').append(buyId).append(' ').append(sellId)
                        .append(' ').append(execPrice).append(' ').append(fillQty).append('\n');

                sym.tradeCount++;
                sym.totalVol += fillQty;
                sym.totalNotional += fillQty * execPrice;
                sym.hasLastTrade = true;
                sym.lastTradePrice = execPrice;

                anyTrade = true;
                if (execPrice < minPx) minPx = execPrice;
                if (execPrice > maxPx) maxPx = execPrice;

                rem -= fillQty;
                resting.visibleQty -= fillQty;
                lvl.totalVisibleQty -= fillQty;
                resting.account.openNotional -= fillQty * resting.price;

                if (resting.visibleQty == 0) {
                    if (resting.hiddenQty > 0) {
                        // Replenish iceberg and move to back of FIFO queue at this price level
                        lvl.remove(resting);
                        long rep = Math.min(resting.displayQty, resting.hiddenQty);
                        resting.visibleQty = rep;
                        resting.hiddenQty -= rep;
                        resting.prio = ++prioSeq;
                        lvl.addLast(resting);
                    } else {
                        sym.removeResting(resting);
                        orders.remove(resting.id);
                    }
                }
            }

            if (rem > 0 && !cancelledNewest) {
                if (incoming.type == OrderType.LIMIT) {
                    incoming.visibleQty = rem;
                    incoming.hiddenQty = 0L;
                    incoming.account.openNotional += rem * incoming.price;
                    sym.addResting(incoming);
                    orders.put(incoming.id, incoming);
                } else if (incoming.type == OrderType.ICEBERG) {
                    long vis = Math.min(incoming.displayQty, rem);
                    incoming.visibleQty = vis;
                    incoming.hiddenQty = rem - vis;
                    incoming.account.openNotional += rem * incoming.price;
                    sym.addResting(incoming);
                    orders.put(incoming.id, incoming);
                } else if (incoming.type == OrderType.IOC) {
                    out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
                } else if (incoming.type == OrderType.MARKET) {
                    out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
                }
            }

            return anyTrade ? new long[]{minPx, maxPx} : null;
        }

        void collectTriggeredStops(SymbolBook sym, long minPx, long maxPx, ArrayDeque<Order> queue) {
            List<Order> triggered = new ArrayList<>();

            // BUY stops trigger iff stop_price <= maxPx
            if (!sym.buyStops.isEmpty()) {
                Iterator<Map.Entry<Long, StopBucket>> it = sym.buyStops.headMap(maxPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    StopBucket bucket = it.next().getValue();
                    Order cur = bucket.head;
                    while (cur != null) {
                        Order nxt = cur.next;
                        cur.prev = null;
                        cur.next = null;
                        cur.pendingStop = false;
                        sym.pendingStopCount--;
                        triggered.add(cur);
                        cur = nxt;
                    }
                    it.remove();
                }
            }

            // SELL stops trigger iff stop_price >= minPx
            if (!sym.sellStops.isEmpty()) {
                Iterator<Map.Entry<Long, StopBucket>> it = sym.sellStops.tailMap(minPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    StopBucket bucket = it.next().getValue();
                    Order cur = bucket.head;
                    while (cur != null) {
                        Order nxt = cur.next;
                        cur.prev = null;
                        cur.next = null;
                        cur.pendingStop = false;
                        sym.pendingStopCount--;
                        triggered.add(cur);
                        cur = nxt;
                    }
                    it.remove();
                }
            }

            if (!triggered.isEmpty()) {
                triggered.sort(Comparator.comparingLong(o -> o.prio));
                for (Order s : triggered) {
                    queue.addLast(s);
                }
            }
        }

        void runStopCascade(SymbolBook sym, long initialMinPx, long initialMaxPx) {
            ArrayDeque<Order> queue = new ArrayDeque<>();
            collectTriggeredStops(sym, initialMinPx, initialMaxPx, queue);

            while (!queue.isEmpty()) {
                Order s = queue.pollFirst();
                orders.remove(s.id);
                out.append("TRIGGERED ").append(s.id).append('\n');

                // Release pre-reserved notional and let matchAndRest account for any resting remainder
                s.account.openNotional -= s.visibleQty * s.price;
                s.type = OrderType.LIMIT;
                s.prio = ++prioSeq;

                long[] bounds = matchAndRest(s);
                if (bounds != null) {
                    collectTriggeredStops(sym, bounds[0], bounds[1], queue);
                }
            }
        }

        void handleCancel(long orderId) {
            Order o = orders.get(orderId);
            if (o == null) {
                out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
                return;
            }
            orders.remove(orderId);
            o.account.openNotional -= o.totalQty() * o.price;
            if (o.activeResting) {
                o.symbol.removeResting(o);
            } else if (o.pendingStop) {
                o.symbol.removePendingStop(o);
            }
            out.append("CANCELLED ").append(orderId).append(" USER\n");
        }

        void handleModify(long orderId, long newPrice, long newQty) {
            Order o = orders.get(orderId);
            if (o == null || !o.activeResting) {
                out.append("ERR ").append(orderId).append(" NOT_MODIFIABLE\n");
                return;
            }

            long oldTotalQty = o.totalQty();
            long oldNotional = oldTotalQty * o.price;
            long newNotional = newQty * newPrice;

            if (o.account.hasMaxNotional &&
                    (o.account.openNotional - oldNotional) > (o.account.maxNotional - newNotional)) {
                out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                return;
            }

            out.append("MODIFIED ").append(orderId).append('\n');
            o.account.openNotional -= oldNotional;

            if (newPrice == o.price && newQty <= oldTotalQty) {
                // Case 1: Priority Preserved
                long oldVisible = o.visibleQty;
                if (o.type == OrderType.LIMIT) {
                    o.visibleQty = newQty;
                    o.hiddenQty = 0L;
                } else {
                    long vis = Math.min(oldVisible, newQty);
                    o.visibleQty = vis;
                    o.hiddenQty = newQty - vis;
                }
                o.level.totalVisibleQty += (o.visibleQty - oldVisible);
                o.account.openNotional += newNotional;
            } else {
                // Case 2: Priority Reset & Re-Match
                SymbolBook sym = o.symbol;
                sym.removeResting(o);
                orders.remove(o.id);

                o.price = newPrice;
                o.visibleQty = newQty;
                o.hiddenQty = 0L;
                o.prio = ++prioSeq;

                long[] bounds = matchAndRest(o);
                if (bounds != null) {
                    runStopCascade(sym, bounds[0], bounds[1]);
                }
            }
        }

        void handleBook(String symbolName, long depth) {
            SymbolBook sym = getOrCreateSymbol(symbolName);
            out.append("BOOK ").append(symbolName).append(" BIDS ");
            appendBookSide(sym.bids, depth);
            out.append(" ASKS ");
            appendBookSide(sym.asks, depth);
            out.append('\n');
        }

        void appendBookSide(TreeMap<Long, PriceLevel> sideMap, long depth) {
            if (depth <= 0 || sideMap.isEmpty()) {
                out.append("NONE");
                return;
            }
            long count = 0;
            for (PriceLevel lvl : sideMap.values()) {
                if (count >= depth) {
                    break;
                }
                if (count > 0) {
                    out.append(',');
                }
                out.append(lvl.price).append(':').append(lvl.totalVisibleQty);
                count++;
            }
        }

        void handleStats(String symbolName) {
            SymbolBook sym = getOrCreateSymbol(symbolName);
            out.append("STATS ").append(symbolName)
                    .append(" TRADES ").append(sym.tradeCount)
                    .append(" VOL ").append(sym.totalVol)
                    .append(" NOTIONAL ").append(sym.totalNotional)
                    .append(" LAST ").append(sym.hasLastTrade ? Long.toString(sym.lastTradePrice) : "NONE")
                    .append(" OPEN ").append(sym.openRestingCount)
                    .append(" STOPS ").append(sym.pendingStopCount)
                    .append('\n');
        }
    }

    public static void main(String[] args) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
        Engine engine = new Engine();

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
                case "RISK": {
                    String account = st.nextToken();
                    long maxNotional = Long.parseLong(st.nextToken());
                    engine.handleRisk(account, maxNotional);
                    break;
                }
                case "PLACE": {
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
                    break;
                }
                case "CANCEL": {
                    long orderId = Long.parseLong(st.nextToken());
                    engine.handleCancel(orderId);
                    break;
                }
                case "MODIFY": {
                    long orderId = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    engine.handleModify(orderId, newPrice, newQty);
                    break;
                }
                case "BOOK": {
                    String symbol = st.nextToken();
                    long depth = Long.parseLong(st.nextToken());
                    engine.handleBook(symbol, depth);
                    break;
                }
                case "STATS": {
                    String symbol = st.nextToken();
                    engine.handleStats(symbol);
                    break;
                }
                default:
                    throw new IllegalArgumentException("Unknown command: " + cmd);
            }
        }

        bw.write(engine.out.toString());
        bw.flush();
    }
}
