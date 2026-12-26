import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {
    static final int SIDE_BUY = 0;
    static final int SIDE_SELL = 1;

    static final int TYPE_LIMIT = 0;
    static final int TYPE_MARKET = 1;
    static final int TYPE_IOC = 2;
    static final int TYPE_FOK = 3;
    static final int TYPE_ICEBERG = 4;
    static final int TYPE_STOP_LIMIT = 5;

    static final int STP_NONE = 0;
    static final int STP_CANCEL_NEWEST = 1;
    static final int STP_CANCEL_OLDEST = 2;

    static final class Order {
        final long id;
        final String account;
        final String symbol;
        final int side;
        int type;
        long price;
        long rem;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final int stp;
        long prio;
        boolean isPendingStop;
        Order prev;
        Order next;
        PriceLevel level;

        Order(long id, String account, String symbol, int side, int type,
              long price, long qty, long displayQty, long stopPrice, int stp) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.rem = qty;
            this.displayQty = displayQty;
            this.stopPrice = stopPrice;
            this.stp = stp;
        }
    }

    static final class PriceLevel {
        final long price;
        Order head;
        Order tail;
        long totalVisibleQty;

        PriceLevel(long price) {
            this.price = price;
        }

        void addLast(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail == null) {
                head = o;
            } else {
                tail.next = o;
            }
            tail = o;
            totalVisibleQty += o.visibleQty;
        }

        void remove(Order o) {
            totalVisibleQty -= o.visibleQty;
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
        }

        void moveToTail(Order o) {
            if (o == tail) {
                return;
            }
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            }
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class SymbolBook {
        final String symbol;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> buyStops = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> sellStops = new TreeMap<>();
        long tradeCount;
        long totalVol;
        long totalNotional;
        long lastTradePrice;
        boolean hasLastTrade;
        long openCount;
        long stopCount;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }
    }

    static final class SimOrder {
        final String account;
        long visibleQty;
        long hiddenQty;
        final long displayQty;

        SimOrder(String account, long visibleQty, long hiddenQty, long displayQty) {
            this.account = account;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
        }
    }

    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<String, Long> maxNotional = new HashMap<>();
    private final Map<String, Long> openNotional = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private final StringBuilder out = new StringBuilder(1 << 16);
    private long tradeSeq = 0;
    private long globalPrio = 0;

    private SymbolBook getOrCreateBook(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    private long getOpenNotional(String account) {
        return openNotional.getOrDefault(account, 0L);
    }

    private void addOpenNotional(String account, long delta) {
        if (delta == 0) {
            return;
        }
        openNotional.put(account, getOpenNotional(account) + delta);
    }

    private void addRestingOrder(SymbolBook book, Order o) {
        TreeMap<Long, PriceLevel> sideBook = (o.side == SIDE_BUY) ? book.bids : book.asks;
        PriceLevel level = sideBook.computeIfAbsent(o.price, PriceLevel::new);
        level.addLast(o);
        ordersById.put(o.id, o);
        book.openCount++;
    }

    private void removeRestingOrder(SymbolBook book, Order o) {
        TreeMap<Long, PriceLevel> sideBook = (o.side == SIDE_BUY) ? book.bids : book.asks;
        PriceLevel level = o.level;
        level.remove(o);
        if (level.isEmpty()) {
            sideBook.remove(level.price);
        }
        ordersById.remove(o.id);
        book.openCount--;
    }

    private void addPendingStop(SymbolBook book, Order o) {
        TreeMap<Long, LinkedHashSet<Order>> stopMap = (o.side == SIDE_BUY) ? book.buyStops : book.sellStops;
        stopMap.computeIfAbsent(o.stopPrice, k -> new LinkedHashSet<>()).add(o);
        o.isPendingStop = true;
        ordersById.put(o.id, o);
        book.stopCount++;
    }

    private void removePendingStop(SymbolBook book, Order o) {
        TreeMap<Long, LinkedHashSet<Order>> stopMap = (o.side == SIDE_BUY) ? book.buyStops : book.sellStops;
        LinkedHashSet<Order> set = stopMap.get(o.stopPrice);
        if (set != null) {
            set.remove(o);
            if (set.isEmpty()) {
                stopMap.remove(o.stopPrice);
            }
        }
        o.isPendingStop = false;
        ordersById.remove(o.id);
        book.stopCount--;
    }

    private boolean canFillFok(SymbolBook book, Order incoming) {
        long rem = incoming.rem;
        TreeMap<Long, PriceLevel> oppBook = (incoming.side == SIDE_BUY) ? book.asks : book.bids;
        for (Map.Entry<Long, PriceLevel> entry : oppBook.entrySet()) {
            long bestPx = entry.getKey();
            if (incoming.side == SIDE_BUY && bestPx > incoming.price) {
                break;
            }
            if (incoming.side == SIDE_SELL && bestPx < incoming.price) {
                break;
            }
            PriceLevel level = entry.getValue();
            ArrayDeque<SimOrder> queue = new ArrayDeque<>();
            for (Order curr = level.head; curr != null; curr = curr.next) {
                queue.addLast(new SimOrder(curr.account, curr.visibleQty, curr.hiddenQty, curr.displayQty));
            }
            while (rem > 0 && !queue.isEmpty()) {
                SimOrder r = queue.peekFirst();
                if (incoming.account.equals(r.account) && incoming.stp != STP_NONE) {
                    if (incoming.stp == STP_CANCEL_NEWEST) {
                        return false;
                    } else {
                        queue.pollFirst();
                        continue;
                    }
                }
                long fill = Math.min(rem, r.visibleQty);
                rem -= fill;
                r.visibleQty -= fill;
                if (r.visibleQty == 0) {
                    queue.pollFirst();
                    if (r.hiddenQty > 0) {
                        long repl = Math.min(r.displayQty, r.hiddenQty);
                        r.visibleQty = repl;
                        r.hiddenQty -= repl;
                        queue.addLast(r);
                    }
                }
            }
            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    private long[] matchOrder(SymbolBook book, Order incoming) {
        TreeMap<Long, PriceLevel> oppBook = (incoming.side == SIDE_BUY) ? book.asks : book.bids;
        boolean traded = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;
        boolean cancelledByStp = false;

        while (incoming.rem > 0 && !oppBook.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppBook.firstEntry();
            long bestPx = bestEntry.getKey();
            if (incoming.type != TYPE_MARKET) {
                if (incoming.side == SIDE_BUY && bestPx > incoming.price) {
                    break;
                }
                if (incoming.side == SIDE_SELL && bestPx < incoming.price) {
                    break;
                }
            }
            PriceLevel level = bestEntry.getValue();
            Order resting = level.head;

            if (incoming.account.equals(resting.account) && incoming.stp != STP_NONE) {
                if (incoming.stp == STP_CANCEL_NEWEST) {
                    out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                    incoming.rem = 0;
                    cancelledByStp = true;
                    break;
                } else {
                    long restingTotal = resting.visibleQty + resting.hiddenQty;
                    removeRestingOrder(book, resting);
                    addOpenNotional(resting.account, -(restingTotal * resting.price));
                    out.append("CANCELLED ").append(resting.id).append(" STP\n");
                    continue;
                }
            }

            long fillQty = Math.min(incoming.rem, resting.visibleQty);
            long execPrice = resting.price;
            tradeSeq++;
            long buyId = (incoming.side == SIDE_BUY) ? incoming.id : resting.id;
            long sellId = (incoming.side == SIDE_BUY) ? resting.id : incoming.id;
            out.append("TRADE ").append(tradeSeq)
               .append(' ').append(book.symbol)
               .append(' ').append(buyId)
               .append(' ').append(sellId)
               .append(' ').append(execPrice)
               .append(' ').append(fillQty).append('\n');

            book.tradeCount++;
            book.totalVol += fillQty;
            book.totalNotional += fillQty * execPrice;
            book.lastTradePrice = execPrice;
            book.hasLastTrade = true;

            traded = true;
            if (execPrice < minPx) minPx = execPrice;
            if (execPrice > maxPx) maxPx = execPrice;

            incoming.rem -= fillQty;
            resting.visibleQty -= fillQty;
            level.totalVisibleQty -= fillQty;
            addOpenNotional(resting.account, -(fillQty * resting.price));

            if (resting.visibleQty == 0) {
                if (resting.hiddenQty > 0) {
                    long repl = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = repl;
                    resting.hiddenQty -= repl;
                    level.totalVisibleQty += repl;
                    resting.prio = ++globalPrio;
                    level.moveToTail(resting);
                } else {
                    removeRestingOrder(book, resting);
                }
            }
        }

        if (incoming.rem > 0 && !cancelledByStp) {
            if (incoming.type == TYPE_LIMIT) {
                incoming.visibleQty = incoming.rem;
                incoming.hiddenQty = 0;
                addRestingOrder(book, incoming);
                addOpenNotional(incoming.account, incoming.rem * incoming.price);
            } else if (incoming.type == TYPE_ICEBERG) {
                incoming.visibleQty = Math.min(incoming.displayQty, incoming.rem);
                incoming.hiddenQty = incoming.rem - incoming.visibleQty;
                addRestingOrder(book, incoming);
                addOpenNotional(incoming.account, incoming.rem * incoming.price);
            } else if (incoming.type == TYPE_IOC) {
                out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
            } else if (incoming.type == TYPE_MARKET) {
                out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
            }
        }

        return traded ? new long[]{minPx, maxPx} : null;
    }

    private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
        List<Order> triggered = null;

        NavigableMap<Long, LinkedHashSet<Order>> buySub = book.buyStops.headMap(maxPx, true);
        if (!buySub.isEmpty()) {
            triggered = new ArrayList<>();
            for (LinkedHashSet<Order> set : buySub.values()) {
                for (Order o : set) {
                    o.isPendingStop = false;
                    ordersById.remove(o.id);
                    book.stopCount--;
                    triggered.add(o);
                }
            }
            buySub.clear();
        }

        NavigableMap<Long, LinkedHashSet<Order>> sellSub = book.sellStops.tailMap(minPx, true);
        if (!sellSub.isEmpty()) {
            if (triggered == null) {
                triggered = new ArrayList<>();
            }
            for (LinkedHashSet<Order> set : sellSub.values()) {
                for (Order o : set) {
                    o.isPendingStop = false;
                    ordersById.remove(o.id);
                    book.stopCount--;
                    triggered.add(o);
                }
            }
            sellSub.clear();
        }

        if (triggered != null) {
            triggered.sort(Comparator.comparingLong(o -> o.prio));
            for (Order o : triggered) {
                queue.addLast(o);
            }
        }
    }

    private void runStopCascade(SymbolBook book, long minPx, long maxPx) {
        ArrayDeque<Order> queue = new ArrayDeque<>();
        collectTriggeredStops(book, minPx, maxPx, queue);
        while (!queue.isEmpty()) {
            Order s = queue.pollFirst();
            out.append("TRIGGERED ").append(s.id).append('\n');
            addOpenNotional(s.account, -(s.rem * s.price));
            s.type = TYPE_LIMIT;
            s.prio = ++globalPrio;
            long[] range = matchOrder(book, s);
            if (range != null) {
                collectTriggeredStops(book, range[0], range[1], queue);
            }
        }
    }

    private void handleRisk(StringTokenizer st) {
        String account = st.nextToken();
        long limit = Long.parseLong(st.nextToken());
        maxNotional.put(account, limit);
    }

    private void handlePlace(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        String account = st.nextToken();
        String symbol = st.nextToken();
        int side = st.nextToken().equals("BUY") ? SIDE_BUY : SIDE_SELL;
        int type = parseType(st.nextToken());
        long price = Long.parseLong(st.nextToken());
        long qty = Long.parseLong(st.nextToken());
        long extra = Long.parseLong(st.nextToken());
        int stp = parseStp(st.nextToken());

        if (type == TYPE_LIMIT || type == TYPE_ICEBERG || type == TYPE_STOP_LIMIT) {
            Long cap = maxNotional.get(account);
            if (cap != null && getOpenNotional(account) + qty * price > cap) {
                out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                return;
            }
        }

        SymbolBook book = getOrCreateBook(symbol);
        long displayQty = (type == TYPE_ICEBERG) ? extra : 0;
        long stopPrice = (type == TYPE_STOP_LIMIT) ? extra : 0;
        Order order = new Order(orderId, account, symbol, side, type, price, qty, displayQty, stopPrice, stp);

        if (type == TYPE_STOP_LIMIT) {
            order.prio = ++globalPrio;
            addPendingStop(book, order);
            addOpenNotional(account, qty * price);
            return;
        }

        if (type == TYPE_FOK) {
            if (!canFillFok(book, order)) {
                out.append("REJECTED ").append(orderId).append(" FOK_UNFILLABLE\n");
                return;
            }
        }

        order.prio = ++globalPrio;
        long[] range = matchOrder(book, order);
        if (range != null) {
            runStopCascade(book, range[0], range[1]);
        }
    }

    private void handleCancel(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        Order order = ordersById.get(orderId);
        if (order == null) {
            out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
            return;
        }
        SymbolBook book = books.get(order.symbol);
        if (order.isPendingStop) {
            removePendingStop(book, order);
            addOpenNotional(order.account, -(order.rem * order.price));
        } else {
            long totalQty = order.visibleQty + order.hiddenQty;
            removeRestingOrder(book, order);
            addOpenNotional(order.account, -(totalQty * order.price));
        }
        out.append("CANCELLED ").append(orderId).append(" USER\n");
    }

    private void handleModify(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        long newPrice = Long.parseLong(st.nextToken());
        long newQty = Long.parseLong(st.nextToken());

        Order order = ordersById.get(orderId);
        if (order == null || order.isPendingStop || (order.type != TYPE_LIMIT && order.type != TYPE_ICEBERG)) {
            out.append("ERR ").append(orderId).append(" NOT_MODIFIABLE\n");
            return;
        }

        long oldTotalQty = order.visibleQty + order.hiddenQty;
        long oldPrice = order.price;
        Long cap = maxNotional.get(order.account);
        if (cap != null && getOpenNotional(order.account) - oldTotalQty * oldPrice + newQty * newPrice > cap) {
            out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
            return;
        }

        out.append("MODIFIED ").append(orderId).append('\n');
        addOpenNotional(order.account, -(oldTotalQty * oldPrice));
        SymbolBook book = books.get(order.symbol);

        if (newPrice == oldPrice && newQty <= oldTotalQty) {
            long oldVis = order.visibleQty;
            if (order.type == TYPE_LIMIT) {
                order.visibleQty = newQty;
            } else {
                order.visibleQty = Math.min(oldVis, newQty);
                order.hiddenQty = newQty - order.visibleQty;
            }
            order.level.totalVisibleQty += (order.visibleQty - oldVis);
            addOpenNotional(order.account, newQty * newPrice);
        } else {
            removeRestingOrder(book, order);
            order.price = newPrice;
            order.rem = newQty;
            order.visibleQty = 0;
            order.hiddenQty = 0;
            order.prio = ++globalPrio;
            long[] range = matchOrder(book, order);
            if (range != null) {
                runStopCascade(book, range[0], range[1]);
            }
        }
    }

    private void handleBook(StringTokenizer st) {
        String symbol = st.nextToken();
        long depth = Long.parseLong(st.nextToken());
        SymbolBook book = books.get(symbol);

        out.append("BOOK ").append(symbol).append(" BIDS ");
        appendSideBook(book == null ? null : book.bids, depth);
        out.append(" ASKS ");
        appendSideBook(book == null ? null : book.asks, depth);
        out.append('\n');
    }

    private void appendSideBook(TreeMap<Long, PriceLevel> sideBook, long depth) {
        if (sideBook == null || sideBook.isEmpty() || depth == 0) {
            out.append("NONE");
            return;
        }
        long count = 0;
        for (Map.Entry<Long, PriceLevel> entry : sideBook.entrySet()) {
            if (count > 0) {
                out.append(',');
            }
            out.append(entry.getKey()).append(':').append(entry.getValue().totalVisibleQty);
            count++;
            if (count >= depth) {
                break;
            }
        }
    }

    private void handleStats(StringTokenizer st) {
        String symbol = st.nextToken();
        SymbolBook book = books.get(symbol);
        if (book == null) {
            out.append("STATS ").append(symbol)
               .append(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0\n");
            return;
        }
        out.append("STATS ").append(symbol)
           .append(" TRADES ").append(book.tradeCount)
           .append(" VOL ").append(book.totalVol)
           .append(" NOTIONAL ").append(book.totalNotional)
           .append(" LAST ").append(book.hasLastTrade ? Long.toString(book.lastTradePrice) : "NONE")
           .append(" OPEN ").append(book.openCount)
           .append(" STOPS ").append(book.stopCount).append('\n');
    }

    private static int parseType(String s) {
        return switch (s) {
            case "LIMIT" -> TYPE_LIMIT;
            case "MARKET" -> TYPE_MARKET;
            case "IOC" -> TYPE_IOC;
            case "FOK" -> TYPE_FOK;
            case "ICEBERG" -> TYPE_ICEBERG;
            case "STOP_LIMIT" -> TYPE_STOP_LIMIT;
            default -> throw new IllegalArgumentException("Unknown type: " + s);
        };
    }

    private static int parseStp(String s) {
        return switch (s) {
            case "NONE" -> STP_NONE;
            case "CANCEL_NEWEST" -> STP_CANCEL_NEWEST;
            case "CANCEL_OLDEST" -> STP_CANCEL_OLDEST;
            default -> throw new IllegalArgumentException("Unknown stp: " + s);
        };
    }

    public void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in), 1 << 16);
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out), 1 << 16);
        String line;
        while ((line = br.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if (cmd.equals("END")) {
                break;
            }
            switch (cmd) {
                case "RISK" -> handleRisk(st);
                case "PLACE" -> handlePlace(st);
                case "CANCEL" -> handleCancel(st);
                case "MODIFY" -> handleModify(st);
                case "BOOK" -> handleBook(st);
                case "STATS" -> handleStats(st);
                default -> {
                }
            }
            if (out.length() >= (1 << 15)) {
                bw.write(out.toString());
                out.setLength(0);
            }
        }
        if (out.length() > 0) {
            bw.write(out.toString());
            out.setLength(0);
        }
        bw.flush();
    }

    public static void main(String[] args) throws IOException {
        new Solution().run();
    }
}
