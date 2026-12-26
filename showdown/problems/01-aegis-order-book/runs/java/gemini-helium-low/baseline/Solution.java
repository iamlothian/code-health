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

    private static final class Order {
        long id;
        String account;
        String symbol;
        boolean isBuy;
        int type;
        long price;
        long visibleQty;
        long hiddenQty;
        long displayQty;
        long stopPrice;
        int stp;
        long prio;
        boolean active;
        boolean isStop;

        Order prev;
        Order next;
        PriceLevel level;
    }

    private static final class PriceLevel {
        final long price;
        long visibleTotal;
        Order head;
        Order tail;

        PriceLevel(long price) {
            this.price = price;
        }

        void append(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
            visibleTotal += o.visibleQty;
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
            visibleTotal -= o.visibleQty;
        }
    }

    private static final class SimSlice {
        final String account;
        final long visibleQty;
        final long hiddenQty;
        final long displayQty;

        SimSlice(String account, long visibleQty, long hiddenQty, long displayQty) {
            this.account = account;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
        }
    }

    private static final class SymbolBook {
        final String symbol;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final List<Order> pendingStops = new ArrayList<>();
        int openCount;
        long tradeCount;
        long totalVol;
        long totalNotional;
        boolean hasLastTrade;
        long lastTradePrice;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }

        TreeMap<Long, PriceLevel> sideMap(boolean isBuy) {
            return isBuy ? bids : asks;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.isBuy);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.append(o);
            o.active = true;
            o.isStop = false;
            openCount++;
        }

        void removeResting(Order o) {
            PriceLevel lvl = o.level;
            lvl.remove(o);
            if (lvl.head == null) {
                sideMap(o.isBuy).remove(lvl.price);
            }
            o.active = false;
            openCount--;
        }
    }

    private static final Map<String, SymbolBook> books = new HashMap<>();
    private static final Map<Long, Order> orders = new HashMap<>();
    private static final Map<String, Long> maxNotionalMap = new HashMap<>();
    private static final Map<String, Long> openNotionalMap = new HashMap<>();
    private static long nextTradeSeq = 1;
    private static long nextPrio = 1;

    private static SymbolBook getBook(String symbol) {
        SymbolBook b = books.get(symbol);
        if (b == null) {
            b = new SymbolBook(symbol);
            books.put(symbol, b);
        }
        return b;
    }

    private static long getOpenNotional(String account) {
        Long v = openNotionalMap.get(account);
        return v == null ? 0L : v;
    }

    private static void addOpenNotional(String account, long delta) {
        long cur = getOpenNotional(account);
        openNotionalMap.put(account, cur + delta);
    }

    private static boolean checkRisk(String account, long delta) {
        Long cap = maxNotionalMap.get(account);
        if (cap == null) {
            return true;
        }
        return getOpenNotional(account) + delta <= cap;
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

    private static boolean canFillFok(SymbolBook book, Order incoming, long totalQty) {
        TreeMap<Long, PriceLevel> opp = book.sideMap(!incoming.isBuy);
        long rem = totalQty;
        for (PriceLevel lvl : opp.values()) {
            if (incoming.isBuy ? lvl.price > incoming.price : lvl.price < incoming.price) {
                break;
            }
            ArrayDeque<SimSlice> replenished = new ArrayDeque<>();
            for (Order resting = lvl.head; resting != null && rem > 0; resting = resting.next) {
                if (incoming.account.equals(resting.account) && incoming.stp != STP_NONE) {
                    if (incoming.stp == STP_CANCEL_NEWEST) {
                        return false;
                    }
                    continue;
                }
                long fill = Math.min(rem, resting.visibleQty);
                rem -= fill;
                if (resting.visibleQty == fill && resting.hiddenQty > 0) {
                    long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                    replenished.addLast(new SimSlice(resting.account, nextVis, resting.hiddenQty - nextVis, resting.displayQty));
                }
            }
            while (!replenished.isEmpty() && rem > 0) {
                SimSlice s = replenished.pollFirst();
                long fill = Math.min(rem, s.visibleQty);
                rem -= fill;
                if (s.visibleQty == fill && s.hiddenQty > 0) {
                    long nextVis = Math.min(s.displayQty, s.hiddenQty);
                    replenished.addLast(new SimSlice(s.account, nextVis, s.hiddenQty - nextVis, s.displayQty));
                }
            }
            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    private static long[] executeMatch(SymbolBook book, Order incoming, long qty, StringBuilder out) {
        TreeMap<Long, PriceLevel> opp = book.sideMap(!incoming.isBuy);
        long rem = qty;
        boolean cancelNewest = false;
        boolean anyTrade = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;

        while (rem > 0) {
            Map.Entry<Long, PriceLevel> entry = opp.firstEntry();
            if (entry == null) {
                break;
            }
            PriceLevel lvl = entry.getValue();
            if (incoming.type != TYPE_MARKET) {
                if (incoming.isBuy ? lvl.price > incoming.price : lvl.price < incoming.price) {
                    break;
                }
            }
            Order resting = lvl.head;
            if (incoming.account.equals(resting.account) && incoming.stp != STP_NONE) {
                if (incoming.stp == STP_CANCEL_NEWEST) {
                    out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                    cancelNewest = true;
                    rem = 0;
                    break;
                } else {
                    long released = (resting.visibleQty + resting.hiddenQty) * resting.price;
                    book.removeResting(resting);
                    orders.remove(resting.id);
                    addOpenNotional(resting.account, -released);
                    out.append("CANCELLED ").append(resting.id).append(" STP\n");
                    continue;
                }
            }

            long fill = Math.min(rem, resting.visibleQty);
            long execPx = resting.price;
            long seq = nextTradeSeq++;
            long buyId = incoming.isBuy ? incoming.id : resting.id;
            long sellId = incoming.isBuy ? resting.id : incoming.id;

            out.append("TRADE ").append(seq)
               .append(' ').append(book.symbol)
               .append(' ').append(buyId)
               .append(' ').append(sellId)
               .append(' ').append(execPx)
               .append(' ').append(fill).append('\n');

            book.tradeCount++;
            book.totalVol += fill;
            book.totalNotional += fill * execPx;
            book.hasLastTrade = true;
            book.lastTradePrice = execPx;

            anyTrade = true;
            if (execPx < minPx) {
                minPx = execPx;
            }
            if (execPx > maxPx) {
                maxPx = execPx;
            }

            rem -= fill;
            resting.visibleQty -= fill;
            lvl.visibleTotal -= fill;
            addOpenNotional(resting.account, -fill * resting.price);

            if (resting.visibleQty == 0) {
                if (resting.hiddenQty > 0) {
                    lvl.remove(resting);
                    long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = nextVis;
                    resting.hiddenQty -= nextVis;
                    resting.prio = nextPrio++;
                    lvl.append(resting);
                } else {
                    book.removeResting(resting);
                    orders.remove(resting.id);
                }
            }
        }

        if (rem > 0 && !cancelNewest) {
            if (incoming.type == TYPE_LIMIT) {
                incoming.visibleQty = rem;
                incoming.hiddenQty = 0;
                book.addResting(incoming);
                orders.put(incoming.id, incoming);
                addOpenNotional(incoming.account, rem * incoming.price);
            } else if (incoming.type == TYPE_ICEBERG) {
                long vis = Math.min(incoming.displayQty, rem);
                incoming.visibleQty = vis;
                incoming.hiddenQty = rem - vis;
                book.addResting(incoming);
                orders.put(incoming.id, incoming);
                addOpenNotional(incoming.account, rem * incoming.price);
            } else if (incoming.type == TYPE_IOC) {
                out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
            } else if (incoming.type == TYPE_MARKET) {
                out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
            }
        }

        return anyTrade ? new long[]{minPx, maxPx} : null;
    }

    private static void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
        if (book.pendingStops.isEmpty()) {
            return;
        }
        List<Order> triggered = new ArrayList<>();
        List<Order> remaining = new ArrayList<>();
        for (Order s : book.pendingStops) {
            boolean fire = s.isBuy ? (s.stopPrice <= maxPx) : (s.stopPrice >= minPx);
            if (fire) {
                triggered.add(s);
            } else {
                remaining.add(s);
            }
        }
        if (triggered.isEmpty()) {
            return;
        }
        book.pendingStops.clear();
        book.pendingStops.addAll(remaining);
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        for (Order s : triggered) {
            s.isStop = false;
            s.active = false;
            orders.remove(s.id);
            queue.addLast(s);
        }
    }

    private static void runStopCascade(SymbolBook book, long minPx, long maxPx, StringBuilder out) {
        ArrayDeque<Order> queue = new ArrayDeque<>();
        collectTriggeredStops(book, minPx, maxPx, queue);
        while (!queue.isEmpty()) {
            Order s = queue.pollFirst();
            out.append("TRIGGERED ").append(s.id).append('\n');
            long qty = s.visibleQty;
            // Remove pending notional before executing as a standard LIMIT order; any resting remainder is re-added.
            addOpenNotional(s.account, -qty * s.price);
            s.type = TYPE_LIMIT;
            s.prio = nextPrio++;
            long[] range = executeMatch(book, s, qty, out);
            if (range != null) {
                collectTriggeredStops(book, range[0], range[1], queue);
            }
        }
    }

    private static void handleBook(String symbol, int depth, StringBuilder out) {
        SymbolBook book = books.get(symbol);
        out.append("BOOK ").append(symbol).append(" BIDS ");
        appendSide(book == null ? null : book.bids, depth, out);
        out.append(" ASKS ");
        appendSide(book == null ? null : book.asks, depth, out);
        out.append('\n');
    }

    private static void appendSide(TreeMap<Long, PriceLevel> side, int depth, StringBuilder out) {
        if (side == null || side.isEmpty() || depth <= 0) {
            out.append("NONE");
            return;
        }
        int count = 0;
        for (PriceLevel lvl : side.values()) {
            if (lvl.visibleTotal <= 0) {
                continue;
            }
            if (count > 0) {
                out.append(',');
            }
            out.append(lvl.price).append(':').append(lvl.visibleTotal);
            count++;
            if (count >= depth) {
                break;
            }
        }
        if (count == 0) {
            out.append("NONE");
        }
    }

    private static void handleStats(String symbol, StringBuilder out) {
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
           .append(" STOPS ").append(book.pendingStops.size())
           .append('\n');
    }

    public static void main(String[] args) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out));
        StringBuilder out = new StringBuilder();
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
                case "RISK" -> {
                    String account = st.nextToken();
                    long maxNotional = Long.parseLong(st.nextToken());
                    maxNotionalMap.put(account, maxNotional);
                }
                case "PLACE" -> {
                    long id = Long.parseLong(st.nextToken());
                    String account = st.nextToken();
                    String symbol = st.nextToken();
                    boolean isBuy = st.nextToken().equals("BUY");
                    int type = parseType(st.nextToken());
                    long price = Long.parseLong(st.nextToken());
                    long qty = Long.parseLong(st.nextToken());
                    long extra = Long.parseLong(st.nextToken());
                    int stp = parseStp(st.nextToken());

                    if (type == TYPE_LIMIT || type == TYPE_ICEBERG || type == TYPE_STOP_LIMIT) {
                        if (!checkRisk(account, qty * price)) {
                            out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
                            break;
                        }
                    }

                    SymbolBook book = getBook(symbol);
                    Order o = new Order();
                    o.id = id;
                    o.account = account;
                    o.symbol = symbol;
                    o.isBuy = isBuy;
                    o.type = type;
                    o.price = price;
                    o.stp = stp;
                    if (type == TYPE_ICEBERG) {
                        o.displayQty = extra;
                    } else if (type == TYPE_STOP_LIMIT) {
                        o.stopPrice = extra;
                    }

                    if (type == TYPE_STOP_LIMIT) {
                        o.prio = nextPrio++;
                        o.visibleQty = qty;
                        o.hiddenQty = 0;
                        o.active = true;
                        o.isStop = true;
                        book.pendingStops.add(o);
                        orders.put(id, o);
                        addOpenNotional(account, qty * price);
                        break;
                    }

                    if (type == TYPE_FOK) {
                        if (!canFillFok(book, o, qty)) {
                            out.append("REJECTED ").append(id).append(" FOK_UNFILLABLE\n");
                            break;
                        }
                    }

                    o.prio = nextPrio++;
                    long[] range = executeMatch(book, o, qty, out);
                    if (range != null) {
                        runStopCascade(book, range[0], range[1], out);
                    }
                }
                case "CANCEL" -> {
                    long id = Long.parseLong(st.nextToken());
                    Order o = orders.remove(id);
                    if (o == null || !o.active) {
                        out.append("ERR ").append(id).append(" NOT_FOUND\n");
                        break;
                    }
                    SymbolBook book = books.get(o.symbol);
                    if (o.isStop) {
                        book.pendingStops.remove(o);
                        o.active = false;
                        addOpenNotional(o.account, -o.visibleQty * o.price);
                    } else {
                        long released = (o.visibleQty + o.hiddenQty) * o.price;
                        book.removeResting(o);
                        addOpenNotional(o.account, -released);
                    }
                    out.append("CANCELLED ").append(id).append(" USER\n");
                }
                case "MODIFY" -> {
                    long id = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    Order o = orders.get(id);
                    if (o == null || !o.active || o.isStop) {
                        out.append("ERR ").append(id).append(" NOT_MODIFIABLE\n");
                        break;
                    }
                    long oldTotal = o.visibleQty + o.hiddenQty;
                    long oldNotional = oldTotal * o.price;
                    long newNotional = newQty * newPrice;
                    if (!checkRisk(o.account, newNotional - oldNotional)) {
                        out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
                        break;
                    }
                    out.append("MODIFIED ").append(id).append('\n');
                    addOpenNotional(o.account, -oldNotional);

                    if (newPrice == o.price && newQty <= oldTotal) {
                        PriceLevel lvl = o.level;
                        if (o.type == TYPE_LIMIT) {
                            lvl.visibleTotal += (newQty - o.visibleQty);
                            o.visibleQty = newQty;
                            o.hiddenQty = 0;
                        } else {
                            long newVis = Math.min(o.visibleQty, newQty);
                            lvl.visibleTotal += (newVis - o.visibleQty);
                            o.visibleQty = newVis;
                            o.hiddenQty = newQty - newVis;
                        }
                        addOpenNotional(o.account, newNotional);
                    } else {
                        SymbolBook book = books.get(o.symbol);
                        book.removeResting(o);
                        orders.remove(o.id);
                        o.price = newPrice;
                        o.visibleQty = 0;
                        o.hiddenQty = 0;
                        o.prio = nextPrio++;
                        long[] range = executeMatch(book, o, newQty, out);
                        if (range != null) {
                            runStopCascade(book, range[0], range[1], out);
                        }
                    }
                }
                case "BOOK" -> {
                    String symbol = st.nextToken();
                    int depth = Integer.parseInt(st.nextToken());
                    handleBook(symbol, depth, out);
                }
                case "STATS" -> {
                    String symbol = st.nextToken();
                    handleStats(symbol, out);
                }
                default -> {
                    // Ignore unknown commands
                }
            }
        }

        bw.write(out.toString());
        bw.flush();
    }
}
