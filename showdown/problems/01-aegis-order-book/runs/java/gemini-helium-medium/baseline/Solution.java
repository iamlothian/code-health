import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public class Solution {
    private enum Side { BUY, SELL }
    private enum OrderType { LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT }
    private enum Stp { NONE, CANCEL_NEWEST, CANCEL_OLDEST }

    private static final class Account {
        final String name;
        boolean hasRiskLimit;
        long maxNotional;
        long openNotional;

        Account(String name) {
            this.name = name;
        }

        boolean wouldExceedRisk(long addNotional) {
            if (!hasRiskLimit) return false;
            return openNotional > maxNotional || addNotional > maxNotional - openNotional;
        }

        boolean wouldExceedModifyRisk(long oldNotional, long newNotional) {
            if (!hasRiskLimit) return false;
            long base = openNotional - oldNotional;
            return base > maxNotional || newNotional > maxNotional - base;
        }
    }

    private static final class Order {
        final long id;
        final Account account;
        final SymbolBook symbol;
        final Side side;
        OrderType type;
        final Stp stp;
        final long displayQty;
        final long stopPrice;

        long price;
        long visibleQty;
        long hiddenQty;
        long prio;
        long origPrio;
        boolean pendingStop;
        boolean active;

        Order(long id, Account account, SymbolBook symbol, Side side, OrderType type,
              long price, long qty, long extra, Stp stp) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.stp = stp;
            if (type == OrderType.ICEBERG) {
                this.displayQty = extra;
                this.stopPrice = 0;
            } else if (type == OrderType.STOP_LIMIT) {
                this.displayQty = 0;
                this.stopPrice = extra;
            } else {
                this.displayQty = 0;
                this.stopPrice = 0;
            }
            this.visibleQty = qty;
            this.hiddenQty = 0;
        }

        long totalQty() {
            return visibleQty + hiddenQty;
        }
    }

    private static final class PriceLevel {
        final long price;
        long totalVisibleQty;
        final TreeMap<Long, Order> orders = new TreeMap<>();

        PriceLevel(long price) {
            this.price = price;
        }

        void add(Order o) {
            orders.put(o.prio, o);
            totalVisibleQty += o.visibleQty;
        }

        void remove(Order o) {
            orders.remove(o.prio);
            totalVisibleQty -= o.visibleQty;
        }

        boolean isEmpty() {
            return orders.isEmpty();
        }
    }

    private static final class SimEntry {
        final Account account;
        final long displayQty;
        long visible;
        long hidden;

        SimEntry(Order o) {
            this.account = o.account;
            this.displayQty = o.displayQty;
            this.visible = o.visibleQty;
            this.hidden = o.hiddenQty;
        }
    }

    private static final class SymbolBook {
        final String name;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, LinkedHashMap<Long, Order>> buyStops = new TreeMap<>();
        final TreeMap<Long, LinkedHashMap<Long, Order>> sellStops = new TreeMap<>();

        long tradeCount;
        long totalVol;
        long totalNotional;
        boolean hasLastTrade;
        long lastTradePrice;
        int openCount;
        int stopCount;

        SymbolBook(String name) {
            this.name = name;
        }

        TreeMap<Long, PriceLevel> sideMap(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, LinkedHashMap<Long, Order>> stopMap(Side side) {
            return side == Side.BUY ? buyStops : sellStops;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.add(o);
            o.active = true;
            o.pendingStop = false;
            openCount++;
        }

        void removeResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            lvl.remove(o);
            if (lvl.isEmpty()) {
                map.remove(o.price);
            }
            o.active = false;
            openCount--;
        }

        void addStop(Order o) {
            TreeMap<Long, LinkedHashMap<Long, Order>> map = stopMap(o.side);
            LinkedHashMap<Long, Order> bucket = map.get(o.stopPrice);
            if (bucket == null) {
                bucket = new LinkedHashMap<>();
                map.put(o.stopPrice, bucket);
            }
            bucket.put(o.id, o);
            o.pendingStop = true;
            o.active = false;
            stopCount++;
        }

        void removeStop(Order o) {
            TreeMap<Long, LinkedHashMap<Long, Order>> map = stopMap(o.side);
            LinkedHashMap<Long, Order> bucket = map.get(o.stopPrice);
            bucket.remove(o.id);
            if (bucket.isEmpty()) {
                map.remove(o.stopPrice);
            }
            o.pendingStop = false;
            stopCount--;
        }
    }

    private long tradeSeq = 0;
    private long prioSeq = 0;
    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, SymbolBook> symbols = new HashMap<>();
    private final Map<Long, Order> allOrders = new HashMap<>();
    private final StringBuilder out = new StringBuilder();

    private Account getAccount(String name) {
        Account acc = accounts.get(name);
        if (acc == null) {
            acc = new Account(name);
            accounts.put(name, acc);
        }
        return acc;
    }

    private SymbolBook getSymbol(String name) {
        SymbolBook sym = symbols.get(name);
        if (sym == null) {
            sym = new SymbolBook(name);
            symbols.put(name, sym);
        }
        return sym;
    }

    private void emitLine(String s) {
        out.append(s).append('\n');
    }

    private void handleRisk(String[] tok) {
        Account acc = getAccount(tok[1]);
        acc.hasRiskLimit = true;
        acc.maxNotional = Long.parseLong(tok[2]);
    }

    private void handlePlace(String[] tok) {
        long id = Long.parseLong(tok[1]);
        Account acc = getAccount(tok[2]);
        SymbolBook sym = getSymbol(tok[3]);
        Side side = Side.valueOf(tok[4]);
        OrderType type = OrderType.valueOf(tok[5]);
        long price = Long.parseLong(tok[6]);
        long qty = Long.parseLong(tok[7]);
        long extra = Long.parseLong(tok[8]);
        Stp stp = Stp.valueOf(tok[9]);

        // Step A: Pre-trade risk check
        if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
            long orderNotional = qty * price;
            if (acc.wouldExceedRisk(orderNotional)) {
                out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
                return;
            }
        }

        // Step B: STOP_LIMIT submission
        if (type == OrderType.STOP_LIMIT) {
            Order o = new Order(id, acc, sym, side, type, price, qty, extra, stp);
            o.prio = ++prioSeq;
            o.origPrio = o.prio;
            acc.openNotional += qty * price;
            sym.addStop(o);
            allOrders.put(id, o);
            return;
        }

        // Step C: FOK atomicity check
        if (type == OrderType.FOK) {
            if (!canFillFok(sym, acc, side, price, qty, stp)) {
                out.append("REJECTED ").append(id).append(" FOK_UNFILLABLE\n");
                return;
            }
        }

        Order incoming = new Order(id, acc, sym, side, type, price, qty, extra, stp);
        incoming.prio = ++prioSeq;
        incoming.origPrio = incoming.prio;
        long[] matchRange = matchAndRest(incoming, qty, false);
        if (matchRange != null) {
            triggerCascade(sym, matchRange[0], matchRange[1]);
        }
    }

    private boolean canFillFok(SymbolBook sym, Account acc, Side side, long price, long qty, Stp stp) {
        TreeMap<Long, PriceLevel> opp = sym.sideMap(side == Side.BUY ? Side.SELL : Side.BUY);
        long rem = qty;

        for (Map.Entry<Long, PriceLevel> entry : opp.entrySet()) {
            long lvlPrice = entry.getKey();
            if (side == Side.BUY ? lvlPrice > price : lvlPrice < price) {
                break;
            }
            PriceLevel lvl = entry.getValue();
            ArrayDeque<SimEntry> q = new ArrayDeque<>(lvl.orders.size());
            for (Order o : lvl.orders.values()) {
                q.addLast(new SimEntry(o));
            }
            while (rem > 0 && !q.isEmpty()) {
                SimEntry se = q.pollFirst();
                if (se.account == acc && stp != Stp.NONE) {
                    if (stp == Stp.CANCEL_NEWEST) {
                        return false;
                    }
                    // CANCEL_OLDEST: skip resting order entirely
                    continue;
                }
                long fill = Math.min(rem, se.visible);
                rem -= fill;
                se.visible -= fill;
                if (rem == 0) {
                    return true;
                }
                if (se.visible == 0 && se.hidden > 0) {
                    long repl = Math.min(se.displayQty, se.hidden);
                    se.visible = repl;
                    se.hidden -= repl;
                    q.addLast(se);
                }
            }
        }
        return rem == 0;
    }

    /**
     * Runs Step D (matching) and Step E (post-match remainder handling).
     * Returns [minTradePrice, maxTradePrice] if at least one trade executed, or null otherwise.
     */
    private long[] matchAndRest(Order incoming, long startQty, boolean alreadyInOpenNotional) {
        SymbolBook sym = incoming.symbol;
        TreeMap<Long, PriceLevel> opp = sym.sideMap(incoming.side == Side.BUY ? Side.SELL : Side.BUY);

        long rem = startQty;
        boolean cancelledNewest = false;
        boolean anyTrade = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;

        while (rem > 0 && !opp.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestLvlEntry = opp.firstEntry();
            long bestPx = bestLvlEntry.getKey();
            if (incoming.type != OrderType.MARKET) {
                if (incoming.side == Side.BUY ? bestPx > incoming.price : bestPx < incoming.price) {
                    break;
                }
            }
            PriceLevel lvl = bestLvlEntry.getValue();
            Order resting = lvl.orders.firstEntry().getValue();

            // STP check
            if (incoming.account == resting.account && incoming.stp != Stp.NONE) {
                if (incoming.stp == Stp.CANCEL_NEWEST) {
                    if (alreadyInOpenNotional) {
                        incoming.account.openNotional -= rem * incoming.price;
                    }
                    out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                    rem = 0;
                    cancelledNewest = true;
                    break;
                } else {
                    // CANCEL_OLDEST
                    resting.account.openNotional -= resting.totalQty() * resting.price;
                    sym.removeResting(resting);
                    allOrders.remove(resting.id);
                    out.append("CANCELLED ").append(resting.id).append(" STP\n");
                    continue;
                }
            }

            // Fill execution
            long fillQty = Math.min(rem, resting.visibleQty);
            long execPrice = resting.price;
            tradeSeq++;

            long buyId = incoming.side == Side.BUY ? incoming.id : resting.id;
            long sellId = incoming.side == Side.SELL ? incoming.id : resting.id;
            out.append("TRADE ").append(tradeSeq).append(' ')
               .append(sym.name).append(' ')
               .append(buyId).append(' ')
               .append(sellId).append(' ')
               .append(execPrice).append(' ')
               .append(fillQty).append('\n');

            sym.tradeCount++;
            sym.totalVol += fillQty;
            sym.totalNotional += fillQty * execPrice;
            sym.hasLastTrade = true;
            sym.lastTradePrice = execPrice;

            anyTrade = true;
            if (execPrice < minPx) minPx = execPrice;
            if (execPrice > maxPx) maxPx = execPrice;

            rem -= fillQty;
            if (alreadyInOpenNotional) {
                incoming.account.openNotional -= fillQty * incoming.price;
            }

            resting.visibleQty -= fillQty;
            lvl.totalVisibleQty -= fillQty;
            resting.account.openNotional -= fillQty * resting.price;

            if (resting.visibleQty == 0) {
                lvl.orders.remove(resting.prio);
                if (resting.hiddenQty > 0) {
                    long repl = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = repl;
                    resting.hiddenQty -= repl;
                    resting.prio = ++prioSeq;
                    lvl.orders.put(resting.prio, resting);
                    lvl.totalVisibleQty += repl;
                } else {
                    if (lvl.isEmpty()) {
                        opp.remove(bestPx);
                    }
                    resting.active = false;
                    allOrders.remove(resting.id);
                    sym.openCount--;
                }
            }
        }

        // Step E: Post-match remainder handling
        if (rem > 0 && !cancelledNewest) {
            if (incoming.type == OrderType.LIMIT || incoming.type == OrderType.STOP_LIMIT) {
                incoming.visibleQty = rem;
                incoming.hiddenQty = 0;
                if (!alreadyInOpenNotional) {
                    incoming.account.openNotional += rem * incoming.price;
                }
                sym.addResting(incoming);
                allOrders.put(incoming.id, incoming);
            } else if (incoming.type == OrderType.ICEBERG) {
                long vis = Math.min(incoming.displayQty, rem);
                incoming.visibleQty = vis;
                incoming.hiddenQty = rem - vis;
                if (!alreadyInOpenNotional) {
                    incoming.account.openNotional += rem * incoming.price;
                }
                sym.addResting(incoming);
                allOrders.put(incoming.id, incoming);
            } else if (incoming.type == OrderType.IOC) {
                out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
            } else if (incoming.type == OrderType.MARKET) {
                out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
            }
        }

        return anyTrade ? new long[]{minPx, maxPx} : null;
    }

    private void enqueueTriggeredStops(SymbolBook sym, long minPx, long maxPx, ArrayDeque<Order> queue) {
        List<Order> triggered = new ArrayList<>();

        // BUY stop triggers iff stop_price <= maxPx
        List<Long> buyKeys = new ArrayList<>(sym.buyStops.headMap(maxPx, true).keySet());
        for (Long k : buyKeys) {
            LinkedHashMap<Long, Order> bucket = sym.buyStops.remove(k);
            for (Order s : bucket.values()) {
                s.pendingStop = false;
                sym.stopCount--;
                allOrders.remove(s.id);
                triggered.add(s);
            }
        }

        // SELL stop triggers iff stop_price >= minPx
        List<Long> sellKeys = new ArrayList<>(sym.sellStops.tailMap(minPx, true).keySet());
        for (Long k : sellKeys) {
            LinkedHashMap<Long, Order> bucket = sym.sellStops.remove(k);
            for (Order s : bucket.values()) {
                s.pendingStop = false;
                sym.stopCount--;
                allOrders.remove(s.id);
                triggered.add(s);
            }
        }

        if (!triggered.isEmpty()) {
            triggered.sort(Comparator.comparingLong(o -> o.origPrio));
            for (Order s : triggered) {
                queue.addLast(s);
            }
        }
    }

    private void triggerCascade(SymbolBook sym, long minPx, long maxPx) {
        ArrayDeque<Order> queue = new ArrayDeque<>();
        enqueueTriggeredStops(sym, minPx, maxPx, queue);

        while (!queue.isEmpty()) {
            Order s = queue.pollFirst();
            out.append("TRIGGERED ").append(s.id).append('\n');
            s.type = OrderType.LIMIT;
            s.prio = ++prioSeq;
            long[] range = matchAndRest(s, s.totalQty(), true);
            if (range != null) {
                enqueueTriggeredStops(sym, range[0], range[1], queue);
            }
        }
    }

    private void handleCancel(String[] tok) {
        long id = Long.parseLong(tok[1]);
        Order o = allOrders.remove(id);
        if (o == null) {
            out.append("ERR ").append(id).append(" NOT_FOUND\n");
            return;
        }
        o.account.openNotional -= o.totalQty() * o.price;
        if (o.pendingStop) {
            o.symbol.removeStop(o);
        } else {
            o.symbol.removeResting(o);
        }
        out.append("CANCELLED ").append(id).append(" USER\n");
    }

    private void handleModify(String[] tok) {
        long id = Long.parseLong(tok[1]);
        long newPrice = Long.parseLong(tok[2]);
        long newQty = Long.parseLong(tok[3]);

        Order o = allOrders.get(id);
        if (o == null || !o.active || (o.type != OrderType.LIMIT && o.type != OrderType.ICEBERG)) {
            out.append("ERR ").append(id).append(" NOT_MODIFIABLE\n");
            return;
        }

        long oldTotalQty = o.totalQty();
        long oldNotional = oldTotalQty * o.price;
        long newNotional = newQty * newPrice;

        if (o.account.wouldExceedModifyRisk(oldNotional, newNotional)) {
            out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
            return;
        }

        out.append("MODIFIED ").append(id).append('\n');
        o.account.openNotional -= oldNotional;

        if (newPrice == o.price && newQty <= oldTotalQty) {
            // Case 1: Priority preserved
            PriceLevel lvl = o.symbol.sideMap(o.side).get(o.price);
            lvl.totalVisibleQty -= o.visibleQty;
            if (o.type == OrderType.LIMIT) {
                o.visibleQty = newQty;
                o.hiddenQty = 0;
            } else {
                o.visibleQty = Math.min(o.visibleQty, newQty);
                o.hiddenQty = newQty - o.visibleQty;
            }
            lvl.totalVisibleQty += o.visibleQty;
            o.account.openNotional += newNotional;
        } else {
            // Case 2: Priority reset & re-match
            o.symbol.removeResting(o);
            allOrders.remove(id);
            o.price = newPrice;
            o.prio = ++prioSeq;
            o.origPrio = o.prio;
            long[] range = matchAndRest(o, newQty, false);
            if (range != null) {
                triggerCascade(o.symbol, range[0], range[1]);
            }
        }
    }

    private void handleBook(String[] tok) {
        SymbolBook sym = symbols.get(tok[1]);
        long depth = Long.parseLong(tok[2]);

        out.append("BOOK ").append(tok[1]).append(" BIDS ");
        appendBookSide(sym == null ? null : sym.bids, depth);
        out.append(" ASKS ");
        appendBookSide(sym == null ? null : sym.asks, depth);
        out.append('\n');
    }

    private void appendBookSide(TreeMap<Long, PriceLevel> side, long depth) {
        if (side == null || side.isEmpty() || depth <= 0) {
            out.append("NONE");
            return;
        }
        long count = 0;
        for (Map.Entry<Long, PriceLevel> e : side.entrySet()) {
            if (count > 0) out.append(',');
            out.append(e.getKey()).append(':').append(e.getValue().totalVisibleQty);
            count++;
            if (count == depth) break;
        }
    }

    private void handleStats(String[] tok) {
        SymbolBook sym = symbols.get(tok[1]);
        out.append("STATS ").append(tok[1]);
        if (sym == null) {
            out.append(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0\n");
            return;
        }
        out.append(" TRADES ").append(sym.tradeCount)
           .append(" VOL ").append(sym.totalVol)
           .append(" NOTIONAL ").append(sym.totalNotional)
           .append(" LAST ").append(sym.hasLastTrade ? Long.toString(sym.lastTradePrice) : "NONE")
           .append(" OPEN ").append(sym.openCount)
           .append(" STOPS ").append(sym.stopCount)
           .append('\n');
    }

    private void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equals("END")) break;
            String[] tok = line.split("\\s+");
            switch (tok[0]) {
                case "RISK":
                    handleRisk(tok);
                    break;
                case "PLACE":
                    handlePlace(tok);
                    break;
                case "CANCEL":
                    handleCancel(tok);
                    break;
                case "MODIFY":
                    handleModify(tok);
                    break;
                case "BOOK":
                    handleBook(tok);
                    break;
                case "STATS":
                    handleStats(tok);
                    break;
                case "END":
                    return;
                default:
                    throw new IllegalArgumentException("Unknown command: " + tok[0]);
            }
        }
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out));
        bw.write(out.toString());
        bw.flush();
    }

    public static void main(String[] args) throws IOException {
        new Solution().run();
    }
}
