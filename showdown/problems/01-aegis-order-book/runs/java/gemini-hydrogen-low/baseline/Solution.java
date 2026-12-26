import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {

    private static final int TYPE_LIMIT = 0;
    private static final int TYPE_MARKET = 1;
    private static final int TYPE_IOC = 2;
    private static final int TYPE_FOK = 3;
    private static final int TYPE_ICEBERG = 4;
    private static final int TYPE_STOP_LIMIT = 5;

    private static final int STP_NONE = 0;
    private static final int STP_CANCEL_NEWEST = 1;
    private static final int STP_CANCEL_OLDEST = 2;

    static final class Account {
        long openNotional = 0L;
        boolean hasCap = false;
        long maxNotional = 0L;
    }

    static final class Order {
        final long orderId;
        final String account;
        final String symbol;
        final boolean isBuy;
        final int type;
        long price;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final int stp;
        long prio;
        boolean active;
        boolean isPendingStop;

        Order(long orderId, String account, String symbol, boolean isBuy, int type,
              long price, long visibleQty, long hiddenQty, long displayQty,
              long stopPrice, int stp, long prio) {
            this.orderId = orderId;
            this.account = account;
            this.symbol = symbol;
            this.isBuy = isBuy;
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
        final ArrayDeque<Order> queue = new ArrayDeque<>();
        long totalVisibleQty = 0L;
    }

    static final class SymbolBook {
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final Map<Long, Order> pendingStops = new HashMap<>();
        long tradeCount = 0L;
        long totalVol = 0L;
        long totalNotional = 0L;
        long lastTradePrice = -1L;
        int openCount = 0;
    }

    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private final StringBuilder out = new StringBuilder();

    private long tradeSeq = 0L;
    private long prioSeq = 0L;

    private Account getAccount(String name) {
        return accounts.computeIfAbsent(name, k -> new Account());
    }

    private SymbolBook getBook(String symbol) {
        return books.computeIfAbsent(symbol, k -> new SymbolBook());
    }

    private static int parseType(String s) {
        switch (s) {
            case "LIMIT": return TYPE_LIMIT;
            case "MARKET": return TYPE_MARKET;
            case "IOC": return TYPE_IOC;
            case "FOK": return TYPE_FOK;
            case "ICEBERG": return TYPE_ICEBERG;
            case "STOP_LIMIT": return TYPE_STOP_LIMIT;
            default: throw new IllegalArgumentException("Unknown type: " + s);
        }
    }

    private static int parseStp(String s) {
        switch (s) {
            case "NONE": return STP_NONE;
            case "CANCEL_NEWEST": return STP_CANCEL_NEWEST;
            case "CANCEL_OLDEST": return STP_CANCEL_OLDEST;
            default: throw new IllegalArgumentException("Unknown stp: " + s);
        }
    }

    public static void main(String[] args) throws IOException {
        Solution engine = new Solution();
        engine.run();
    }

    private void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out));
        String line;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            StringTokenizer st = new StringTokenizer(line);
            String cmd = st.nextToken();
            if (cmd.equals("END")) {
                break;
            }
            switch (cmd) {
                case "RISK":
                    handleRisk(st.nextToken(), Long.parseLong(st.nextToken()));
                    break;
                case "PLACE":
                    handlePlace(
                            Long.parseLong(st.nextToken()),
                            st.nextToken(),
                            st.nextToken(),
                            st.nextToken().equals("BUY"),
                            parseType(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            parseStp(st.nextToken())
                    );
                    break;
                case "CANCEL":
                    handleCancel(Long.parseLong(st.nextToken()));
                    break;
                case "MODIFY":
                    handleModify(
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken())
                    );
                    break;
                case "BOOK":
                    handleBook(st.nextToken(), Integer.parseInt(st.nextToken()));
                    break;
                case "STATS":
                    handleStats(st.nextToken());
                    break;
                default:
                    throw new IllegalArgumentException("Unknown command: " + cmd);
            }
        }
        bw.write(out.toString());
        bw.flush();
    }

    private void handleRisk(String accountName, long maxNotional) {
        Account acc = getAccount(accountName);
        acc.hasCap = true;
        acc.maxNotional = maxNotional;
    }

    private void handlePlace(long orderId, String accountName, String symbol, boolean isBuy,
                             int type, long price, long qty, long extra, int stp) {
        Account acc = getAccount(accountName);
        if (type == TYPE_LIMIT || type == TYPE_ICEBERG || type == TYPE_STOP_LIMIT) {
            if (acc.hasCap && acc.openNotional + qty * price > acc.maxNotional) {
                out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                return;
            }
        }

        SymbolBook book = getBook(symbol);

        if (type == TYPE_STOP_LIMIT) {
            long prio = ++prioSeq;
            Order stopOrder = new Order(orderId, accountName, symbol, isBuy, TYPE_STOP_LIMIT,
                    price, qty, 0L, 0L, extra, stp, prio);
            stopOrder.isPendingStop = true;
            book.pendingStops.put(orderId, stopOrder);
            ordersById.put(orderId, stopOrder);
            acc.openNotional += qty * price;
            return;
        }

        if (type == TYPE_FOK) {
            if (!canFillFok(book, accountName, isBuy, price, qty, stp)) {
                out.append("REJECTED ").append(orderId).append(" FOK_UNFILLABLE\n");
                return;
            }
        }

        long prio = ++prioSeq;
        long displayQty = (type == TYPE_ICEBERG) ? extra : 0L;
        Order incoming = new Order(orderId, accountName, symbol, isBuy, type,
                price, qty, 0L, displayQty, 0L, stp, prio);

        long[] minMaxPx = matchOrder(book, incoming, false);
        if (minMaxPx != null) {
            triggerStops(book, minMaxPx[0], minMaxPx[1]);
        }
    }

    private boolean canFillFok(SymbolBook book, String accountName, boolean isBuy,
                               long price, long qty, int stp) {
        TreeMap<Long, PriceLevel> oppBook = isBuy ? book.asks : book.bids;
        long rem = qty;
        for (Map.Entry<Long, PriceLevel> entry : oppBook.entrySet()) {
            long levelPrice = entry.getKey();
            if (isBuy ? (levelPrice > price) : (levelPrice < price)) {
                break;
            }
            PriceLevel level = entry.getValue();
            for (Order resting : level.queue) {
                if (!resting.active) {
                    continue;
                }
                if (stp != STP_NONE && resting.account.equals(accountName)) {
                    if (stp == STP_CANCEL_NEWEST) {
                        return false;
                    }
                    // STP_CANCEL_OLDEST: resting order would be cancelled
                    continue;
                }
                long avail = resting.totalQty();
                if (avail >= rem) {
                    return true;
                }
                rem -= avail;
            }
        }
        return rem == 0L;
    }

    private long[] matchOrder(SymbolBook book, Order incoming, boolean alreadyInOpenNotional) {
        TreeMap<Long, PriceLevel> oppBook = incoming.isBuy ? book.asks : book.bids;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;
        boolean traded = false;
        boolean cancelledNewest = false;
        long rem = incoming.visibleQty;

        while (rem > 0L && !oppBook.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppBook.firstEntry();
            long bestPrice = bestEntry.getKey();
            if (incoming.type != TYPE_MARKET) {
                if (incoming.isBuy ? (bestPrice > incoming.price) : (bestPrice < incoming.price)) {
                    break;
                }
            }

            PriceLevel level = bestEntry.getValue();
            Order resting = level.queue.peekFirst();
            while (resting != null && !resting.active) {
                level.queue.pollFirst();
                resting = level.queue.peekFirst();
            }
            if (resting == null) {
                oppBook.remove(bestPrice);
                continue;
            }

            if (incoming.stp != STP_NONE && incoming.account.equals(resting.account)) {
                if (incoming.stp == STP_CANCEL_NEWEST) {
                    out.append("CANCELLED ").append(incoming.orderId).append(" STP\n");
                    if (alreadyInOpenNotional) {
                        getAccount(incoming.account).openNotional -= rem * incoming.price;
                    }
                    rem = 0L;
                    cancelledNewest = true;
                    break;
                } else {
                    // CANCEL_OLDEST
                    level.queue.pollFirst();
                    level.totalVisibleQty -= resting.visibleQty;
                    resting.active = false;
                    book.openCount--;
                    ordersById.remove(resting.orderId);
                    getAccount(resting.account).openNotional -= resting.totalQty() * resting.price;
                    out.append("CANCELLED ").append(resting.orderId).append(" STP\n");
                    if (level.totalVisibleQty == 0L) {
                        oppBook.remove(bestPrice);
                    }
                    continue;
                }
            }

            long fillQty = Math.min(rem, resting.visibleQty);
            long execPrice = resting.price;
            tradeSeq++;
            long buyId = incoming.isBuy ? incoming.orderId : resting.orderId;
            long sellId = incoming.isBuy ? resting.orderId : incoming.orderId;
            out.append("TRADE ").append(tradeSeq).append(' ')
               .append(incoming.symbol).append(' ')
               .append(buyId).append(' ')
               .append(sellId).append(' ')
               .append(execPrice).append(' ')
               .append(fillQty).append('\n');

            book.tradeCount++;
            book.totalVol += fillQty;
            book.totalNotional += fillQty * execPrice;
            book.lastTradePrice = execPrice;

            if (execPrice < minPx) minPx = execPrice;
            if (execPrice > maxPx) maxPx = execPrice;
            traded = true;

            rem -= fillQty;
            resting.visibleQty -= fillQty;
            level.totalVisibleQty -= fillQty;
            getAccount(resting.account).openNotional -= fillQty * resting.price;
            if (alreadyInOpenNotional) {
                getAccount(incoming.account).openNotional -= fillQty * incoming.price;
            }

            if (resting.visibleQty == 0L) {
                level.queue.pollFirst();
                if (resting.hiddenQty > 0L) {
                    long replenish = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = replenish;
                    resting.hiddenQty -= replenish;
                    resting.prio = ++prioSeq;
                    level.totalVisibleQty += replenish;
                    level.queue.addLast(resting);
                } else {
                    resting.active = false;
                    book.openCount--;
                    ordersById.remove(resting.orderId);
                    if (level.totalVisibleQty == 0L) {
                        oppBook.remove(bestPrice);
                    }
                }
            }
        }

        if (rem > 0L && !cancelledNewest) {
            if (incoming.type == TYPE_LIMIT) {
                incoming.visibleQty = rem;
                incoming.hiddenQty = 0L;
                restOrder(book, incoming);
                if (!alreadyInOpenNotional) {
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                }
            } else if (incoming.type == TYPE_ICEBERG) {
                long vis = Math.min(incoming.displayQty, rem);
                incoming.visibleQty = vis;
                incoming.hiddenQty = rem - vis;
                restOrder(book, incoming);
                if (!alreadyInOpenNotional) {
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                }
            } else if (incoming.type == TYPE_IOC) {
                out.append("CANCELLED ").append(incoming.orderId).append(" IOC\n");
            } else if (incoming.type == TYPE_MARKET) {
                out.append("CANCELLED ").append(incoming.orderId).append(" MARKET_UNFILLED\n");
            }
        }

        return traded ? new long[]{minPx, maxPx} : null;
    }

    private void restOrder(SymbolBook book, Order order) {
        TreeMap<Long, PriceLevel> sideBook = order.isBuy ? book.bids : book.asks;
        PriceLevel level = sideBook.computeIfAbsent(order.price, k -> new PriceLevel());
        order.active = true;
        level.queue.addLast(order);
        level.totalVisibleQty += order.visibleQty;
        book.openCount++;
        ordersById.put(order.orderId, order);
    }

    private void triggerStops(SymbolBook book, long initMinPx, long initMaxPx) {
        ArrayDeque<Order> activationQueue = new ArrayDeque<>();
        collectTriggeredStops(book, initMinPx, initMaxPx, activationQueue);

        while (!activationQueue.isEmpty()) {
            Order s = activationQueue.pollFirst();
            out.append("TRIGGERED ").append(s.orderId).append('\n');
            s.prio = ++prioSeq;
            Order limitOrder = new Order(s.orderId, s.account, s.symbol, s.isBuy, TYPE_LIMIT,
                    s.price, s.visibleQty, 0L, 0L, 0L, s.stp, s.prio);
            long[] minMaxPx = matchOrder(book, limitOrder, true);
            if (minMaxPx != null) {
                collectTriggeredStops(book, minMaxPx[0], minMaxPx[1], activationQueue);
            }
        }
    }

    private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx,
                                       ArrayDeque<Order> activationQueue) {
        if (book.pendingStops.isEmpty()) {
            return;
        }
        List<Order> triggered = new ArrayList<>();
        for (Order s : book.pendingStops.values()) {
            if (s.isBuy ? (s.stopPrice <= maxPx) : (s.stopPrice >= minPx)) {
                triggered.add(s);
            }
        }
        if (triggered.isEmpty()) {
            return;
        }
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        for (Order s : triggered) {
            s.isPendingStop = false;
            book.pendingStops.remove(s.orderId);
            ordersById.remove(s.orderId);
            activationQueue.addLast(s);
        }
    }

    private void handleCancel(long orderId) {
        Order order = ordersById.get(orderId);
        if (order == null) {
            out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
            return;
        }
        SymbolBook book = books.get(order.symbol);
        if (order.isPendingStop) {
            order.isPendingStop = false;
            book.pendingStops.remove(orderId);
            ordersById.remove(orderId);
            getAccount(order.account).openNotional -= order.totalQty() * order.price;
            out.append("CANCELLED ").append(orderId).append(" USER\n");
            return;
        }
        if (order.active) {
            removeRestingOrder(book, order);
            getAccount(order.account).openNotional -= order.totalQty() * order.price;
            out.append("CANCELLED ").append(orderId).append(" USER\n");
            return;
        }
        out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
    }

    private void removeRestingOrder(SymbolBook book, Order order) {
        order.active = false;
        book.openCount--;
        ordersById.remove(order.orderId);
        TreeMap<Long, PriceLevel> sideBook = order.isBuy ? book.bids : book.asks;
        PriceLevel level = sideBook.get(order.price);
        if (level != null) {
            level.totalVisibleQty -= order.visibleQty;
            if (level.totalVisibleQty == 0L) {
                sideBook.remove(order.price);
            }
        }
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        Order order = ordersById.get(orderId);
        if (order == null || !order.active || order.isPendingStop) {
            out.append("ERR ").append(orderId).append(" NOT_MODIFIABLE\n");
            return;
        }
        Account acc = getAccount(order.account);
        long oldTotalQty = order.totalQty();
        long oldPrice = order.price;
        if (acc.hasCap && acc.openNotional - oldTotalQty * oldPrice + newQty * newPrice > acc.maxNotional) {
            out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
            return;
        }

        out.append("MODIFIED ").append(orderId).append('\n');
        acc.openNotional -= oldTotalQty * oldPrice;
        SymbolBook book = books.get(order.symbol);

        if (newPrice == oldPrice && newQty <= oldTotalQty) {
            long newVis = (order.type == TYPE_LIMIT) ? newQty : Math.min(order.visibleQty, newQty);
            long newHid = newQty - newVis;
            TreeMap<Long, PriceLevel> sideBook = order.isBuy ? book.bids : book.asks;
            PriceLevel level = sideBook.get(oldPrice);
            level.totalVisibleQty += (newVis - order.visibleQty);
            order.visibleQty = newVis;
            order.hiddenQty = newHid;
            acc.openNotional += newQty * newPrice;
        } else {
            removeRestingOrder(book, order);
            order.price = newPrice;
            order.visibleQty = newQty;
            order.hiddenQty = 0L;
            order.prio = ++prioSeq;
            long[] minMaxPx = matchOrder(book, order, false);
            if (minMaxPx != null) {
                triggerStops(book, minMaxPx[0], minMaxPx[1]);
            }
        }
    }

    private void handleBook(String symbol, int depth) {
        SymbolBook book = books.get(symbol);
        out.append("BOOK ").append(symbol).append(" BIDS ");
        if (book == null || depth == 0 || book.bids.isEmpty()) {
            out.append("NONE");
        } else {
            appendBookSide(book.bids, depth);
        }
        out.append(" ASKS ");
        if (book == null || depth == 0 || book.asks.isEmpty()) {
            out.append("NONE");
        } else {
            appendBookSide(book.asks, depth);
        }
        out.append('\n');
    }

    private void appendBookSide(TreeMap<Long, PriceLevel> sideBook, int depth) {
        int count = 0;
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

    private void handleStats(String symbol) {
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
           .append(" LAST ").append(book.lastTradePrice == -1L ? "NONE" : Long.toString(book.lastTradePrice))
           .append(" OPEN ").append(book.openCount)
           .append(" STOPS ").append(book.pendingStops.size())
           .append('\n');
    }
}
