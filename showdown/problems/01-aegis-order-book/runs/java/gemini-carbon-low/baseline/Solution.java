import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;
import java.util.TreeSet;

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

    enum OrderStatus {
        RESTING, PENDING_STOP, INACTIVE
    }

    static class Account {
        final String id;
        boolean hasMaxNotional = false;
        long maxNotional = 0;
        long openNotional = 0;

        Account(String id) {
            this.id = id;
        }
    }

    static class Order {
        final long orderId;
        final Account account;
        final SymbolBook symbolBook;
        final Side side;
        OrderType type;
        long price;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final StpMode stp;
        long prio;
        OrderStatus status = OrderStatus.INACTIVE;

        // Linked list pointers within PriceLevel
        Order prev;
        Order next;
        PriceLevel level;

        Order(long orderId, Account account, SymbolBook symbolBook, Side side, OrderType type,
              long price, long qty, long extra, StpMode stp, long prio) {
            this.orderId = orderId;
            this.account = account;
            this.symbolBook = symbolBook;
            this.side = side;
            this.type = type;
            this.price = price;
            this.stp = stp;
            this.prio = prio;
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

    static class PriceLevel {
        final long price;
        long totalVisibleQty = 0;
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
            totalVisibleQty -= o.visibleQty;
            o.prev = null;
            o.next = null;
            o.level = null;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static class SymbolBook {
        final String symbol;
        // BIDS: descending price
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        // ASKS: ascending price
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();

        // Pending STOP_LIMIT orders
        // BUY stops trigger when stop_price <= max_px -> keep sorted by stopPrice ASC, then prio ASC
        final TreeSet<Order> pendingBuyStops = new TreeSet<>((a, b) -> {
            int cmp = Long.compare(a.stopPrice, b.stopPrice);
            return cmp != 0 ? cmp : Long.compare(a.prio, b.prio);
        });
        // SELL stops trigger when stop_price >= min_px -> keep sorted by stopPrice DESC, then prio ASC
        final TreeSet<Order> pendingSellStops = new TreeSet<>((a, b) -> {
            int cmp = Long.compare(b.stopPrice, a.stopPrice);
            return cmp != 0 ? cmp : Long.compare(a.prio, b.prio);
        });

        long tradeCount = 0;
        long totalVol = 0;
        long totalNotional = 0;
        boolean hasLastTrade = false;
        long lastTradePrice = 0;
        int restingOrderCount = 0;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }

        TreeMap<Long, PriceLevel> getSideMap(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, PriceLevel> getOppositeSideMap(Side side) {
            return side == Side.BUY ? asks : bids;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = getSideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.addLast(o);
            o.status = OrderStatus.RESTING;
            restingOrderCount++;
        }

        void removeResting(Order o) {
            PriceLevel lvl = o.level;
            lvl.remove(o);
            if (lvl.isEmpty()) {
                getSideMap(o.side).remove(lvl.price);
            }
            o.status = OrderStatus.INACTIVE;
            restingOrderCount--;
        }

        void addPendingStop(Order o) {
            o.status = OrderStatus.PENDING_STOP;
            if (o.side == Side.BUY) {
                pendingBuyStops.add(o);
            } else {
                pendingSellStops.add(o);
            }
        }

        void removePendingStop(Order o) {
            if (o.side == Side.BUY) {
                pendingBuyStops.remove(o);
            } else {
                pendingSellStops.remove(o);
            }
            o.status = OrderStatus.INACTIVE;
        }

        int pendingStopCount() {
            return pendingBuyStops.size() + pendingSellStops.size();
        }
    }

    static class MatchOutcome {
        boolean traded = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;
        boolean cancelledNewest = false;
        long remainingQty = 0;
    }

    private long globalTradeSeq = 0;
    private long globalPrio = 0;
    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, SymbolBook> symbols = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private PrintWriter out;

    private Account getAccount(String id) {
        Account acc = accounts.get(id);
        if (acc == null) {
            acc = new Account(id);
            accounts.put(id, acc);
        }
        return acc;
    }

    private SymbolBook getSymbolBook(String sym) {
        SymbolBook sb = symbols.get(sym);
        if (sb == null) {
            sb = new SymbolBook(sym);
            symbols.put(sym, sb);
        }
        return sb;
    }

    private void handleRisk(String accountId, long maxNotional) {
        Account acc = getAccount(accountId);
        acc.hasMaxNotional = true;
        acc.maxNotional = maxNotional;
    }

    private boolean exceedsRisk(Account acc, long deltaNotional) {
        if (!acc.hasMaxNotional) {
            return false;
        }
        // Use exact check avoiding overflow if needed (max values: 25000 * 10^9 * 10^9 could exceed long if summed,
        // though problem states "totals fit in signed 64-bit integers")
        return acc.openNotional + deltaNotional > acc.maxNotional;
    }

    private void handlePlace(long orderId, String accountId, String symbolStr, Side side,
                             OrderType type, long price, long qty, long extra, StpMode stp) {
        Account acc = getAccount(accountId);
        SymbolBook book = getSymbolBook(symbolStr);

        // Step A: Pre-trade risk check for LIMIT, ICEBERG, STOP_LIMIT
        if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
            long reqNotional = qty * price;
            if (exceedsRisk(acc, reqNotional)) {
                out.println("REJECTED " + orderId + " RISK_LIMIT");
                return;
            }
        }

        // Step B: STOP_LIMIT submission
        if (type == OrderType.STOP_LIMIT) {
            long prio = ++globalPrio;
            Order stopOrder = new Order(orderId, acc, book, side, type, price, qty, extra, stp, prio);
            acc.openNotional += qty * price;
            book.addPendingStop(stopOrder);
            ordersById.put(orderId, stopOrder);
            return;
        }

        // Step C: FOK Atomicity Check
        if (type == OrderType.FOK) {
            if (!canFillFok(book, acc, side, price, qty, stp)) {
                out.println("REJECTED " + orderId + " FOK_UNFILLABLE");
                return;
            }
        }

        // Step D: Price-Time Priority Matching
        long prio = ++globalPrio;
        Order incoming = new Order(orderId, acc, book, side, type, price, qty, extra, stp, prio);
        MatchOutcome outcome = executeMatch(incoming, qty);

        // Step E: Post-Match Remainder Handling
        if (outcome.remainingQty > 0 && !outcome.cancelledNewest) {
            if (type == OrderType.LIMIT) {
                incoming.visibleQty = outcome.remainingQty;
                incoming.hiddenQty = 0;
                acc.openNotional += outcome.remainingQty * price;
                book.addResting(incoming);
                ordersById.put(orderId, incoming);
            } else if (type == OrderType.ICEBERG) {
                long vis = Math.min(incoming.displayQty, outcome.remainingQty);
                incoming.visibleQty = vis;
                incoming.hiddenQty = outcome.remainingQty - vis;
                acc.openNotional += outcome.remainingQty * price;
                book.addResting(incoming);
                ordersById.put(orderId, incoming);
            } else if (type == OrderType.IOC) {
                out.println("CANCELLED " + orderId + " IOC");
            } else if (type == OrderType.MARKET) {
                out.println("CANCELLED " + orderId + " MARKET_UNFILLED");
            }
        }

        // Step F: STOP_LIMIT Trigger Cascade (BFS)
        if (outcome.traded) {
            runStopCascade(book, outcome.minPx, outcome.maxPx);
        }
    }

    private boolean crosses(Side incomingSide, OrderType incomingType, long incomingPrice, long restingPrice) {
        if (incomingType == OrderType.MARKET) {
            return true;
        }
        if (incomingSide == Side.BUY) {
            return restingPrice <= incomingPrice;
        } else {
            return restingPrice >= incomingPrice;
        }
    }

    private boolean canFillFok(SymbolBook book, Account incomingAcc, Side side, long limitPrice, long qtyNeeded, StpMode stp) {
        long rem = qtyNeeded;
        TreeMap<Long, PriceLevel> oppMap = book.getOppositeSideMap(side);

        for (Map.Entry<Long, PriceLevel> entry : oppMap.entrySet()) {
            long lvlPrice = entry.getKey();
            if (!crosses(side, OrderType.FOK, limitPrice, lvlPrice)) {
                break;
            }
            PriceLevel lvl = entry.getValue();

            // Simulate matching at this price level
            // Note: Iceberg replenishment gives a fresh prio at the back of THIS price level's FIFO queue!
            // Because all orders in this PriceLevel have the exact same price, we must simulate the FIFO queue
            // at this price level accurately (especially with STP CANCEL_NEWEST / CANCEL_OLDEST + Iceberg replenishment).
            ArrayDeque<SimOrder> simQueue = new ArrayDeque<>();
            for (Order curr = lvl.head; curr != null; curr = curr.next) {
                simQueue.addLast(new SimOrder(curr.account, curr.visibleQty, curr.hiddenQty, curr.displayQty));
            }

            while (rem > 0 && !simQueue.isEmpty()) {
                SimOrder resting = simQueue.peekFirst();
                if (resting.account == incomingAcc && stp != StpMode.NONE) {
                    if (stp == StpMode.CANCEL_NEWEST) {
                        return false; // Discards remaining incoming.rem -> cannot fill full qty
                    } else if (stp == StpMode.CANCEL_OLDEST) {
                        simQueue.pollFirst();
                        continue;
                    }
                }

                long fill = Math.min(rem, resting.visibleQty);
                rem -= fill;
                resting.visibleQty -= fill;

                if (resting.visibleQty == 0) {
                    simQueue.pollFirst();
                    if (resting.hiddenQty > 0) {
                        long rep = Math.min(resting.displayQty, resting.hiddenQty);
                        resting.visibleQty = rep;
                        resting.hiddenQty -= rep;
                        simQueue.addLast(resting);
                    }
                }
            }

            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    static class SimOrder {
        final Account account;
        long visibleQty;
        long hiddenQty;
        final long displayQty;

        SimOrder(Account account, long visibleQty, long hiddenQty, long displayQty) {
            this.account = account;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
        }
    }

    private MatchOutcome executeMatch(Order incoming, long initialRem) {
        MatchOutcome outcome = new MatchOutcome();
        long rem = initialRem;
        SymbolBook book = incoming.symbolBook;
        TreeMap<Long, PriceLevel> oppMap = book.getOppositeSideMap(incoming.side);

        while (rem > 0 && !oppMap.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppMap.firstEntry();
            PriceLevel bestLevel = bestEntry.getValue();
            Order resting = bestLevel.head;

            if (!crosses(incoming.side, incoming.type, incoming.price, resting.price)) {
                break;
            }

            // STP check
            if (incoming.account == resting.account && incoming.stp != StpMode.NONE) {
                if (incoming.stp == StpMode.CANCEL_NEWEST) {
                    out.println("CANCELLED " + incoming.orderId + " STP");
                    outcome.cancelledNewest = true;
                    outcome.remainingQty = 0;
                    return outcome;
                } else if (incoming.stp == StpMode.CANCEL_OLDEST) {
                    long restingRemTotal = resting.totalQty();
                    resting.account.openNotional -= restingRemTotal * resting.price;
                    book.removeResting(resting);
                    ordersById.remove(resting.orderId);
                    out.println("CANCELLED " + resting.orderId + " STP");
                    continue;
                }
            }

            // Fill execution
            long fillQty = Math.min(rem, resting.visibleQty);
            long execPrice = resting.price;

            long tradeSeq = ++globalTradeSeq;
            long buyOrderId = incoming.side == Side.BUY ? incoming.orderId : resting.orderId;
            long sellOrderId = incoming.side == Side.SELL ? incoming.orderId : resting.orderId;

            out.println("TRADE " + tradeSeq + " " + book.symbol + " " + buyOrderId + " " + sellOrderId + " " + execPrice + " " + fillQty);

            // Update symbol stats
            book.tradeCount++;
            book.totalVol += fillQty;
            book.totalNotional += fillQty * execPrice;
            book.hasLastTrade = true;
            book.lastTradePrice = execPrice;

            // Update outcome trade price range
            outcome.traded = true;
            if (execPrice < outcome.minPx) outcome.minPx = execPrice;
            if (execPrice > outcome.maxPx) outcome.maxPx = execPrice;

            // Adjust quantities and open_notional
            rem -= fillQty;
            resting.visibleQty -= fillQty;
            bestLevel.totalVisibleQty -= fillQty;
            resting.account.openNotional -= fillQty * resting.price;

            // Resting ICEBERG replenishment or removal
            if (resting.visibleQty == 0) {
                if (resting.hiddenQty > 0) {
                    // Remove from front of level and move to back with replenished slice & fresh prio
                    bestLevel.remove(resting); // Note: resting.visibleQty is 0 so totalVisibleQty -= 0
                    long rep = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = rep;
                    resting.hiddenQty -= rep;
                    resting.prio = ++globalPrio;
                    bestLevel.addLast(resting);
                } else {
                    book.removeResting(resting);
                    ordersById.remove(resting.orderId);
                }
            }
        }

        outcome.remainingQty = rem;
        return outcome;
    }

    private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
        List<Order> newlyTriggered = new ArrayList<>();

        // BUY stop triggers iff stop.stop_price <= max_px
        Iterator<Order> buyIt = book.pendingBuyStops.iterator();
        while (buyIt.hasNext()) {
            Order s = buyIt.next();
            if (s.stopPrice <= maxPx) {
                newlyTriggered.add(s);
                buyIt.remove();
                s.status = OrderStatus.INACTIVE;
            } else {
                break; // sorted ascending by stopPrice
            }
        }

        // SELL stop triggers iff stop.stop_price >= min_px
        Iterator<Order> sellIt = book.pendingSellStops.iterator();
        while (sellIt.hasNext()) {
            Order s = sellIt.next();
            if (s.stopPrice >= minPx) {
                newlyTriggered.add(s);
                sellIt.remove();
                s.status = OrderStatus.INACTIVE;
            } else {
                break; // sorted descending by stopPrice
            }
        }

        if (!newlyTriggered.isEmpty()) {
            newlyTriggered.sort(Comparator.comparingLong(o -> o.prio));
            for (Order s : newlyTriggered) {
                queue.addLast(s);
            }
        }
    }

    private void runStopCascade(SymbolBook book, long initialMinPx, long initialMaxPx) {
        ArrayDeque<Order> activationQueue = new ArrayDeque<>();
        collectTriggeredStops(book, initialMinPx, initialMaxPx, activationQueue);

        while (!activationQueue.isEmpty()) {
            Order s = activationQueue.pollFirst();
            // Note: s is removed from pendingStops. While in activationQueue, could it have been cancelled?
            // All commands are single-threaded sequential; cascade happens within a single PLACE or MODIFY command.
            // Can STP CANCEL_OLDEST cancel a stop in activationQueue? No, STP only hits resting orders on the book!
            ordersById.remove(s.orderId);

            out.println("TRIGGERED " + s.orderId);

            long origQty = s.visibleQty; // stored in visibleQty when created as STOP_LIMIT
            // Release full qty * s.price upfront, then re-add resting remainder if it rests!
            // Let's verify: During executeMatch, could STP or anything inspect open_notional(s.account)?
            // No risk check happens during matching or stop cascade! And removing origQty * s.price upfront
            // then adding rem * s.price if it rests is mathematically identical to:
            // "s's qty * price is already counted in open_notional(s.account) from submission: release filled_qty * s.price
            // for immediate fills (and rem * s.price if terminated by CANCEL_NEWEST), leaving any resting remainder in open_notional."
            // Even better: if s self-trades with another resting order of s.account, neither affects risk checks during matching,
            // and at the end of matching, open_notional has exact resting remainder!
            s.account.openNotional -= origQty * s.price;

            s.type = OrderType.LIMIT;
            s.prio = ++globalPrio;
            s.hiddenQty = 0;

            MatchOutcome outcome = executeMatch(s, origQty);

            if (outcome.remainingQty > 0 && !outcome.cancelledNewest) {
                s.visibleQty = outcome.remainingQty;
                s.hiddenQty = 0;
                s.account.openNotional += outcome.remainingQty * s.price;
                book.addResting(s);
                ordersById.put(s.orderId, s);
            }

            if (outcome.traded) {
                collectTriggeredStops(book, outcome.minPx, outcome.maxPx, activationQueue);
            }
        }
    }

    private void handleCancel(long orderId) {
        Order o = ordersById.get(orderId);
        if (o == null || (o.status != OrderStatus.RESTING && o.status != OrderStatus.PENDING_STOP)) {
            out.println("ERR " + orderId + " NOT_FOUND");
            return;
        }

        if (o.status == OrderStatus.RESTING) {
            long remTotal = o.totalQty();
            o.account.openNotional -= remTotal * o.price;
            o.symbolBook.removeResting(o);
            ordersById.remove(orderId);
            out.println("CANCELLED " + orderId + " USER");
        } else if (o.status == OrderStatus.PENDING_STOP) {
            long remTotal = o.totalQty();
            o.account.openNotional -= remTotal * o.price;
            o.symbolBook.removePendingStop(o);
            ordersById.remove(orderId);
            out.println("CANCELLED " + orderId + " USER");
        }
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        Order o = ordersById.get(orderId);
        if (o == null || o.status != OrderStatus.RESTING || (o.type != OrderType.LIMIT && o.type != OrderType.ICEBERG)) {
            out.println("ERR " + orderId + " NOT_MODIFIABLE");
            return;
        }

        long oldPrice = o.price;
        long oldTotalQty = o.totalQty();
        long deltaNotional = newQty * newPrice - oldTotalQty * oldPrice;

        if (exceedsRisk(o.account, deltaNotional)) {
            out.println("REJECTED " + orderId + " RISK_LIMIT");
            return;
        }

        out.println("MODIFIED " + orderId);
        o.account.openNotional -= oldTotalQty * oldPrice;

        if (newPrice == oldPrice && newQty <= oldTotalQty) {
            // Case 1: Priority Preserved
            PriceLevel lvl = o.level;
            long oldVis = o.visibleQty;
            if (o.type == OrderType.LIMIT) {
                o.visibleQty = newQty;
                o.hiddenQty = 0;
            } else {
                // ICEBERG: shrink hidden reserve first, then visible slice
                long newVis = Math.min(oldVis, newQty);
                o.visibleQty = newVis;
                o.hiddenQty = newQty - newVis;
            }
            lvl.totalVisibleQty += (o.visibleQty - oldVis);
            o.account.openNotional += newQty * newPrice;
        } else {
            // Case 2: Priority Reset & Re-Match
            SymbolBook book = o.symbolBook;
            book.removeResting(o);
            ordersById.remove(orderId);

            o.price = newPrice;
            o.prio = ++globalPrio;

            MatchOutcome outcome = executeMatch(o, newQty);

            if (outcome.remainingQty > 0 && !outcome.cancelledNewest) {
                if (o.type == OrderType.LIMIT) {
                    o.visibleQty = outcome.remainingQty;
                    o.hiddenQty = 0;
                } else {
                    long vis = Math.min(o.displayQty, outcome.remainingQty);
                    o.visibleQty = vis;
                    o.hiddenQty = outcome.remainingQty - vis;
                }
                o.account.openNotional += outcome.remainingQty * newPrice;
                book.addResting(o);
                ordersById.put(orderId, o);
            }

            if (outcome.traded) {
                runStopCascade(book, outcome.minPx, outcome.maxPx);
            }
        }
    }

    private void handleBook(String symbolStr, long depth) {
        SymbolBook book = symbols.get(symbolStr);
        String bidsStr = formatSide(book == null ? null : book.bids, depth);
        String asksStr = formatSide(book == null ? null : book.asks, depth);
        out.println("BOOK " + symbolStr + " BIDS " + bidsStr + " ASKS " + asksStr);
    }

    private String formatSide(TreeMap<Long, PriceLevel> sideMap, long depth) {
        if (sideMap == null || sideMap.isEmpty() || depth <= 0) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        long count = 0;
        for (Map.Entry<Long, PriceLevel> entry : sideMap.entrySet()) {
            if (count >= depth) {
                break;
            }
            PriceLevel lvl = entry.getValue();
            if (lvl.totalVisibleQty <= 0) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(lvl.price).append(':').append(lvl.totalVisibleQty);
            count++;
        }
        return count == 0 ? "NONE" : sb.toString();
    }

    private void handleStats(String symbolStr) {
        SymbolBook book = symbols.get(symbolStr);
        if (book == null) {
            out.println("STATS " + symbolStr + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        String lastStr = book.hasLastTrade ? Long.toString(book.lastTradePrice) : "NONE";
        out.println("STATS " + symbolStr
                + " TRADES " + book.tradeCount
                + " VOL " + book.totalVol
                + " NOTIONAL " + book.totalNotional
                + " LAST " + lastStr
                + " OPEN " + book.restingOrderCount
                + " STOPS " + book.pendingStopCount());
    }

    private void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(System.out)));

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
                    handleRisk(account, maxNotional);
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
                    handlePlace(orderId, account, symbol, side, type, price, qty, extra, stp);
                    break;
                }
                case "CANCEL": {
                    long orderId = Long.parseLong(st.nextToken());
                    handleCancel(orderId);
                    break;
                }
                case "MODIFY": {
                    long orderId = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    handleModify(orderId, newPrice, newQty);
                    break;
                }
                case "BOOK": {
                    String symbol = st.nextToken();
                    long depth = Long.parseLong(st.nextToken());
                    handleBook(symbol, depth);
                    break;
                }
                case "STATS": {
                    String symbol = st.nextToken();
                    handleStats(symbol);
                    break;
                }
                default:
                    break;
            }
        }
        out.flush();
    }

    public static void main(String[] args) throws Exception {
        new Solution().run();
    }
}
