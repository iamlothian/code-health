# Blinded Neutral 3rd-Party Judging Packet

## Model: `gemini-carbon-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3044.1 ms | **Stress Time:** 574.3 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3409.2 ms | **Stress Time:** 589.1 ms
- **Single-File Compliant:** True

```java
import java.io.*;
import java.util.*;

/** Entrypoint for the Aegis Limit Order Book and Continuous Clearing Engine. */
public class Solution {
    private Solution() {
    }

    /** Reads protocol commands from stdin and writes execution events to stdout. */
    public static void main(String[] args) {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        PrintWriter writer = new PrintWriter(System.out, false);
        MatchingEngine engine = new MatchingEngine(new EventLogger(writer));
        ProtocolReader protocol = new ProtocolReader(engine);
        try {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!protocol.processLine(line)) {
                    break;
                }
            }
            writer.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading stdin", e);
        }
    }
}

/** Order direction on a symbol order book. */
enum Side {
    BUY,
    SELL;

    /** Returns the opposing book side. */
    Side opposite() {
        return this == BUY ? SELL : BUY;
    }

    /** Checks whether an incoming aggressor price crosses a resting maker price. */
    boolean crosses(OrderType incomingType, long incomingPrice, long restingPrice) {
        if (incomingType == OrderType.MARKET) {
            return true;
        }
        return this == BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }
}

/** Supported order execution types. */
enum OrderType {
    LIMIT,
    MARKET,
    IOC,
    FOK,
    ICEBERG,
    STOP_LIMIT;

    /** Returns true if pre-trade notional limits apply to this order type. */
    boolean requiresRiskCheck() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }

    /** Returns true if an unfilled remainder rests on the order book. */
    boolean canRest() {
        return this == LIMIT || this == ICEBERG;
    }
}

/** Self-trade prevention policy. */
enum StpPolicy {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Lifecycle state of an active or completed order. */
enum OrderStatus {
    PENDING_STOP,
    RESTING,
    INACTIVE
}

/** Parsed parameters of a PLACE command. */
record PlaceRequest(
        long orderId, String account, String symbol, Side side,
        OrderType type, long price, long qty, long extra, StpPolicy stp) {

    /** Parses a PLACE command from the remaining tokens on a line. */
    static PlaceRequest parse(StringTokenizer tok) {
        return new PlaceRequest(
                Long.parseLong(tok.nextToken()), tok.nextToken(), tok.nextToken(),
                Side.valueOf(tok.nextToken()), OrderType.valueOf(tok.nextToken()),
                Long.parseLong(tok.nextToken()), Long.parseLong(tok.nextToken()),
                Long.parseLong(tok.nextToken()), StpPolicy.valueOf(tok.nextToken()));
    }

    /** Computes full order notional at submission. */
    long notional() {
        return qty * price;
    }

    /** Checks whether submitting this order exceeds the account risk limit. */
    boolean exceedsRisk(RiskManager risk) {
        return type.requiresRiskCheck() && !risk.canReplace(account, 0L, notional());
    }
}

/** Immutable identity and policy attributes fixed when an order is created. */
record OrderHeader(long id, String account, String symbol, Side side, long extra, StpPolicy stp) {
}

/** Executed fill details ready for output formatting. */
record TradeRecord(long seq, String symbol, long buyId, long sellId, long price, long qty) {
    /** Builds a trade record resolving buyer and seller order IDs from aggressor side. */
    static TradeRecord fromMatch(long seq, OrderEntry taker, OrderEntry maker, long fillQty) {
        boolean takerBuys = taker.header.side() == Side.BUY;
        long buyId = takerBuys ? taker.header.id() : maker.header.id();
        long sellId = takerBuys ? maker.header.id() : taker.header.id();
        return new TradeRecord(seq, taker.header.symbol(), buyId, sellId, maker.price, fillQty);
    }
}

/** Trade execution price range produced by a single matching pass. */
record MatchBand(boolean hasTrades, long minPrice, long maxPrice) {
}

/** Global monotonic sequence generator for trade IDs and time priority numbers. */
final class SequenceGenerator {
    private long tradeSeq = 0L;
    private long prioritySeq = 0L;

    /** Allocates the next 1-based global trade sequence number. */
    long nextTradeSeq() {
        return ++tradeSeq;
    }

    /** Allocates the next 1-based global time-priority sequence number. */
    long nextPriority() {
        return ++prioritySeq;
    }
}

/** Account-level pre-trade open notional exposure tracker. */
final class RiskManager {
    private final Map<String, Long> maxNotionals = new HashMap<>();
    private final Map<String, Long> openNotionals = new HashMap<>();

    /** Sets or updates the maximum allowed open notional for an account. */
    void setLimit(String account, long maxNotional) {
        maxNotionals.put(account, maxNotional);
    }

    /** Verifies whether replacing oldNotional with newNotional stays within account cap. */
    boolean canReplace(String account, long oldNotional, long newNotional) {
        Long limit = maxNotionals.get(account);
        if (limit == null) {
            return true;
        }
        long current = openNotionals.getOrDefault(account, 0L);
        return current - oldNotional + newNotional <= limit;
    }

    /** Adjusts an account's open notional exposure by signed delta. */
    void adjustExposure(String account, long delta) {
        if (delta != 0L) {
            openNotionals.merge(account, delta, Long::sum);
        }
    }
}

/** Emits formatted engine events and query responses to the output writer. */
final class EventLogger {
    private final PrintWriter out;

    /** Creates an event logger writing to the supplied output stream. */
    EventLogger(PrintWriter out) {
        this.out = out;
    }

    /** Emits a REJECTED event line. */
    void rejected(long orderId, String reason) {
        out.println("REJECTED " + orderId + " " + reason);
    }

    /** Emits a CANCELLED event line. */
    void cancelled(long orderId, String reason) {
        out.println("CANCELLED " + orderId + " " + reason);
    }

    /** Emits an ERR event line. */
    void error(long orderId, String reason) {
        out.println("ERR " + orderId + " " + reason);
    }

    /** Emits a TRIGGERED stop-limit activation line. */
    void triggered(long orderId) {
        out.println("TRIGGERED " + orderId);
    }

    /** Emits a MODIFIED order acknowledgement line. */
    void modified(long orderId) {
        out.println("MODIFIED " + orderId);
    }

    /** Emits a TRADE execution line. */
    void trade(TradeRecord trade) {
        out.println("TRADE " + trade.seq() + " " + trade.symbol() + " " + trade.buyId()
                + " " + trade.sellId() + " " + trade.price() + " " + trade.qty());
    }

    /** Emits an L2 BOOK snapshot line. */
    void book(String symbol, String bidsStr, String asksStr) {
        out.println("BOOK " + symbol + " BIDS " + bidsStr + " ASKS " + asksStr);
    }

    /** Emits a STATS summary line for a symbol. */
    void stats(String symbol, MarketStats stats, int openOrders, int pendingStops) {
        String lastPx = stats.hasTraded() ? Long.toString(stats.lastTradePrice()) : "NONE";
        out.println("STATS " + symbol + " TRADES " + stats.tradeCount()
                + " VOL " + stats.totalVolume() + " NOTIONAL " + stats.totalNotional()
                + " LAST " + lastPx + " OPEN " + openOrders + " STOPS " + pendingStops);
    }
}

/** Tracks visible slice and hidden iceberg reserve quantities for an order. */
final class IcebergQty {
    private final long displayQty;
    long visible;
    long hidden;

    /** Initializes quantity state with full quantity in visible before resting split. */
    IcebergQty(long initialQty, long displayQty) {
        this.displayQty = displayQty;
        this.visible = initialQty;
    }

    /** Returns combined visible and hidden remaining quantity. */
    long total() {
        return visible + hidden;
    }

    /** Resets quantity to an unsplit total ahead of aggressive matching. */
    void resetUnallocated(long totalQty) {
        this.visible = totalQty;
        this.hidden = 0L;
    }

    /** Partitions resting remainder into visible display slice and hidden reserve. */
    void initResting(OrderType type, long totalQty) {
        splitQuantity(type, displayQty, totalQty);
    }

    /** Shrinks total quantity in place, consuming hidden reserve before visible slice. */
    long reduceInPlace(OrderType type, long newTotalQty) {
        long oldVisible = this.visible;
        splitQuantity(type, oldVisible, newTotalQty);
        return oldVisible - this.visible;
    }

    /** Reloads visible slice from hidden reserve up to displayQty. */
    void replenish() {
        long slice = Math.min(displayQty, this.hidden);
        this.visible = slice;
        this.hidden -= slice;
    }

    private void splitQuantity(OrderType type, long maxVisible, long totalQty) {
        this.visible = type == OrderType.ICEBERG ? Math.min(maxVisible, totalQty) : totalQty;
        this.hidden = totalQty - this.visible;
    }
}

/** Intrusive doubly-linked list node linking a resting order into its price queue. */
final class QueueNode {
    final OrderEntry order;
    PriceQueue queue;
    QueueNode prev;
    QueueNode next;

    /** Binds a queue link node to its owning order entry. */
    QueueNode(OrderEntry order) {
        this.order = order;
    }
}

/** Mutable representation of a pending stop or resting book order. */
final class OrderEntry {
    final OrderHeader header;
    final IcebergQty qty;
    final QueueNode node;
    OrderType workingType;
    OrderStatus status;
    long price;
    long priority;

    /** Constructs an order entry from a parsed PLACE request. */
    OrderEntry(PlaceRequest req, long priority, OrderStatus status) {
        this.header = new OrderHeader(
                req.orderId(), req.account(), req.symbol(), req.side(), req.extra(), req.stp());
        this.qty = new IcebergQty(req.qty(), req.extra());
        this.node = new QueueNode(this);
        this.workingType = req.type();
        this.status = status;
        this.price = req.price();
        this.priority = priority;
    }

    /** Returns remaining open notional value for risk accounting. */
    long openNotional() {
        return qty.total() * price;
    }

    /** Resets price, quantity, type, and priority before re-entering matching. */
    void resetForMatch(OrderType nextType, long nextPrice, long nextQty, long nextPrio) {
        this.workingType = nextType;
        this.status = OrderStatus.INACTIVE;
        this.price = nextPrice;
        this.priority = nextPrio;
        this.qty.resetUnallocated(nextQty);
    }
}

/** FIFO queue of resting orders sharing a single price level. */
final class PriceQueue {
    final long price;
    QueueNode head;
    private QueueNode tail;
    long visibleSum;

    /** Creates an empty FIFO order queue at the given limit price. */
    PriceQueue(long price) {
        this.price = price;
    }

    /** Returns the oldest resting order at this price level, or null if empty. */
    OrderEntry peekFirst() {
        return head == null ? null : head.order;
    }

    /** Appends an order to the tail of this price queue and adds its visible quantity. */
    void enqueue(OrderEntry entry) {
        QueueNode link = entry.node;
        link.queue = this;
        link.prev = tail;
        link.next = null;
        if (tail == null) {
            head = link;
        } else {
            tail.next = link;
        }
        tail = link;
        visibleSum += entry.qty.visible;
    }

    /** Unlinks an order from this queue in O(1) time and subtracts its visible quantity. */
    void detach(OrderEntry entry) {
        QueueNode link = entry.node;
        visibleSum -= entry.qty.visible;
        if (link.prev == null) {
            head = link.next;
        } else {
            link.prev.next = link.next;
        }
        if (link.next == null) {
            tail = link.prev;
        } else {
            link.next.prev = link.prev;
        }
        link.prev = null;
        link.next = null;
        link.queue = null;
    }
}

/** Half-book storing sorted price queues for either bids or asks. */
final class HalfBook {
    private final NavigableMap<Long, PriceQueue> levels;
    int restingCount = 0;

    /** Initializes a sorted half-book ordered best-price-first for the given side. */
    HalfBook(Side side) {
        Comparator<Long> cmp = side == Side.BUY ? Comparator.reverseOrder() : Comparator.naturalOrder();
        this.levels = new TreeMap<>(cmp);
    }

    /** Returns the best-priced queue on this side, or null if empty. */
    PriceQueue bestQueue() {
        Map.Entry<Long, PriceQueue> first = levels.firstEntry();
        return first == null ? null : first.getValue();
    }

    /** Inserts a resting order at the tail of its price queue. */
    void insert(OrderEntry entry) {
        levels.computeIfAbsent(entry.price, PriceQueue::new).enqueue(entry);
        restingCount++;
    }

    /** Removes a resting order and prunes its price queue if empty. */
    void remove(OrderEntry entry) {
        PriceQueue queue = levels.get(entry.price);
        if (queue == null) {
            return;
        }
        queue.detach(entry);
        restingCount--;
        if (queue.head == null) {
            levels.remove(queue.price);
        }
    }

    /** Detaches, replenishes, and re-appends an exhausted iceberg slice at a fresh priority. */
    void cycleIceberg(OrderEntry entry, long newPriority) {
        PriceQueue queue = levels.get(entry.price);
        queue.detach(entry);
        entry.qty.replenish();
        entry.priority = newPriority;
        queue.enqueue(entry);
    }

    /** Formats up to maxDepth price levels into aggregated price:qty pairs. */
    String renderDepth(long maxDepth) {
        StringBuilder out = new StringBuilder();
        long limit = Math.min(maxDepth, levels.size());
        long emitted = 0L;
        for (PriceQueue queue : levels.values()) {
            if (emitted == limit) {
                break;
            }
            if (emitted > 0L) {
                out.append(',');
            }
            out.append(queue.price).append(':').append(queue.visibleSum);
            emitted++;
        }
        return emitted == 0L ? "NONE" : out.toString();
    }

    /** Exposes price queues in price-priority order for non-mutating FOK inspection. */
    Iterable<PriceQueue> queues() {
        return levels.values();
    }
}

/** Price-indexed pending STOP_LIMIT order registry for a single symbol. */
final class PendingStopBook {
    private final NavigableMap<Long, List<OrderEntry>> buyStops = new TreeMap<>();
    private final NavigableMap<Long, List<OrderEntry>> sellStops = new TreeMap<>();
    int totalStops = 0;

    /** Stores a newly accepted STOP_LIMIT order under its stop trigger price. */
    void register(OrderEntry stopOrder) {
        indexFor(stopOrder.header.side())
                .computeIfAbsent(stopOrder.header.extra(), k -> new ArrayList<>())
                .add(stopOrder);
        totalStops++;
    }

    /** Removes a pending STOP_LIMIT order when cancelled by the user. */
    void unregister(OrderEntry stopOrder) {
        NavigableMap<Long, List<OrderEntry>> index = indexFor(stopOrder.header.side());
        long triggerPrice = stopOrder.header.extra();
        List<OrderEntry> bucket = index.get(triggerPrice);
        if (bucket != null && bucket.remove(stopOrder)) {
            totalStops--;
            if (bucket.isEmpty()) {
                index.remove(triggerPrice);
            }
        }
    }

    /** Removes and returns all stops triggered by [minTradePx, maxTradePx] ordered by prio. */
    List<OrderEntry> drainTriggered(long minTradePx, long maxTradePx) {
        List<OrderEntry> activated = new ArrayList<>();
        drainSlice(buyStops.headMap(maxTradePx, true), activated);
        drainSlice(sellStops.tailMap(minTradePx, true), activated);
        if (activated.size() > 1) {
            activated.sort(Comparator.comparingLong(o -> o.priority));
        }
        return activated;
    }

    private NavigableMap<Long, List<OrderEntry>> indexFor(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }

    private void drainSlice(NavigableMap<Long, List<OrderEntry>> slice, List<OrderEntry> out) {
        if (slice.isEmpty()) {
            return;
        }
        for (List<OrderEntry> bucket : slice.values()) {
            totalStops -= bucket.size();
            out.addAll(bucket);
        }
        slice.clear();
    }
}

/** Cumulative trade metrics for a single symbol. */
final class MarketStats {
    private long tradeCount = 0L;
    private long totalVolume = 0L;
    private long totalNotional = 0L;
    private long lastTradePrice = 0L;
    private boolean hasTraded = false;

    /** Records an executed trade into cumulative symbol statistics. */
    void onTrade(long execPrice, long fillQty) {
        tradeCount++;
        totalVolume += fillQty;
        totalNotional += execPrice * fillQty;
        lastTradePrice = execPrice;
        hasTraded = true;
    }

    /** Returns total executed trade count. */
    long tradeCount() {
        return tradeCount;
    }

    /** Returns total executed share/contract volume. */
    long totalVolume() {
        return totalVolume;
    }

    /** Returns cumulative executed notional value. */
    long totalNotional() {
        return totalNotional;
    }

    /** Returns most recent execution price. */
    long lastTradePrice() {
        return lastTradePrice;
    }

    /** Returns true if at least one trade has executed on this symbol. */
    boolean hasTraded() {
        return hasTraded;
    }
}

/** Aggregates bid/ask books, pending stops, and statistics for one symbol. */
final class OrderBook {
    final String symbol;
    final HalfBook bids = new HalfBook(Side.BUY);
    final HalfBook asks = new HalfBook(Side.SELL);
    final PendingStopBook stops = new PendingStopBook();
    final MarketStats stats = new MarketStats();

    /** Creates an empty symbol order book. */
    OrderBook(String symbol) {
        this.symbol = symbol;
    }

    /** Selects the bid or ask half-book for the given side. */
    HalfBook half(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns combined count of active resting orders across both sides. */
    int openCount() {
        return bids.restingCount + asks.restingCount;
    }
}

/** Read-only pre-check determining whether a FOK order can fill in full without STP abort. */
final class FokInspector {
    private FokInspector() {
    }

    /** Simulates FOK execution across crossing opposite price levels without mutating state. */
    static boolean isFillable(PlaceRequest req, HalfBook opposite) {
        long remaining = req.qty();
        for (PriceQueue queue : opposite.queues()) {
            if (!req.side().crosses(OrderType.FOK, req.price(), queue.price)) {
                return false;
            }
            remaining = inspectQueue(req, queue, remaining);
            if (remaining <= 0L) {
                return remaining == 0L;
            }
        }
        return false;
    }

    private static long inspectQueue(PlaceRequest req, PriceQueue queue, long needed) {
        if (req.stp() == StpPolicy.CANCEL_NEWEST && containsAccount(req.account(), queue)) {
            return fillBeforeSelfOrder(req.account(), queue, needed);
        }
        return fillAcrossWholeQueue(req, queue, needed);
    }

    private static boolean containsAccount(String account, PriceQueue queue) {
        for (QueueNode cur = queue.head; cur != null; cur = cur.next) {
            if (cur.order.header.account().equals(account)) {
                return true;
            }
        }
        return false;
    }

    private static long fillBeforeSelfOrder(String account, PriceQueue queue, long needed) {
        long rem = needed;
        for (QueueNode cur = queue.head; cur != null; cur = cur.next) {
            OrderEntry maker = cur.order;
            if (maker.header.account().equals(account)) {
                return -1L;
            }
            rem -= Math.min(rem, maker.qty.visible);
            if (rem == 0L) {
                return 0L;
            }
        }
        return rem;
    }

    private static long fillAcrossWholeQueue(PlaceRequest req, PriceQueue queue, long needed) {
        long rem = needed;
        for (QueueNode cur = queue.head; cur != null; cur = cur.next) {
            OrderEntry maker = cur.order;
            boolean skipped = req.stp() == StpPolicy.CANCEL_OLDEST
                    && maker.header.account().equals(req.account());
            if (!skipped) {
                rem -= Math.min(rem, maker.qty.total());
                if (rem == 0L) {
                    return 0L;
                }
            }
        }
        return rem;
    }
}

/** Tracks mutable state during a single aggressive order matching pass. */
final class MatchContext {
    final OrderEntry taker;
    final boolean preReserved;
    long remaining;
    boolean abortedByStp = false;
    private boolean executedTrade = false;
    private long minTradePx = Long.MAX_VALUE;
    private long maxTradePx = Long.MIN_VALUE;

    /** Creates matching pass context for an incoming or triggered taker order. */
    MatchContext(OrderEntry taker, long initialQty, boolean preReserved) {
        this.taker = taker;
        this.remaining = initialQty;
        this.preReserved = preReserved;
    }

    /** Records an executed fill against the taker order. */
    void onFill(long fillQty, long execPrice) {
        this.remaining -= fillQty;
        this.executedTrade = true;
        this.minTradePx = Math.min(this.minTradePx, execPrice);
        this.maxTradePx = Math.max(this.maxTradePx, execPrice);
    }

    /** Builds the immutable trade price band summary for stop trigger checks. */
    MatchBand summary() {
        return new MatchBand(executedTrade, minTradePx, maxTradePx);
    }
}

/** Settles post-match taker remainders and exposure adjustments. */
final class RemainderSettler {
    private final RiskManager risk;
    private final Map<Long, OrderEntry> liveOrders;
    private final EventLogger logger;

    /** Creates a post-match taker remainder settler. */
    RemainderSettler(
            RiskManager risk, Map<Long, OrderEntry> liveOrders, EventLogger logger) {
        this.risk = risk;
        this.liveOrders = liveOrders;
        this.logger = logger;
    }

    /** Settles risk exposure and rests or cancels any unfilled taker remainder. */
    void settle(OrderBook book, MatchContext ctx, long filledQty) {
        OrderEntry taker = ctx.taker;
        if (ctx.preReserved && filledQty > 0L) {
            risk.adjustExposure(taker.header.account(), -filledQty * taker.price);
        }
        if (ctx.abortedByStp) {
            if (ctx.preReserved && ctx.remaining > 0L) {
                risk.adjustExposure(taker.header.account(), -ctx.remaining * taker.price);
            }
            return;
        }
        if (ctx.remaining > 0L) {
            restOrCancel(book, taker, ctx.remaining, ctx.preReserved);
        }
    }

    private void restOrCancel(
            OrderBook book, OrderEntry taker, long remaining, boolean preReserved) {
        if (taker.workingType.canRest()) {
            taker.qty.initResting(taker.workingType, remaining);
            taker.status = OrderStatus.RESTING;
            book.half(taker.header.side()).insert(taker);
            liveOrders.put(taker.header.id(), taker);
            if (!preReserved) {
                risk.adjustExposure(taker.header.account(), remaining * taker.price);
            }
        } else if (taker.workingType == OrderType.IOC) {
            logger.cancelled(taker.header.id(), "IOC");
        } else if (taker.workingType == OrderType.MARKET) {
            logger.cancelled(taker.header.id(), "MARKET_UNFILLED");
        }
    }
}

/** Performs price-time matching, STP handling, and BFS stop cascades. */
final class ExecutionPipeline {
    private final SequenceGenerator seq;
    private final RiskManager risk;
    private final Map<Long, OrderEntry> liveOrders;
    private final EventLogger logger;
    private final RemainderSettler settler;

    /** Creates an execution pipeline wired to shared sequence, risk, and live order state. */
    ExecutionPipeline(
            SequenceGenerator seq,
            RiskManager risk,
            Map<Long, OrderEntry> liveOrders,
            EventLogger logger) {
        this.seq = seq;
        this.risk = risk;
        this.liveOrders = liveOrders;
        this.logger = logger;
        this.settler = new RemainderSettler(risk, liveOrders, logger);
    }

    /** Executes an unreserved incoming or modified order and triggers any stop cascade. */
    void processAggressive(OrderBook book, OrderEntry taker, long initialQty) {
        MatchBand band = matchOrder(book, new MatchContext(taker, initialQty, false));
        if (band.hasTrades()) {
            cascadeStops(book, band);
        }
    }

    private void cascadeStops(OrderBook book, MatchBand initialBand) {
        Deque<OrderEntry> fifo = new ArrayDeque<>(
                book.stops.drainTriggered(initialBand.minPrice(), initialBand.maxPrice()));
        while (!fifo.isEmpty()) {
            MatchBand stepBand = activateStop(book, fifo.pollFirst());
            if (stepBand.hasTrades()) {
                fifo.addAll(book.stops.drainTriggered(stepBand.minPrice(), stepBand.maxPrice()));
            }
        }
    }

    private MatchBand activateStop(OrderBook book, OrderEntry stop) {
        liveOrders.remove(stop.header.id());
        logger.triggered(stop.header.id());
        long stopQty = stop.qty.total();
        stop.resetForMatch(OrderType.LIMIT, stop.price, stopQty, seq.nextPriority());
        return matchOrder(book, new MatchContext(stop, stopQty, true));
    }

    private MatchBand matchOrder(OrderBook book, MatchContext ctx) {
        OrderEntry taker = ctx.taker;
        long initialQty = ctx.remaining;
        HalfBook makerSide = book.half(taker.header.side().opposite());
        while (ctx.remaining > 0L && !ctx.abortedByStp) {
            OrderEntry maker = nextCrossingMaker(makerSide, taker);
            if (maker == null) {
                break;
            }
            if (!handleSelfTrade(makerSide, ctx, maker)) {
                executeFill(book, makerSide, ctx, maker);
            }
        }
        settler.settle(book, ctx, initialQty - ctx.remaining);
        return ctx.summary();
    }

    private OrderEntry nextCrossingMaker(HalfBook makerSide, OrderEntry taker) {
        PriceQueue best = makerSide.bestQueue();
        if (best == null || !taker.header.side().crosses(taker.workingType, taker.price, best.price)) {
            return null;
        }
        return best.peekFirst();
    }

    private boolean handleSelfTrade(HalfBook makerSide, MatchContext ctx, OrderEntry maker) {
        OrderEntry taker = ctx.taker;
        if (taker.header.stp() == StpPolicy.NONE
                || !taker.header.account().equals(maker.header.account())) {
            return false;
        }
        if (taker.header.stp() == StpPolicy.CANCEL_NEWEST) {
            logger.cancelled(taker.header.id(), "STP");
            ctx.abortedByStp = true;
            return true;
        }
        makerSide.remove(maker);
        liveOrders.remove(maker.header.id());
        risk.adjustExposure(maker.header.account(), -maker.openNotional());
        maker.status = OrderStatus.INACTIVE;
        logger.cancelled(maker.header.id(), "STP");
        return true;
    }

    private void executeFill(
            OrderBook book, HalfBook makerSide, MatchContext ctx, OrderEntry maker) {
        long fillQty = Math.min(ctx.remaining, maker.qty.visible);
        long execPx = maker.price;
        logger.trade(TradeRecord.fromMatch(seq.nextTradeSeq(), ctx.taker, maker, fillQty));
        book.stats.onTrade(execPx, fillQty);
        ctx.onFill(fillQty, execPx);

        maker.qty.visible -= fillQty;
        maker.node.queue.visibleSum -= fillQty;
        risk.adjustExposure(maker.header.account(), -fillQty * execPx);
        finalizeMaker(makerSide, maker);
    }

    private void finalizeMaker(HalfBook makerSide, OrderEntry maker) {
        if (maker.qty.visible > 0L) {
            return;
        }
        if (maker.qty.hidden > 0L) {
            makerSide.cycleIceberg(maker, seq.nextPriority());
            return;
        }
        makerSide.remove(maker);
        liveOrders.remove(maker.header.id());
        maker.status = OrderStatus.INACTIVE;
    }
}

/** Top-level multi-symbol matching engine coordinating risk, books, and order lifecycle. */
final class MatchingEngine {
    private final SequenceGenerator seq = new SequenceGenerator();
    private final RiskManager risk = new RiskManager();
    private final Map<String, OrderBook> books = new HashMap<>();
    private final Map<Long, OrderEntry> liveOrders = new HashMap<>();
    private final EventLogger logger;
    private final ExecutionPipeline pipeline;

    /** Creates a matching engine emitting events to the given logger. */
    MatchingEngine(EventLogger logger) {
        this.logger = logger;
        this.pipeline = new ExecutionPipeline(seq, risk, liveOrders, logger);
    }

    /** Handles RISK command to configure an account's maximum open notional. */
    void onRisk(String account, long maxNotional) {
        risk.setLimit(account, maxNotional);
    }

    /** Handles BOOK command to emit aggregated L2 visible depth. */
    void onBook(String symbol, long depth) {
        OrderBook book = books.get(symbol);
        if (book == null || depth <= 0L) {
            logger.book(symbol, "NONE", "NONE");
            return;
        }
        logger.book(symbol, book.bids.renderDepth(depth), book.asks.renderDepth(depth));
    }

    /** Handles STATS command to emit symbol trading and book metrics. */
    void onStats(String symbol) {
        OrderBook book = books.get(symbol);
        if (book == null) {
            logger.stats(symbol, new MarketStats(), 0, 0);
            return;
        }
        logger.stats(symbol, book.stats, book.openCount(), book.stops.totalStops);
    }

    /** Handles CANCEL command for active resting orders and pending stop orders. */
    void onCancel(long orderId) {
        OrderEntry entry = liveOrders.remove(orderId);
        if (entry == null) {
            logger.error(orderId, "NOT_FOUND");
            return;
        }
        OrderBook book = books.get(entry.header.symbol());
        if (entry.status == OrderStatus.PENDING_STOP) {
            book.stops.unregister(entry);
        } else {
            book.half(entry.header.side()).remove(entry);
        }
        risk.adjustExposure(entry.header.account(), -entry.openNotional());
        entry.status = OrderStatus.INACTIVE;
        logger.cancelled(orderId, "USER");
    }

    /** Handles PLACE command across all supported order types. */
    void onPlace(PlaceRequest req) {
        if (req.exceedsRisk(risk)) {
            logger.rejected(req.orderId(), "RISK_LIMIT");
            return;
        }
        OrderBook book = books.computeIfAbsent(req.symbol(), OrderBook::new);
        if (req.type() == OrderType.STOP_LIMIT) {
            submitPendingStop(book, req);
            return;
        }
        if (req.type() == OrderType.FOK
                && !FokInspector.isFillable(req, book.half(req.side().opposite()))) {
            logger.rejected(req.orderId(), "FOK_UNFILLABLE");
            return;
        }
        OrderEntry order = new OrderEntry(req, seq.nextPriority(), OrderStatus.INACTIVE);
        pipeline.processAggressive(book, order, req.qty());
    }

    /** Handles MODIFY command for resting LIMIT and ICEBERG orders. */
    void onModify(long orderId, long newPrice, long newQty) {
        OrderEntry entry = liveOrders.get(orderId);
        if (entry == null || entry.status != OrderStatus.RESTING) {
            logger.error(orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldNotional = entry.openNotional();
        long newNotional = newQty * newPrice;
        if (!risk.canReplace(entry.header.account(), oldNotional, newNotional)) {
            logger.rejected(orderId, "RISK_LIMIT");
            return;
        }
        applyModify(entry, oldNotional, newPrice, newQty);
    }

    private void applyModify(OrderEntry entry, long oldNotional, long newPrice, long newQty) {
        logger.modified(entry.header.id());
        risk.adjustExposure(entry.header.account(), -oldNotional);
        if (newPrice == entry.price && newQty <= entry.qty.total()) {
            entry.node.queue.visibleSum -= entry.qty.reduceInPlace(entry.workingType, newQty);
            risk.adjustExposure(entry.header.account(), newQty * newPrice);
            return;
        }
        reenterModifiedOrder(entry, newPrice, newQty);
    }

    private void submitPendingStop(OrderBook book, PlaceRequest req) {
        OrderEntry stop = new OrderEntry(req, seq.nextPriority(), OrderStatus.PENDING_STOP);
        book.stops.register(stop);
        liveOrders.put(stop.header.id(), stop);
        risk.adjustExposure(req.account(), req.notional());
    }

    private void reenterModifiedOrder(OrderEntry entry, long newPrice, long newQty) {
        OrderBook book = books.get(entry.header.symbol());
        book.half(entry.header.side()).remove(entry);
        liveOrders.remove(entry.header.id());
        entry.resetForMatch(entry.workingType, newPrice, newQty, seq.nextPriority());
        pipeline.processAggressive(book, entry, newQty);
    }
}

/** Parses whitespace-delimited protocol lines and dispatches them to the matching engine. */
final class ProtocolReader {
    private final MatchingEngine engine;

    /** Creates a protocol reader dispatching commands into the given engine. */
    ProtocolReader(MatchingEngine engine) {
        this.engine = engine;
    }

    /** Processes one input line; returns false when END is encountered. */
    boolean processLine(String line) {
        StringTokenizer tok = new StringTokenizer(line);
        if (!tok.hasMoreTokens()) {
            return true;
        }
        String verb = tok.nextToken();
        if ("END".equals(verb)) {
            return false;
        }
        dispatchVerb(verb, tok);
        return true;
    }

    private void dispatchVerb(String verb, StringTokenizer tok) {
        switch (verb) {
            case "PLACE" -> engine.onPlace(PlaceRequest.parse(tok));
            case "CANCEL" -> engine.onCancel(Long.parseLong(tok.nextToken()));
            case "MODIFY" -> engine.onModify(
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()));
            case "RISK" -> engine.onRisk(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "BOOK" -> engine.onBook(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "STATS" -> engine.onStats(tok.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + verb);
        }
    }
}
```

## Model: `gemini-helium-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2734.8 ms | **Stress Time:** 487.7 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

/**
 * Entry point for the Aegis Limit Order Book and Continuous Clearing Engine.
 */
public class Solution {
    /**
     * Reads commands from stdin, executes them via {@link MatchingEngine}, and prints output.
     *
     * @param args unused command-line arguments
     * @throws IOException if reading from standard input fails
     */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        MatchingEngine engine = new MatchingEngine();
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.equals("END")) {
                break;
            }
            engine.executeLine(trimmed);
        }
        System.out.print(engine.getOutput());
    }
}

/** Order side (buy or sell). */
enum Side {
    BUY,
    SELL
}

/** Supported order types. */
enum OrderType {
    LIMIT,
    MARKET,
    IOC,
    FOK,
    ICEBERG,
    STOP_LIMIT
}

/** Self-trade prevention mode. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Immutable metadata for a submitted order. */
record OrderSpec(
    long orderId,
    String account,
    String symbol,
    Side side,
    OrderType type,
    long displayQty,
    long stopPrice,
    StpMode stp
) {}

/** Parsed PLACE command payload. */
record PlaceCommand(OrderSpec spec, long price, long qty) {}

/** Price range of trades executed during a single matching pass. */
record TradeRange(boolean traded, long minPx, long maxPx) {
    /** Empty range representing zero trades. */
    static final TradeRange NONE = new TradeRange(false, Long.MAX_VALUE, Long.MIN_VALUE);

    /** Returns an updated range incorporating the given execution price. */
    TradeRange include(long price) {
        return new TradeRange(true, Math.min(minPx, price), Math.max(maxPx, price));
    }
}

/** Mutable slice state used during side-effect-free FOK simulation. */
final class SimSlice {
    final String account;
    final long displayQty;
    long visible;
    long hidden;

    /** Creates a simulation slice copied from an active resting order. */
    SimSlice(Order order) {
        this.account = order.spec.account();
        this.displayQty = order.spec.displayQty();
        this.visible = order.visibleQty;
        this.hidden = order.hiddenQty;
    }

    /** Replenishes visible quantity from hidden reserve when depleted. */
    void replenish() {
        long moved = Math.min(displayQty, hidden);
        visible = moved;
        hidden -= moved;
    }
}

/** Mutable runtime state for a single resting or pending order. */
final class Order {
    final OrderSpec spec;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean active;
    boolean resting;

    /** Creates a new order with the given immutable spec and initial quantities. */
    Order(OrderSpec spec, long price, long visibleQty, long hiddenQty, long prio) {
        this.spec = spec;
        this.price = price;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
        this.prio = prio;
        this.active = true;
    }

    /** Returns the total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns the total open notional for this order. */
    long notional() {
        return totalQty() * price;
    }
}

/** Tracks per-account open-notional limits and current exposure. */
final class RiskLedger {
    private final Map<String, Long> limits = new HashMap<>();
    private final Map<String, Long> open = new HashMap<>();

    /** Sets or updates the open-notional cap for an account. */
    void setLimit(String account, long maxNotional) {
        limits.put(account, maxNotional);
    }

    /** Checks whether adding delta notional stays within the account cap. */
    boolean hasCapacity(String account, long delta) {
        Long cap = limits.get(account);
        if (cap == null) {
            return true;
        }
        return open.getOrDefault(account, 0L) + delta <= cap;
    }

    /** Adds notional exposure to an account. */
    void add(String account, long notional) {
        if (notional > 0) {
            open.put(account, open.getOrDefault(account, 0L) + notional);
        }
    }

    /** Releases notional exposure from an account. */
    void release(String account, long notional) {
        if (notional <= 0) {
            return;
        }
        long updated = open.getOrDefault(account, 0L) - notional;
        if (updated == 0) {
            open.remove(account);
        } else {
            open.put(account, updated);
        }
    }
}

/** FIFO queue of orders sharing a single price level. */
final class PriceLevel {
    final Deque<Order> queue = new ArrayDeque<>();
    long visibleTotal;

    /** Appends an order to the back of the FIFO queue. */
    void add(Order order) {
        queue.addLast(order);
        visibleTotal += order.visibleQty;
    }

    /** Discards inactive orders from the front and returns the best active order. */
    Order peekActive() {
        while (!queue.isEmpty() && !queue.peekFirst().active) {
            queue.removeFirst();
        }
        return queue.peekFirst();
    }

    /** Removes the front active order from the queue. */
    void pollFront() {
        Order front = queue.removeFirst();
        visibleTotal -= front.visibleQty;
    }

    /** Moves an active replenished iceberg order to the back of the queue. */
    void rotateReplenished(Order order, long newPrio) {
        queue.removeFirst();
        long moved = Math.min(order.spec.displayQty(), order.hiddenQty);
        order.visibleQty = moved;
        order.hiddenQty -= moved;
        order.prio = newPrio;
        visibleTotal += moved;
        queue.addLast(order);
    }

    /** Returns true when no visible volume remains on this level. */
    boolean isEmpty() {
        return visibleTotal <= 0 || peekActive() == null;
    }
}

/** Price-ordered side of a symbol's limit order book. */
final class BookSide {
    private final TreeMap<Long, PriceLevel> levels;
    private final boolean isBuy;

    /** Creates a buy (descending) or sell (ascending) book side. */
    BookSide(boolean isBuy) {
        this.isBuy = isBuy;
        this.levels = isBuy ? new TreeMap<>(Comparator.reverseOrder()) : new TreeMap<>();
    }

    /** Inserts a resting order at its limit price level. */
    void add(Order order) {
        PriceLevel level = levels.computeIfAbsent(order.price, k -> new PriceLevel());
        level.add(order);
    }

    /** Marks a resting order inactive and deducts its visible volume from its level. */
    void remove(Order order) {
        order.active = false;
        PriceLevel level = levels.get(order.price);
        if (level != null) {
            level.visibleTotal -= order.visibleQty;
            pruneIfEmpty(order.price, level);
        }
    }

    /** Returns the best active order on this side, or null if empty. */
    Order peekBest() {
        while (!levels.isEmpty()) {
            Map.Entry<Long, PriceLevel> entry = levels.firstEntry();
            Order best = entry.getValue().peekActive();
            if (best != null && entry.getValue().visibleTotal > 0) {
                return best;
            }
            levels.remove(entry.getKey());
        }
        return null;
    }

    /** Returns the price level object for the given price, if present. */
    PriceLevel levelAt(long price) {
        return levels.get(price);
    }

    /** Removes the price level if it has no remaining active orders. */
    void pruneLevel(long price) {
        PriceLevel level = levels.get(price);
        if (level != null) {
            pruneIfEmpty(price, level);
        }
    }

    private void pruneIfEmpty(long price, PriceLevel level) {
        if (level.isEmpty()) {
            levels.remove(price);
        }
    }

    /** Checks whether an incoming price crosses a resting price on this side. */
    boolean crosses(OrderType type, long incomingPrice, long restingPrice) {
        if (type == OrderType.MARKET) {
            return true;
        }
        return isBuy ? restingPrice >= incomingPrice : restingPrice <= incomingPrice;
    }

    /** Exposes ordered levels for read-only simulation and L2 snapshots. */
    Iterable<Map.Entry<Long, PriceLevel>> entries() {
        return levels.entrySet();
    }

    /** Formats up to depth visible price levels for the BOOK command. */
    String formatDepth(int depth) {
        if (depth <= 0) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<Long, PriceLevel> entry : levels.entrySet()) {
            long vol = entry.getValue().visibleTotal;
            if (vol <= 0) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append(':').append(vol);
            count++;
            if (count >= depth) {
                break;
            }
        }
        return count == 0 ? "NONE" : sb.toString();
    }
}

/** Per-symbol trade execution statistics. */
final class SymbolStats {
    long trades;
    long totalVol;
    long totalNotional;
    long lastPrice;
    boolean hasTrade;

    /** Records an executed trade. */
    void record(long price, long qty) {
        trades++;
        totalVol += qty;
        totalNotional += qty * price;
        lastPrice = price;
        hasTrade = true;
    }

    /** Formats the STATS output line for a symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String lastStr = hasTrade ? Long.toString(lastPrice) : "NONE";
        return "STATS " + symbol
            + " TRADES " + trades
            + " VOL " + totalVol
            + " NOTIONAL " + totalNotional
            + " LAST " + lastStr
            + " OPEN " + openCount
            + " STOPS " + stopCount;
    }
}

/** Holds both book sides, pending stop orders, and stats for a single symbol. */
final class SymbolBook {
    final String symbol;
    final BookSide bids = new BookSide(true);
    final BookSide asks = new BookSide(false);
    final List<Order> pendingStops = new ArrayList<>();
    final SymbolStats stats = new SymbolStats();
    int openCount;

    /** Creates an empty order book for the given symbol. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the resting side matching the given order side. */
    BookSide sideFor(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite resting side for matching. */
    BookSide oppositeOf(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Adds a resting order to this symbol's book. */
    void addResting(Order order) {
        order.resting = true;
        order.active = true;
        sideFor(order.spec.side()).add(order);
        openCount++;
    }

    /** Removes a resting order from this symbol's book. */
    void removeResting(Order order) {
        order.resting = false;
        sideFor(order.spec.side()).remove(order);
        openCount--;
    }

    /** Extracts and sorts pending stops triggered by the given trade range. */
    List<Order> popTriggeredStops(TradeRange range) {
        List<Order> triggered = new ArrayList<>();
        if (!range.traded() || pendingStops.isEmpty()) {
            return triggered;
        }
        List<Order> remaining = new ArrayList<>();
        for (Order stop : pendingStops) {
            if (isStopTriggered(stop, range)) {
                triggered.add(stop);
            } else {
                remaining.add(stop);
            }
        }
        pendingStops.clear();
        pendingStops.addAll(remaining);
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        return triggered;
    }

    private boolean isStopTriggered(Order stop, TradeRange range) {
        long trigger = stop.spec.stopPrice();
        return stop.spec.side() == Side.BUY
            ? trigger <= range.maxPx()
            : trigger >= range.minPx();
    }
}

/** Formats and buffers all engine output events. */
final class OutputLog {
    private final StringBuilder out = new StringBuilder();
    private long tradeSeq;

    /** Emits a TRADE event line. */
    void trade(String symbol, long buyId, long sellId, long price, long qty) {
        tradeSeq++;
        out.append("TRADE ").append(tradeSeq).append(' ')
            .append(symbol).append(' ')
            .append(buyId).append(' ')
            .append(sellId).append(' ')
            .append(price).append(' ')
            .append(qty).append('\n');
    }

    /** Emits a single-argument event line such as TRIGGERED or MODIFIED. */
    void event(String kind, long orderId) {
        out.append(kind).append(' ').append(orderId).append('\n');
    }

    /** Emits an event line with an order id and reason code. */
    void status(String kind, long orderId, String reason) {
        out.append(kind).append(' ').append(orderId).append(' ').append(reason).append('\n');
    }

    /** Emits a BOOK snapshot line. */
    void book(String symbol, String bids, String asks) {
        out.append("BOOK ").append(symbol)
            .append(" BIDS ").append(bids)
            .append(" ASKS ").append(asks).append('\n');
    }

    /** Emits a pre-formatted line. */
    void raw(String line) {
        out.append(line).append('\n');
    }

    /** Returns the accumulated output text. */
    String content() {
        return out.toString();
    }
}

/** Performs side-effect-free fill-or-kill liquidity simulation. */
final class FokSimulator {
    private FokSimulator() {}

    /** Returns true if the opposite side can completely fill the incoming FOK command. */
    static boolean canFill(SymbolBook book, PlaceCommand cmd) {
        BookSide opp = book.oppositeOf(cmd.spec().side());
        long rem = cmd.qty();
        for (Map.Entry<Long, PriceLevel> entry : opp.entries()) {
            if (!opp.crosses(OrderType.FOK, cmd.price(), entry.getKey())) {
                break;
            }
            long result = simulateLevel(entry.getValue(), cmd.spec(), rem);
            if (result < 0) {
                return false;
            }
            rem = result;
            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    private static long simulateLevel(PriceLevel level, OrderSpec spec, long rem) {
        Deque<SimSlice> simQueue = new ArrayDeque<>();
        for (Order order : level.queue) {
            if (order.active) {
                simQueue.addLast(new SimSlice(order));
            }
        }
        while (rem > 0 && !simQueue.isEmpty()) {
            SimSlice slice = simQueue.removeFirst();
            if (slice.account.equals(spec.account()) && spec.stp() != StpMode.NONE) {
                if (spec.stp() == StpMode.CANCEL_NEWEST) {
                    return -1;
                }
                continue;
            }
            long fill = Math.min(rem, slice.visible);
            rem -= fill;
            slice.visible -= fill;
            if (slice.visible == 0 && slice.hidden > 0) {
                slice.replenish();
                simQueue.addLast(slice);
            }
        }
        return rem;
    }
}

/** Executes price-time matching, fills, remainder resting, and stop cascades. */
final class OrderMatcher {
    private final Map<Long, Order> ordersById;
    private final RiskLedger risk;
    private final OutputLog out;
    private long prioSeq;

    /** Creates a matcher sharing the engine's order index, risk ledger, and output log. */
    OrderMatcher(Map<Long, Order> ordersById, RiskLedger risk, OutputLog out) {
        this.ordersById = ordersById;
        this.risk = risk;
        this.out = out;
    }

    /** Allocates the next monotonic time-priority sequence value. */
    long nextPrio() {
        return ++prioSeq;
    }

    /** Matches an incoming order and runs any triggered stop-limit cascade. */
    void matchAndCascade(SymbolBook book, Order incoming) {
        TradeRange range = executeMatch(book, incoming);
        if (range.traded()) {
            runStopCascade(book, range);
        }
    }

    /** Removes a resting order, releases its risk exposure, and emits CANCELLED. */
    void cancelResting(SymbolBook book, Order order, String reason) {
        book.removeResting(order);
        ordersById.remove(order.spec.orderId());
        risk.release(order.spec.account(), order.notional());
        out.status("CANCELLED", order.spec.orderId(), reason);
    }

    private TradeRange executeMatch(SymbolBook book, Order incoming) {
        BookSide opp = book.oppositeOf(incoming.spec.side());
        TradeRange range = TradeRange.NONE;
        boolean cancelledNewest = false;
        while (incoming.visibleQty > 0) {
            Order best = opp.peekBest();
            if (best == null || !opp.crosses(incoming.spec.type(), incoming.price, best.price)) {
                break;
            }
            if (isSelfTrade(incoming, best)) {
                if (incoming.spec.stp() == StpMode.CANCEL_NEWEST) {
                    out.status("CANCELLED", incoming.spec.orderId(), "STP");
                    cancelledNewest = true;
                    break;
                }
                cancelResting(book, best, "STP");
                continue;
            }
            range = range.include(executeFill(book, incoming, best));
        }
        if (!cancelledNewest && incoming.visibleQty > 0) {
            handleRemainder(book, incoming);
        }
        return range;
    }

    private boolean isSelfTrade(Order incoming, Order resting) {
        return incoming.spec.stp() != StpMode.NONE
            && incoming.spec.account().equals(resting.spec.account());
    }

    private long executeFill(SymbolBook book, Order incoming, Order resting) {
        long fillQty = Math.min(incoming.visibleQty, resting.visibleQty);
        long execPrice = resting.price;
        emitTradeForFill(book.symbol, incoming, resting, execPrice, fillQty);
        book.stats.record(execPrice, fillQty);
        incoming.visibleQty -= fillQty;
        resting.visibleQty -= fillQty;
        risk.release(resting.spec.account(), fillQty * resting.price);
        BookSide opp = book.oppositeOf(incoming.spec.side());
        PriceLevel level = opp.levelAt(execPrice);
        level.visibleTotal -= fillQty;
        if (resting.visibleQty == 0) {
            settleDepleted(book, opp, level, resting);
        }
        return execPrice;
    }

    private void emitTradeForFill(String symbol, Order incoming, Order resting, long price, long qty) {
        boolean incomingBuys = incoming.spec.side() == Side.BUY;
        long buyId = incomingBuys ? incoming.spec.orderId() : resting.spec.orderId();
        long sellId = incomingBuys ? resting.spec.orderId() : incoming.spec.orderId();
        out.trade(symbol, buyId, sellId, price, qty);
    }

    private void settleDepleted(SymbolBook book, BookSide opp, PriceLevel level, Order resting) {
        if (resting.hiddenQty > 0) {
            level.rotateReplenished(resting, nextPrio());
            return;
        }
        level.pollFront();
        opp.pruneLevel(resting.price);
        resting.active = false;
        resting.resting = false;
        book.openCount--;
        ordersById.remove(resting.spec.orderId());
    }

    private void handleRemainder(SymbolBook book, Order incoming) {
        OrderType type = incoming.spec.type();
        if (type == OrderType.LIMIT || type == OrderType.STOP_LIMIT) {
            restOrder(book, incoming, incoming.visibleQty, 0L);
        } else if (type == OrderType.ICEBERG) {
            long vis = Math.min(incoming.spec.displayQty(), incoming.visibleQty);
            restOrder(book, incoming, vis, incoming.visibleQty - vis);
        } else if (type == OrderType.IOC) {
            out.status("CANCELLED", incoming.spec.orderId(), "IOC");
        } else if (type == OrderType.MARKET) {
            out.status("CANCELLED", incoming.spec.orderId(), "MARKET_UNFILLED");
        }
    }

    private void restOrder(SymbolBook book, Order order, long visible, long hidden) {
        order.visibleQty = visible;
        order.hiddenQty = hidden;
        book.addResting(order);
        ordersById.put(order.spec.orderId(), order);
        risk.add(order.spec.account(), order.notional());
    }

    private void runStopCascade(SymbolBook book, TradeRange initialRange) {
        Deque<Order> queue = new ArrayDeque<>(book.popTriggeredStops(initialRange));
        while (!queue.isEmpty()) {
            Order stop = queue.removeFirst();
            if (!stop.active) {
                continue;
            }
            out.event("TRIGGERED", stop.spec.orderId());
            risk.release(stop.spec.account(), stop.notional());
            ordersById.remove(stop.spec.orderId());
            stop.prio = nextPrio();
            TradeRange nextRange = executeMatch(book, stop);
            if (nextRange.traded()) {
                queue.addAll(book.popTriggeredStops(nextRange));
            }
        }
    }
}

/** Coordinates command parsing, validation, lifecycle operations, and queries. */
final class MatchingEngine {
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private final RiskLedger risk = new RiskLedger();
    private final OutputLog out = new OutputLog();
    private final OrderMatcher matcher = new OrderMatcher(ordersById, risk, out);

    /** Parses and executes a single command line. */
    void executeLine(String line) {
        StringTokenizer tok = new StringTokenizer(line);
        String cmd = tok.nextToken();
        switch (cmd) {
            case "RISK" -> risk.setLimit(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "PLACE" -> handlePlace(parsePlace(tok));
            case "CANCEL" -> handleCancel(Long.parseLong(tok.nextToken()));
            case "MODIFY" -> handleModify(
                Long.parseLong(tok.nextToken()),
                Long.parseLong(tok.nextToken()),
                Long.parseLong(tok.nextToken())
            );
            case "BOOK" -> handleBook(tok.nextToken(), Integer.parseInt(tok.nextToken()));
            case "STATS" -> handleStats(tok.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }

    /** Returns the accumulated output text. */
    String getOutput() {
        return out.content();
    }

    private PlaceCommand parsePlace(StringTokenizer tok) {
        long orderId = Long.parseLong(tok.nextToken());
        String account = tok.nextToken();
        String symbol = tok.nextToken();
        Side side = Side.valueOf(tok.nextToken());
        OrderType type = OrderType.valueOf(tok.nextToken());
        long price = Long.parseLong(tok.nextToken());
        long qty = Long.parseLong(tok.nextToken());
        long extra = Long.parseLong(tok.nextToken());
        StpMode stp = StpMode.valueOf(tok.nextToken());
        long display = type == OrderType.ICEBERG ? extra : qty;
        long stopPx = type == OrderType.STOP_LIMIT ? extra : 0L;
        OrderSpec spec = new OrderSpec(orderId, account, symbol, side, type, display, stopPx, stp);
        return new PlaceCommand(spec, price, qty);
    }

    private void handlePlace(PlaceCommand cmd) {
        OrderSpec spec = cmd.spec();
        if (needsRiskCheck(spec.type()) && !risk.hasCapacity(spec.account(), cmd.qty() * cmd.price())) {
            out.status("REJECTED", spec.orderId(), "RISK_LIMIT");
            return;
        }
        SymbolBook book = books.computeIfAbsent(spec.symbol(), SymbolBook::new);
        if (spec.type() == OrderType.STOP_LIMIT) {
            Order stop = new Order(spec, cmd.price(), cmd.qty(), 0L, matcher.nextPrio());
            book.pendingStops.add(stop);
            ordersById.put(spec.orderId(), stop);
            risk.add(spec.account(), cmd.qty() * cmd.price());
            return;
        }
        if (spec.type() == OrderType.FOK && !FokSimulator.canFill(book, cmd)) {
            out.status("REJECTED", spec.orderId(), "FOK_UNFILLABLE");
            return;
        }
        Order incoming = new Order(spec, cmd.price(), cmd.qty(), 0L, matcher.nextPrio());
        matcher.matchAndCascade(book, incoming);
    }

    private boolean needsRiskCheck(OrderType type) {
        return type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT;
    }

    private void handleCancel(long orderId) {
        Order order = ordersById.get(orderId);
        if (order == null || !order.active) {
            out.status("ERR", orderId, "NOT_FOUND");
            return;
        }
        SymbolBook book = books.get(order.spec.symbol());
        if (order.resting) {
            matcher.cancelResting(book, order, "USER");
            return;
        }
        order.active = false;
        book.pendingStops.remove(order);
        ordersById.remove(orderId);
        risk.release(order.spec.account(), order.notional());
        out.status("CANCELLED", orderId, "USER");
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        Order order = ordersById.get(orderId);
        if (order == null || !order.active || !order.resting) {
            out.status("ERR", orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldNotional = order.notional();
        long newNotional = newQty * newPrice;
        if (!risk.hasCapacity(order.spec.account(), newNotional - oldNotional)) {
            out.status("REJECTED", orderId, "RISK_LIMIT");
            return;
        }
        out.event("MODIFIED", orderId);
        risk.release(order.spec.account(), oldNotional);
        SymbolBook book = books.get(order.spec.symbol());
        if (newPrice == order.price && newQty <= order.totalQty()) {
            modifyInPlace(book, order, newQty);
            risk.add(order.spec.account(), newNotional);
            return;
        }
        book.removeResting(order);
        ordersById.remove(orderId);
        Order replacement = new Order(order.spec, newPrice, newQty, 0L, matcher.nextPrio());
        matcher.matchAndCascade(book, replacement);
    }

    private void modifyInPlace(SymbolBook book, Order order, long newQty) {
        long oldVis = order.visibleQty;
        long newVis = order.spec.type() == OrderType.ICEBERG ? Math.min(oldVis, newQty) : newQty;
        order.visibleQty = newVis;
        order.hiddenQty = newQty - newVis;
        PriceLevel level = book.sideFor(order.spec.side()).levelAt(order.price);
        level.visibleTotal -= (oldVis - newVis);
    }

    private void handleBook(String symbol, int depth) {
        SymbolBook book = books.get(symbol);
        String bids = book == null ? "NONE" : book.bids.formatDepth(depth);
        String asks = book == null ? "NONE" : book.asks.formatDepth(depth);
        out.book(symbol, bids, asks);
    }

    private void handleStats(String symbol) {
        SymbolBook book = books.get(symbol);
        if (book == null) {
            out.raw("STATS " + symbol + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        out.raw(book.stats.format(symbol, book.openCount, book.pendingStops.size()));
    }
}
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2631.1 ms | **Stress Time:** 590.6 ms
- **Single-File Compliant:** True

```java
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
```

## Model: `gemini-helium-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2316.2 ms | **Stress Time:** 579.0 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3244.2 ms | **Stress Time:** 580.2 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringTokenizer;
import java.util.TreeMap;

/** Entry point for the Aegis Limit Order Book and Continuous Clearing Engine. */
public class Solution {
    /** Reads commands from stdin, runs the matching engine, and flushes stdout. */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(System.out));
        EventWriter events = new EventWriter(writer);
        MatchingEngine engine = new MatchingEngine(events);
        CommandProcessor processor = new CommandProcessor(engine);
        processor.run(reader);
        events.flush();
    }
}

/** Order side in the limit order book. */
enum Side {
    BUY,
    SELL;

    /** Returns the opposite side for matching lookups. */
    Side opposite() {
        return this == BUY ? SELL : BUY;
    }
}

/** Supported order execution types. */
enum OrderType {
    LIMIT,
    MARKET,
    IOC,
    FOK,
    ICEBERG,
    STOP_LIMIT;

    /** Returns true when this order type participates in open-notional risk checks. */
    boolean requiresRiskCheck() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }

    /** Returns true when unfilled remainder rests on the book after matching. */
    boolean restsRemainder() {
        return this == LIMIT || this == ICEBERG;
    }

    /** Returns the resting order type corresponding to this execution type. */
    OrderType toRestingType() {
        return this == ICEBERG ? ICEBERG : LIMIT;
    }
}

/** Self-trade prevention policy. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Lifecycle status of a tracked order. */
enum OrderStatus {
    INCOMING,
    RESTING,
    PENDING_STOP,
    CLOSED
}

/** Parsed parameters for a PLACE command. */
record PlaceRequest(
    long orderId,
    String account,
    String symbol,
    Side side,
    OrderType type,
    long price,
    long qty,
    long extra,
    StpMode stp
) {}

/** Immutable contract terms for a tracked order. */
record OrderTerms(
    long orderId,
    String account,
    String symbol,
    Side side,
    OrderType restingType,
    long displayQty,
    long stopPrice,
    StpMode stp
) {
    /** Builds immutable order terms from a placement request. */
    static OrderTerms from(PlaceRequest req) {
        OrderType resting = req.type().toRestingType();
        long display = resting == OrderType.ICEBERG ? req.extra() : 0L;
        long stop = req.type() == OrderType.STOP_LIMIT ? req.extra() : 0L;
        return new OrderTerms(
            req.orderId(),
            req.account(),
            req.symbol(),
            req.side(),
            resting,
            display,
            stop,
            req.stp()
        );
    }
}

/** Tracks trade price bounds for a single matching pass. */
final class MatchOutcome {
    private boolean traded;
    private long minPrice = Long.MAX_VALUE;
    private long maxPrice = Long.MIN_VALUE;
    private boolean cancelledNewest;

    /** Records an executed trade price into this pass's min/max range. */
    void recordTrade(long price) {
        this.traded = true;
        this.minPrice = Math.min(this.minPrice, price);
        this.maxPrice = Math.max(this.maxPrice, price);
    }

    /** Marks that matching stopped due to STP CANCEL_NEWEST. */
    void markCancelledNewest() {
        this.cancelledNewest = true;
    }

    /** Returns whether at least one trade executed during matching. */
    boolean hasTrades() {
        return this.traded;
    }

    /** Returns the minimum executed trade price, if any trade occurred. */
    long minPrice() {
        return this.minPrice;
    }

    /** Returns the maximum executed trade price, if any trade occurred. */
    long maxPrice() {
        return this.maxPrice;
    }

    /** Returns whether the incoming order was terminated by STP CANCEL_NEWEST. */
    boolean wasCancelledNewest() {
        return this.cancelledNewest;
    }
}

/** Represents a live order tracked by the matching engine. */
final class Order {
    final OrderTerms terms;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    OrderStatus status = OrderStatus.INCOMING;

    /** Creates a new order from a parsed placement request. */
    Order(PlaceRequest req) {
        this.terms = OrderTerms.from(req);
        this.price = req.price();
        this.visibleQty = req.qty();
    }

    /** Returns total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return this.visibleQty + this.hiddenQty;
    }

    /** Returns total remaining notional at the order's limit price. */
    long totalNotional() {
        return totalQty() * this.price;
    }

    /** Prepares visible and hidden quantities for resting on the book. */
    void splitForResting(long remainingQty) {
        if (this.terms.restingType() == OrderType.ICEBERG) {
            this.visibleQty = Math.min(this.terms.displayQty(), remainingQty);
            this.hiddenQty = remainingQty - this.visibleQty;
        } else {
            this.visibleQty = remainingQty;
            this.hiddenQty = 0L;
        }
    }

    /** Replenishes visible slice from hidden reserve; returns true if replenished. */
    boolean replenish() {
        if (this.hiddenQty <= 0L) {
            return false;
        }
        long slice = Math.min(this.terms.displayQty(), this.hiddenQty);
        this.visibleQty = slice;
        this.hiddenQty -= slice;
        return true;
    }

    /** Shrinks an order in place while preserving its time priority. */
    long shrinkInPlace(long newTotalQty) {
        long oldVisible = this.visibleQty;
        if (this.terms.restingType() == OrderType.ICEBERG) {
            this.visibleQty = Math.min(oldVisible, newTotalQty);
            this.hiddenQty = newTotalQty - this.visibleQty;
        } else {
            this.visibleQty = newTotalQty;
            this.hiddenQty = 0L;
        }
        return this.visibleQty - oldVisible;
    }
}

/** FIFO queue and aggregate visible liquidity at a single price level. */
final class PriceLevel {
    final long price;
    private long visibleQty;
    private final LinkedHashMap<Long, Order> queue = new LinkedHashMap<>();

    /** Creates an empty price level at the given price. */
    PriceLevel(long price) {
        this.price = price;
    }

    /** Appends an order to the back of this level's FIFO queue. */
    void addLast(Order order) {
        this.queue.putLast(order.terms.orderId(), order);
        this.visibleQty += order.visibleQty;
    }

    /** Removes an order from this level in O(1) time. */
    void remove(Order order) {
        if (this.queue.remove(order.terms.orderId()) != null) {
            this.visibleQty -= order.visibleQty;
        }
    }

    /** Returns the highest-priority resting order at this price. */
    Order peekFirst() {
        var entry = this.queue.firstEntry();
        return entry == null ? null : entry.getValue();
    }

    /** Returns all orders in FIFO priority order. */
    Iterable<Order> orders() {
        return this.queue.values();
    }

    /** Adjusts the cached visible quantity after an in-place fill or shrink. */
    void adjustVisible(long delta) {
        this.visibleQty += delta;
    }

    /** Returns the total visible quantity resting at this price level. */
    long visibleQty() {
        return this.visibleQty;
    }

    /** Returns true when no resting orders remain at this price. */
    boolean isEmpty() {
        return this.queue.isEmpty();
    }
}

/** Ordered price levels for one side (bids or asks) of an order book. */
final class BookSide {
    private final TreeMap<Long, PriceLevel> levels;
    private int openCount;

    /** Creates a book side with the specified price ordering. */
    BookSide(boolean descending) {
        this.levels = descending ? new TreeMap<>(Collections.reverseOrder()) : new TreeMap<>();
    }

    /** Adds a resting order to the back of its price level queue. */
    void addResting(Order order) {
        PriceLevel level = this.levels.computeIfAbsent(order.price, PriceLevel::new);
        level.addLast(order);
        order.status = OrderStatus.RESTING;
        this.openCount++;
    }

    /** Removes an active resting order from its price level. */
    void removeResting(Order order) {
        PriceLevel level = this.levels.get(order.price);
        if (level == null) {
            return;
        }
        level.remove(order);
        if (level.isEmpty()) {
            this.levels.remove(order.price);
        }
        order.status = OrderStatus.CLOSED;
        this.openCount--;
    }

    /** Moves an order to the back of its price level after iceberg replenishment. */
    void rotateToBack(Order order) {
        PriceLevel level = this.levels.get(order.price);
        if (level != null) {
            level.remove(order);
            level.addLast(order);
        }
    }

    /** Adjusts the cached visible quantity at an order's price level. */
    void adjustLevelVisible(long price, long delta) {
        PriceLevel level = this.levels.get(price);
        if (level != null) {
            level.adjustVisible(delta);
        }
    }

    /** Returns the best price level on this side, or null if empty. */
    PriceLevel bestLevel() {
        var entry = this.levels.firstEntry();
        return entry == null ? null : entry.getValue();
    }

    /** Returns all price levels ordered from best to worst. */
    Iterable<PriceLevel> orderedLevels() {
        return this.levels.values();
    }

    /** Returns the count of resting orders on this side. */
    int openCount() {
        return this.openCount;
    }

    /** Formats up to depth visible price levels as price:qty pairs. */
    String format(int depth) {
        if (depth <= 0 || this.levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (PriceLevel level : this.levels.values()) {
            if (count >= depth) {
                break;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.visibleQty());
            count++;
        }
        return sb.toString();
    }
}

/** Per-account open-notional accounting and limit enforcement. */
final class RiskLedger {
    private final Map<String, Long> limits = new HashMap<>();
    private final Map<String, Long> openNotionals = new HashMap<>();

    /** Sets or updates an account's maximum open-notional limit. */
    void setLimit(String account, long maxNotional) {
        this.limits.put(account, maxNotional);
    }

    /** Checks whether adding additional notional stays within the account limit. */
    boolean canAdd(String account, long additionalNotional) {
        return canReplace(account, 0L, additionalNotional);
    }

    /** Checks whether replacing oldNotional with newNotional stays within limit. */
    boolean canReplace(String account, long oldNotional, long newNotional) {
        Long limit = this.limits.get(account);
        if (limit == null) {
            return true;
        }
        long base = this.openNotionals.getOrDefault(account, 0L) - oldNotional;
        return base <= limit && newNotional <= limit - base;
    }

    /** Adds notional exposure to an account. */
    void add(String account, long notional) {
        if (notional != 0L) {
            this.openNotionals.merge(account, notional, Long::sum);
        }
    }

    /** Releases notional exposure from an account. */
    void release(String account, long notional) {
        if (notional != 0L) {
            long updated = this.openNotionals.getOrDefault(account, 0L) - notional;
            this.openNotionals.put(account, updated);
        }
    }
}

/** Indexed storage for pending STOP_LIMIT orders on a single symbol. */
final class StopTriggerIndex {
    private final TreeMap<Long, Set<Order>> buyStops = new TreeMap<>();
    private final TreeMap<Long, Set<Order>> sellStops = new TreeMap<>();
    private int pendingCount;

    /** Registers a pending STOP_LIMIT order indexed by its stop price. */
    void add(Order order) {
        TreeMap<Long, Set<Order>> map = order.terms.side() == Side.BUY ? this.buyStops : this.sellStops;
        map.computeIfAbsent(order.terms.stopPrice(), k -> new LinkedHashSet<>()).add(order);
        order.status = OrderStatus.PENDING_STOP;
        this.pendingCount++;
    }

    /** Removes a pending STOP_LIMIT order from the index. */
    void remove(Order order) {
        TreeMap<Long, Set<Order>> map = order.terms.side() == Side.BUY ? this.buyStops : this.sellStops;
        Set<Order> bucket = map.get(order.terms.stopPrice());
        if (bucket != null && bucket.remove(order)) {
            this.pendingCount--;
            order.status = OrderStatus.CLOSED;
            if (bucket.isEmpty()) {
                map.remove(order.terms.stopPrice());
            }
        }
    }

    /** Removes and returns all triggered stops sorted by original submission prio. */
    List<Order> drainTriggered(long minTradePrice, long maxTradePrice) {
        List<Order> triggered = new ArrayList<>();
        drainRange(this.buyStops.headMap(maxTradePrice, true), triggered);
        drainRange(this.sellStops.tailMap(minTradePrice, true), triggered);
        if (triggered.size() > 1) {
            triggered.sort(Comparator.comparingLong(o -> o.prio));
        }
        this.pendingCount -= triggered.size();
        return triggered;
    }

    /** Returns the number of currently pending stop orders. */
    int count() {
        return this.pendingCount;
    }

    private static void drainRange(Map<Long, Set<Order>> range, List<Order> out) {
        var it = range.entrySet().iterator();
        while (it.hasNext()) {
            out.addAll(it.next().getValue());
            it.remove();
        }
    }
}

/** Per-symbol trade statistics accumulator. */
final class SymbolStats {
    private long tradeCount;
    private long totalVol;
    private long totalNotional;
    private long lastPrice;
    private boolean hasTrade;

    /** Records an executed trade's price and quantity. */
    void recordTrade(long price, long qty) {
        this.tradeCount++;
        this.totalVol += qty;
        this.totalNotional += qty * price;
        this.lastPrice = price;
        this.hasTrade = true;
    }

    /** Formats the STATS output line for a symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String last = this.hasTrade ? Long.toString(this.lastPrice) : "NONE";
        return "STATS " + symbol
            + " TRADES " + this.tradeCount
            + " VOL " + this.totalVol
            + " NOTIONAL " + this.totalNotional
            + " LAST " + last
            + " OPEN " + openCount
            + " STOPS " + stopCount;
    }
}

/** Maintains bids, asks, pending stops, and trade statistics for one symbol. */
final class OrderBook {
    final String symbol;
    final BookSide bids = new BookSide(true);
    final BookSide asks = new BookSide(false);
    final StopTriggerIndex stops = new StopTriggerIndex();
    final SymbolStats stats = new SymbolStats();

    /** Creates an empty order book for the specified symbol. */
    OrderBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the ordered book side for BUY or SELL. */
    BookSide side(Side side) {
        return side == Side.BUY ? this.bids : this.asks;
    }

    /** Returns true if a resting price crosses an incoming order's limit price. */
    static boolean crosses(Side incomingSide, long incomingPrice, long restingPrice) {
        return incomingSide == Side.BUY
            ? restingPrice <= incomingPrice
            : restingPrice >= incomingPrice;
    }

    /** Formats the aggregated visible L2 book snapshot up to depth levels. */
    String formatBook(int depth) {
        return "BOOK " + this.symbol
            + " BIDS " + this.bids.format(depth)
            + " ASKS " + this.asks.format(depth);
    }

    /** Formats the STATS line for this symbol. */
    String formatStats() {
        int openCount = this.bids.openCount() + this.asks.openCount();
        return this.stats.format(this.symbol, openCount, this.stops.count());
    }
}

/** Side-effect-free simulator for Fill-or-Kill atomicity checks. */
final class FokSimulator {
    private record SimSlice(String account, long displayQty, long visible, long hidden) {}

    private FokSimulator() {}

    /** Returns true if an incoming FOK order can be completely filled without mutation. */
    static boolean canFillFully(OrderBook book, PlaceRequest req) {
        long remaining = req.qty();
        for (PriceLevel level : book.side(req.side().opposite()).orderedLevels()) {
            if (!OrderBook.crosses(req.side(), req.price(), level.price)) {
                break;
            }
            remaining = simulateLevel(level, req, remaining);
            if (remaining <= 0L) {
                return remaining == 0L;
            }
        }
        return false;
    }

    private static long simulateLevel(PriceLevel level, PlaceRequest req, long remaining) {
        Deque<SimSlice> queue = snapshotLevel(level);
        while (remaining > 0L && !queue.isEmpty()) {
            SimSlice cur = queue.pollFirst();
            if (cur.account().equals(req.account()) && req.stp() != StpMode.NONE) {
                if (req.stp() == StpMode.CANCEL_NEWEST) {
                    return Long.MIN_VALUE;
                }
                continue;
            }
            long fill = Math.min(remaining, cur.visible());
            remaining -= fill;
            enqueueRemainder(queue, cur, cur.visible() - fill);
        }
        return remaining;
    }

    private static Deque<SimSlice> snapshotLevel(PriceLevel level) {
        Deque<SimSlice> queue = new ArrayDeque<>();
        for (Order cur : level.orders()) {
            queue.addLast(new SimSlice(
                cur.terms.account(), cur.terms.displayQty(), cur.visibleQty, cur.hiddenQty
            ));
        }
        return queue;
    }

    private static void enqueueRemainder(Deque<SimSlice> queue, SimSlice cur, long visLeft) {
        if (visLeft > 0L) {
            queue.addFirst(new SimSlice(cur.account(), cur.displayQty(), visLeft, cur.hidden()));
        } else if (cur.hidden() > 0L) {
            long slice = Math.min(cur.displayQty(), cur.hidden());
            queue.addLast(new SimSlice(cur.account(), cur.displayQty(), slice, cur.hidden() - slice));
        }
    }
}

/** Buffered event writer producing exact protocol output lines. */
final class EventWriter {
    private final BufferedWriter out;

    /** Creates an event writer targeting the given buffered writer. */
    EventWriter(BufferedWriter out) {
        this.out = out;
    }

    /** Writes a raw output line followed by a newline. */
    void line(String text) throws IOException {
        this.out.write(text);
        this.out.newLine();
    }

    /** Writes a REJECTED event line. */
    void rejected(long orderId, String reason) throws IOException {
        line("REJECTED " + orderId + " " + reason);
    }

    /** Writes a CANCELLED event line. */
    void cancelled(long orderId, String reason) throws IOException {
        line("CANCELLED " + orderId + " " + reason);
    }

    /** Writes a TRADE event line. */
    void trade(long seq, Order incoming, Order resting, long fillQty) throws IOException {
        long buyId = incoming.terms.side() == Side.BUY ? incoming.terms.orderId() : resting.terms.orderId();
        long sellId = incoming.terms.side() == Side.SELL ? incoming.terms.orderId() : resting.terms.orderId();
        line("TRADE " + seq + " " + resting.terms.symbol() + " "
            + buyId + " " + sellId + " " + resting.price + " " + fillQty);
    }

    /** Flushes any buffered output to the underlying stream. */
    void flush() throws IOException {
        this.out.flush();
    }
}

/** Executes price-time matching, STP handling, iceberg replenishment, and stop cascades. */
final class OrderMatcher {
    private final Map<Long, Order> ordersById;
    private final RiskLedger risk;
    private final EventWriter events;
    private long tradeSeq;
    private long prioSeq;

    /** Creates a matcher sharing the engine's order index, risk ledger, and event writer. */
    OrderMatcher(Map<Long, Order> ordersById, RiskLedger risk, EventWriter events) {
        this.ordersById = ordersById;
        this.risk = risk;
        this.events = events;
    }

    /** Assigns and returns the next global monotonic priority token. */
    long nextPrio() {
        return ++this.prioSeq;
    }

    /** Executes an incoming or re-entered order and cascades triggered stops. */
    void executeEntry(OrderBook book, Order order, OrderType execType) throws IOException {
        order.prio = nextPrio();
        MatchOutcome outcome = matchOrder(book, order, execType == OrderType.MARKET);
        handleRemainder(book, order, execType, outcome.wasCancelledNewest());
        if (outcome.hasTrades()) {
            triggerCascade(book, outcome.minPrice(), outcome.maxPrice());
        }
    }

    /** Releases notional and removes an active resting order or pending stop. */
    void removeActive(OrderBook book, Order order) {
        this.risk.release(order.terms.account(), order.totalNotional());
        if (order.status == OrderStatus.RESTING) {
            book.side(order.terms.side()).removeResting(order);
        } else {
            book.stops.remove(order);
        }
        this.ordersById.remove(order.terms.orderId());
    }

    private MatchOutcome matchOrder(OrderBook book, Order incoming, boolean isMarket)
        throws IOException {
        MatchOutcome outcome = new MatchOutcome();
        BookSide oppSide = book.side(incoming.terms.side().opposite());
        while (incoming.visibleQty > 0L) {
            PriceLevel best = oppSide.bestLevel();
            if (best == null || (!isMarket && !OrderBook.crosses(incoming.terms.side(), incoming.price, best.price))) {
                break;
            }
            if (processTop(book, incoming, best.peekFirst(), outcome)) {
                break;
            }
        }
        return outcome;
    }

    private boolean processTop(OrderBook book, Order incoming, Order resting, MatchOutcome outcome)
        throws IOException {
        if (incoming.terms.account().equals(resting.terms.account())
            && incoming.terms.stp() != StpMode.NONE) {
            return applyStp(book, incoming, resting, outcome);
        }
        executeFill(book, incoming, resting, outcome);
        return false;
    }

    private boolean applyStp(OrderBook book, Order incoming, Order resting, MatchOutcome outcome)
        throws IOException {
        if (incoming.terms.stp() == StpMode.CANCEL_NEWEST) {
            this.events.cancelled(incoming.terms.orderId(), "STP");
            incoming.visibleQty = 0L;
            incoming.status = OrderStatus.CLOSED;
            outcome.markCancelledNewest();
            return true;
        }
        removeActive(book, resting);
        this.events.cancelled(resting.terms.orderId(), "STP");
        return false;
    }

    private void executeFill(OrderBook book, Order incoming, Order resting, MatchOutcome outcome)
        throws IOException {
        long fillQty = Math.min(incoming.visibleQty, resting.visibleQty);
        long execPrice = resting.price;
        this.tradeSeq++;
        this.events.trade(this.tradeSeq, incoming, resting, fillQty);
        book.stats.recordTrade(execPrice, fillQty);
        outcome.recordTrade(execPrice);

        incoming.visibleQty -= fillQty;
        resting.visibleQty -= fillQty;
        book.side(resting.terms.side()).adjustLevelVisible(execPrice, -fillQty);
        this.risk.release(resting.terms.account(), fillQty * execPrice);

        if (resting.visibleQty == 0L) {
            handleExhaustedResting(book, resting);
        }
    }

    private void handleExhaustedResting(OrderBook book, Order resting) {
        BookSide restingSide = book.side(resting.terms.side());
        if (resting.hiddenQty > 0L) {
            restingSide.rotateToBack(resting);
            resting.replenish();
            restingSide.adjustLevelVisible(resting.price, resting.visibleQty);
            resting.prio = nextPrio();
            return;
        }
        restingSide.removeResting(resting);
        this.ordersById.remove(resting.terms.orderId());
    }

    private void handleRemainder(OrderBook book, Order order, OrderType execType, boolean stpCancelled)
        throws IOException {
        if (order.visibleQty <= 0L || stpCancelled) {
            order.status = OrderStatus.CLOSED;
            this.ordersById.remove(order.terms.orderId());
            return;
        }
        if (execType.restsRemainder()) {
            order.splitForResting(order.visibleQty);
            book.side(order.terms.side()).addResting(order);
            this.risk.add(order.terms.account(), order.totalNotional());
            return;
        }
        order.status = OrderStatus.CLOSED;
        this.ordersById.remove(order.terms.orderId());
        String reason = execType == OrderType.IOC ? "IOC" : "MARKET_UNFILLED";
        this.events.cancelled(order.terms.orderId(), reason);
    }

    private void triggerCascade(OrderBook book, long initialMinPx, long initialMaxPx)
        throws IOException {
        Deque<Order> queue = new ArrayDeque<>(book.stops.drainTriggered(initialMinPx, initialMaxPx));
        while (!queue.isEmpty()) {
            Order stop = queue.pollFirst();
            this.events.line("TRIGGERED " + stop.terms.orderId());
            this.risk.release(stop.terms.account(), stop.totalNotional());
            stop.prio = nextPrio();
            MatchOutcome outcome = matchOrder(book, stop, false);
            handleRemainder(book, stop, OrderType.LIMIT, outcome.wasCancelledNewest());
            if (outcome.hasTrades()) {
                queue.addAll(book.stops.drainTriggered(outcome.minPrice(), outcome.maxPrice()));
            }
        }
    }
}

/** Facade coordinating multi-symbol books, risk checks, and command handlers. */
final class MatchingEngine {
    private final Map<String, OrderBook> books = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private final RiskLedger risk = new RiskLedger();
    private final EventWriter events;
    private final OrderMatcher matcher;

    /** Creates a matching engine writing protocol events to the given writer. */
    MatchingEngine(EventWriter events) {
        this.events = events;
        this.matcher = new OrderMatcher(this.ordersById, this.risk, events);
    }

    /** Sets or updates an account's open-notional risk cap. */
    void applyRisk(String account, long maxNotional) {
        this.risk.setLimit(account, maxNotional);
    }

    /** Executes a PLACE command according to risk, stop, FOK, and matching rules. */
    void place(PlaceRequest req) throws IOException {
        if (req.type().requiresRiskCheck() && !this.risk.canAdd(req.account(), req.qty() * req.price())) {
            this.events.rejected(req.orderId(), "RISK_LIMIT");
            return;
        }
        OrderBook book = bookFor(req.symbol());
        if (req.type() == OrderType.STOP_LIMIT) {
            submitStopLimit(book, req);
            return;
        }
        if (req.type() == OrderType.FOK && !FokSimulator.canFillFully(book, req)) {
            this.events.rejected(req.orderId(), "FOK_UNFILLABLE");
            return;
        }
        Order order = new Order(req);
        this.ordersById.put(order.terms.orderId(), order);
        this.matcher.executeEntry(book, order, req.type());
    }

    /** Cancels an active resting order or pending STOP_LIMIT order. */
    void cancel(long orderId) throws IOException {
        Order order = this.ordersById.get(orderId);
        if (order == null || !isCancellable(order)) {
            this.events.line("ERR " + orderId + " NOT_FOUND");
            return;
        }
        this.matcher.removeActive(bookFor(order.terms.symbol()), order);
        this.events.cancelled(orderId, "USER");
    }

    /** Modifies an active resting LIMIT or ICEBERG order's price and quantity. */
    void modify(long orderId, long newPrice, long newQty) throws IOException {
        Order order = this.ordersById.get(orderId);
        if (order == null || order.status != OrderStatus.RESTING) {
            this.events.line("ERR " + orderId + " NOT_MODIFIABLE");
            return;
        }
        long oldNotional = order.totalNotional();
        long newNotional = newQty * newPrice;
        if (!this.risk.canReplace(order.terms.account(), oldNotional, newNotional)) {
            this.events.rejected(orderId, "RISK_LIMIT");
            return;
        }
        this.events.line("MODIFIED " + orderId);
        this.risk.release(order.terms.account(), oldNotional);
        applyModification(order, newPrice, newQty, newNotional);
    }

    /** Emits the aggregated visible L2 book snapshot for a symbol. */
    void queryBook(String symbol, int depth) throws IOException {
        OrderBook book = this.books.getOrDefault(symbol, new OrderBook(symbol));
        this.events.line(book.formatBook(depth));
    }

    /** Emits cumulative trade and order count statistics for a symbol. */
    void queryStats(String symbol) throws IOException {
        OrderBook book = this.books.getOrDefault(symbol, new OrderBook(symbol));
        this.events.line(book.formatStats());
    }

    private void submitStopLimit(OrderBook book, PlaceRequest req) {
        Order stop = new Order(req);
        stop.prio = this.matcher.nextPrio();
        book.stops.add(stop);
        this.risk.add(stop.terms.account(), stop.totalNotional());
        this.ordersById.put(stop.terms.orderId(), stop);
    }

    private void applyModification(Order order, long newPrice, long newQty, long newNotional)
        throws IOException {
        OrderBook book = bookFor(order.terms.symbol());
        if (newPrice == order.price && newQty <= order.totalQty()) {
            long visDelta = order.shrinkInPlace(newQty);
            book.side(order.terms.side()).adjustLevelVisible(order.price, visDelta);
            this.risk.add(order.terms.account(), newNotional);
            return;
        }
        book.side(order.terms.side()).removeResting(order);
        order.price = newPrice;
        order.visibleQty = newQty;
        order.hiddenQty = 0L;
        this.matcher.executeEntry(book, order, order.terms.restingType());
    }

    private static boolean isCancellable(Order order) {
        return order.status == OrderStatus.RESTING || order.status == OrderStatus.PENDING_STOP;
    }

    private OrderBook bookFor(String symbol) {
        return this.books.computeIfAbsent(symbol, OrderBook::new);
    }
}

/** Parses whitespace-delimited stdin commands and dispatches to MatchingEngine. */
final class CommandProcessor {
    private final MatchingEngine engine;

    /** Creates a command processor backed by the given matching engine. */
    CommandProcessor(MatchingEngine engine) {
        this.engine = engine;
    }

    /** Processes all commands from reader until END or EOF. */
    void run(BufferedReader reader) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if ("END".equals(cmd)) {
                return;
            }
            dispatch(cmd, st);
        }
    }

    private void dispatch(String cmd, StringTokenizer st) throws IOException {
        switch (cmd) {
            case "RISK" -> this.engine.applyRisk(st.nextToken(), nextLong(st));
            case "PLACE" -> this.engine.place(parsePlace(st));
            case "CANCEL" -> this.engine.cancel(nextLong(st));
            case "MODIFY" -> this.engine.modify(nextLong(st), nextLong(st), nextLong(st));
            case "BOOK" -> this.engine.queryBook(st.nextToken(), (int) nextLong(st));
            case "STATS" -> this.engine.queryStats(st.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }

    private static PlaceRequest parsePlace(StringTokenizer st) {
        long orderId = nextLong(st);
        String account = st.nextToken();
        String symbol = st.nextToken();
        Side side = Side.valueOf(st.nextToken());
        OrderType type = OrderType.valueOf(st.nextToken());
        long price = nextLong(st);
        long qty = nextLong(st);
        long extra = nextLong(st);
        StpMode stp = StpMode.valueOf(st.nextToken());
        return new PlaceRequest(orderId, account, symbol, side, type, price, qty, extra, stp);
    }

    private static long nextLong(StringTokenizer st) {
        return Long.parseLong(st.nextToken());
    }
}
```

## Model: `gemini-hydrogen-low`

### Candidate Alpha
- **Black-Box Tests:** 11/12 passed
- **Total Time:** 3040.7 ms | **Stress Time:** 621.8 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Entry point for the Aegis Limit Order Book and Continuous Clearing Engine.
 */
public class Solution {

    /**
     * Reads commands from standard input until END or EOF and writes outputs to standard output.
     *
     * @param args command-line arguments (unused)
     * @throws IOException if reading from standard input fails
     */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        MatchingEngine engine = new MatchingEngine();
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("END".equals(trimmed)) {
                break;
            }
            engine.executeLine(trimmed);
        }
        System.out.print(engine.output());
    }
}

/** Order side. */
enum Side {
    BUY,
    SELL
}

/** Supported order types. */
enum OrderType {
    LIMIT,
    MARKET,
    IOC,
    FOK,
    ICEBERG,
    STOP_LIMIT
}

/** Self-trade prevention mode. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Immutable order identity and static attributes. */
record OrderSpec(
        long id,
        String account,
        String symbol,
        Side side,
        StpMode stp,
        long displayQty,
        long stopPrice) {
}

/** Parsed PLACE command parameters. */
record PlaceRequest(
        OrderSpec spec,
        OrderType type,
        long price,
        long qty) {

    /** Parses a PLACE command token array into a PlaceRequest. */
    static PlaceRequest parse(String[] parts) {
        OrderType type = OrderType.valueOf(parts[5]);
        long extra = Long.parseLong(parts[8]);
        long display = type == OrderType.ICEBERG ? extra : 0L;
        long stopPrice = type == OrderType.STOP_LIMIT ? extra : 0L;
        OrderSpec spec = new OrderSpec(
                Long.parseLong(parts[1]),
                parts[2],
                parts[3],
                Side.valueOf(parts[4]),
                StpMode.valueOf(parts[9]),
                display,
                stopPrice);
        return new PlaceRequest(spec, type, Long.parseLong(parts[6]), Long.parseLong(parts[7]));
    }
}

/** Mutable representation of an order in the matching engine. */
final class Order {
    final OrderSpec spec;
    OrderType type;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean pendingStop;

    /** Creates a new order. */
    Order(OrderSpec spec, OrderType type, long price, long qty, long prio) {
        this.spec = spec;
        this.type = type;
        this.price = price;
        this.visibleQty = qty;
        this.prio = prio;
    }

    /** Returns total remaining quantity (visible + hidden). */
    long totalRemaining() {
        return visibleQty + hiddenQty;
    }
}

/** FIFO queue of resting orders at a single price level. */
final class PriceLevel {
    final LinkedHashMap<Long, Order> orders = new LinkedHashMap<>();
    long totalVisibleQty;

    /** Adds an order to the back of this price level. */
    void addLast(Order order) {
        orders.put(order.spec.id(), order);
        totalVisibleQty += order.visibleQty;
    }

    /** Removes an order from this price level. */
    void remove(Order order) {
        if (orders.remove(order.spec.id()) != null) {
            totalVisibleQty -= order.visibleQty;
        }
    }

    /** Returns the front-most order in FIFO order, or null if empty. */
    Order peekFirst() {
        Iterator<Order> it = orders.values().iterator();
        return it.hasNext() ? it.next() : null;
    }

    /** Returns true if no orders remain at this price level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** Tracks open-notional exposure and optional risk cap for an account. */
final class AccountState {
    boolean hasCap;
    long maxNotional;
    long openNotional;

    /** Sets or updates the maximum open-notional cap. */
    void setCap(long cap) {
        hasCap = true;
        maxNotional = cap;
    }

    /** Returns true if adding deltaNotional would exceed the configured cap. */
    boolean wouldExceed(long deltaNotional) {
        return hasCap && (openNotional + deltaNotional > maxNotional);
    }

    /** Adjusts open notional by delta (positive or negative). */
    void addNotional(long delta) {
        openNotional += delta;
    }
}

/** Per-symbol trade statistics. */
final class SymbolStats {
    long tradeCount;
    long totalVol;
    long totalNotional;
    long lastTradePrice = -1L;

    /** Records a trade in symbol statistics. */
    void recordTrade(long qty, long price) {
        tradeCount++;
        totalVol += qty;
        totalNotional += qty * price;
        lastTradePrice = price;
    }

    /** Formats the STATS line for this symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String lastStr = lastTradePrice < 0L ? "NONE" : Long.toString(lastTradePrice);
        return "STATS " + symbol
                + " TRADES " + tradeCount
                + " VOL " + totalVol
                + " NOTIONAL " + totalNotional
                + " LAST " + lastStr
                + " OPEN " + openCount
                + " STOPS " + stopCount + "\n";
    }
}

/** Per-symbol order book and pending stops. */
final class SymbolBook {
    final String symbol;
    final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    final List<Order> pendingStops = new ArrayList<>();
    final SymbolStats stats = new SymbolStats();
    int restingCount;

    /** Creates a new symbol book. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the opposite-side book for an incoming order side. */
    TreeMap<Long, PriceLevel> oppositeBook(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Returns the same-side book for an incoming order side. */
    TreeMap<Long, PriceLevel> ownBook(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Adds a resting order to the book. */
    void addResting(Order order) {
        TreeMap<Long, PriceLevel> book = ownBook(order.spec.side());
        PriceLevel level = book.computeIfAbsent(order.price, k -> new PriceLevel());
        level.addLast(order);
        restingCount++;
    }

    /** Removes a resting order from the book. */
    void removeResting(Order order) {
        TreeMap<Long, PriceLevel> book = ownBook(order.spec.side());
        PriceLevel level = book.get(order.price);
        if (level == null) {
            return;
        }
        level.remove(order);
        if (level.isEmpty()) {
            book.remove(order.price);
        }
        restingCount--;
    }
}

/** Tracks min/max execution prices during a single matching step. */
final class MatchRange {
    boolean hasTrade;
    long minPrice = Long.MAX_VALUE;
    long maxPrice = Long.MIN_VALUE;

    /** Updates range with an execution price. */
    void record(long price) {
        hasTrade = true;
        if (price < minPrice) {
            minPrice = price;
        }
        if (price > maxPrice) {
            maxPrice = price;
        }
    }
}

/** Shared mutable engine state accessed by matching, stop, and query collaborators. */
final class EngineState {
    final Map<String, AccountState> accounts = new HashMap<>();
    final Map<String, SymbolBook> books = new HashMap<>();
    final Map<Long, Order> ordersById = new HashMap<>();
    final StringBuilder out = new StringBuilder();
    long tradeSeq;
    long prioSeq;

    /** Returns or creates the AccountState for an account name. */
    AccountState account(String name) {
        return accounts.computeIfAbsent(name, k -> new AccountState());
    }

    /** Returns or creates the SymbolBook for a symbol. */
    SymbolBook book(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    /** Returns the next monotonic priority sequence number. */
    long nextPrio() {
        return ++prioSeq;
    }

    /** Returns the next monotonic trade sequence number. */
    long nextTradeSeq() {
        return ++tradeSeq;
    }
}

/** Executes price-time priority matching, FOK simulation, STP, and iceberg replenishment. */
final class OrderMatcher {
    private final EngineState state;

    /** Creates an OrderMatcher backed by shared engine state. */
    OrderMatcher(EngineState state) {
        this.state = state;
    }

    /** Returns true if a FOK order can be completely filled without mutating state. */
    boolean canFillFok(SymbolBook sb, PlaceRequest req) {
        long rem = req.qty();
        for (Map.Entry<Long, PriceLevel> entry : sb.oppositeBook(req.spec().side()).entrySet()) {
            if (!priceCrosses(req.spec().side(), OrderType.FOK, req.price(), entry.getKey())) {
                break;
            }
            rem = simulateLevel(entry.getValue(), req.spec(), rem);
            if (rem < 0L) {
                return false;
            }
            if (rem == 0L) {
                return true;
            }
        }
        return false;
    }

    private long simulateLevel(PriceLevel level, OrderSpec incoming, long rem) {
        long remaining = rem;
        for (Order resting : level.orders.values()) {
            boolean sameAcc = resting.spec.account().equals(incoming.account());
            if (sameAcc && incoming.stp() == StpMode.CANCEL_NEWEST) {
                return -1L;
            }
            if (sameAcc && incoming.stp() == StpMode.CANCEL_OLDEST) {
                continue;
            }
            remaining -= Math.min(remaining, resting.totalRemaining());
            if (remaining == 0L) {
                return 0L;
            }
        }
        return remaining;
    }

    /** Matches an incoming order against the opposite side of the book. */
    MatchRange matchOrder(SymbolBook sb, Order incoming) {
        MatchRange range = new MatchRange();
        TreeMap<Long, PriceLevel> opp = sb.oppositeBook(incoming.spec.side());
        while (incoming.visibleQty > 0L && !opp.isEmpty()) {
            Map.Entry<Long, PriceLevel> best = opp.firstEntry();
            if (!priceCrosses(incoming.spec.side(), incoming.type, incoming.price, best.getKey())) {
                break;
            }
            Order resting = best.getValue().peekFirst();
            if (isStpTriggered(incoming, resting)) {
                if (handleStp(sb, opp, best.getValue(), incoming, resting)) {
                    break;
                }
                continue;
            }
            executeFill(sb, best.getValue(), incoming, resting, range);
        }
        return range;
    }

    private boolean isStpTriggered(Order incoming, Order resting) {
        return resting.spec.account().equals(incoming.spec.account())
                && incoming.spec.stp() != StpMode.NONE;
    }

    private boolean priceCrosses(Side side, OrderType type, long incomingPrice, long restingPrice) {
        if (type == OrderType.MARKET) {
            return true;
        }
        return side == Side.BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }

    private boolean handleStp(
            SymbolBook sb,
            TreeMap<Long, PriceLevel> opp,
            PriceLevel level,
            Order incoming,
            Order resting) {
        if (incoming.spec.stp() == StpMode.CANCEL_NEWEST) {
            state.out.append("CANCELLED ").append(incoming.spec.id()).append(" STP\n");
            incoming.visibleQty = 0L;
            return true;
        }
        removeRestingOrder(sb, opp, level, resting);
        state.account(resting.spec.account()).addNotional(-resting.totalRemaining() * resting.price);
        state.ordersById.remove(resting.spec.id());
        state.out.append("CANCELLED ").append(resting.spec.id()).append(" STP\n");
        return false;
    }

    private void executeFill(
            SymbolBook sb, PriceLevel level, Order incoming, Order resting, MatchRange range) {
        long fillQty = Math.min(incoming.visibleQty, resting.visibleQty);
        long execPrice = resting.price;
        recordTradeOutput(sb, incoming, resting, execPrice, fillQty);
        sb.stats.recordTrade(fillQty, execPrice);
        range.record(execPrice);
        incoming.visibleQty -= fillQty;
        resting.visibleQty -= fillQty;
        level.totalVisibleQty -= fillQty;
        state.account(resting.spec.account()).addNotional(-fillQty * resting.price);
        if (resting.visibleQty == 0L) {
            replenishOrRemoveResting(sb, sb.oppositeBook(incoming.spec.side()), level, resting);
        }
    }

    private void recordTradeOutput(
            SymbolBook sb, Order incoming, Order resting, long execPrice, long fillQty) {
        long buyId = incoming.spec.side() == Side.BUY ? incoming.spec.id() : resting.spec.id();
        long sellId = incoming.spec.side() == Side.SELL ? incoming.spec.id() : resting.spec.id();
        state.out.append("TRADE ").append(state.nextTradeSeq()).append(' ')
                .append(sb.symbol).append(' ')
                .append(buyId).append(' ').append(sellId).append(' ')
                .append(execPrice).append(' ').append(fillQty).append('\n');
    }

    private void replenishOrRemoveResting(
            SymbolBook sb, TreeMap<Long, PriceLevel> opp, PriceLevel level, Order resting) {
        if (resting.hiddenQty > 0L) {
            long nextVisible = Math.min(resting.spec.displayQty(), resting.hiddenQty);
            resting.visibleQty = nextVisible;
            resting.hiddenQty -= nextVisible;
            resting.prio = state.nextPrio();
            level.orders.remove(resting.spec.id());
            level.addLast(resting);
            return;
        }
        removeRestingOrder(sb, opp, level, resting);
        state.ordersById.remove(resting.spec.id());
    }

    private void removeRestingOrder(
            SymbolBook sb, TreeMap<Long, PriceLevel> opp, PriceLevel level, Order resting) {
        level.remove(resting);
        if (level.isEmpty()) {
            opp.remove(resting.price);
        }
        sb.restingCount--;
    }

    /** Handles any unmatched remainder after matching completes. */
    void handleRemainder(SymbolBook sb, Order order) {
        if (order.visibleQty <= 0L) {
            return;
        }
        if (order.type == OrderType.LIMIT) {
            restOrder(sb, order, order.visibleQty, 0L);
        } else if (order.type == OrderType.ICEBERG) {
            long vis = Math.min(order.spec.displayQty(), order.visibleQty);
            restOrder(sb, order, vis, order.visibleQty - vis);
        } else if (order.type == OrderType.IOC) {
            state.out.append("CANCELLED ").append(order.spec.id()).append(" IOC\n");
        } else if (order.type == OrderType.MARKET) {
            state.out.append("CANCELLED ").append(order.spec.id()).append(" MARKET_UNFILLED\n");
        }
    }

    private void restOrder(SymbolBook sb, Order order, long vis, long hid) {
        order.visibleQty = vis;
        order.hiddenQty = hid;
        sb.addResting(order);
        state.ordersById.put(order.spec.id(), order);
        state.account(order.spec.account()).addNotional(order.totalRemaining() * order.price);
    }
}

/** Handles BFS stop-limit trigger cascades. */
final class StopCascade {
    private final EngineState state;
    private final OrderMatcher matcher;

    /** Creates a StopCascade handler. */
    StopCascade(EngineState state, OrderMatcher matcher) {
        this.state = state;
        this.matcher = matcher;
    }

    /** Matches an order and triggers any resulting stop-limit cascade. */
    void matchAndCascade(SymbolBook sb, Order order) {
        MatchRange range = matcher.matchOrder(sb, order);
        matcher.handleRemainder(sb, order);
        if (range.hasTrade) {
            runCascade(sb, range);
        }
    }

    private void runCascade(SymbolBook sb, MatchRange initialRange) {
        ArrayDeque<Order> queue = new ArrayDeque<>();
        collectTriggered(sb, initialRange, queue);
        while (!queue.isEmpty()) {
            Order stop = queue.poll();
            state.out.append("TRIGGERED ").append(stop.spec.id()).append('\n');
            state.account(stop.spec.account()).addNotional(-stop.totalRemaining() * stop.price);
            stop.pendingStop = false;
            stop.type = OrderType.LIMIT;
            stop.prio = state.nextPrio();
            MatchRange nextRange = matcher.matchOrder(sb, stop);
            matcher.handleRemainder(sb, stop);
            if (nextRange.hasTrade) {
                collectTriggered(sb, nextRange, queue);
            }
        }
    }

    private void collectTriggered(SymbolBook sb, MatchRange range, ArrayDeque<Order> queue) {
        if (sb.pendingStops.isEmpty()) {
            return;
        }
        List<Order> triggered = new ArrayList<>();
        Iterator<Order> it = sb.pendingStops.iterator();
        while (it.hasNext()) {
            Order stop = it.next();
            boolean hit = stop.spec.side() == Side.BUY
                    ? stop.spec.stopPrice() <= range.maxPrice
                    : stop.spec.stopPrice() >= range.minPrice;
            if (hit) {
                triggered.add(stop);
                it.remove();
            }
        }
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        queue.addAll(triggered);
    }
}

/** Formats BOOK and STATS query outputs. */
final class BookQueryHandler {
    private final EngineState state;

    /** Creates a BookQueryHandler. */
    BookQueryHandler(EngineState state) {
        this.state = state;
    }

    /** Emits a BOOK snapshot line. */
    void handleBook(String symbol, int depth) {
        SymbolBook sb = state.books.get(symbol);
        String bidsStr = sb == null ? "NONE" : formatSide(sb.bids, depth);
        String asksStr = sb == null ? "NONE" : formatSide(sb.asks, depth);
        state.out.append("BOOK ").append(symbol)
                .append(" BIDS ").append(bidsStr)
                .append(" ASKS ").append(asksStr).append('\n');
    }

    private String formatSide(TreeMap<Long, PriceLevel> sideBook, int depth) {
        if (depth <= 0 || sideBook.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<Long, PriceLevel> entry : sideBook.entrySet()) {
            if (count >= depth) {
                break;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append(':').append(entry.getValue().totalVisibleQty);
            count++;
        }
        return sb.toString();
    }

    /** Emits a STATS summary line. */
    void handleStats(String symbol) {
        SymbolBook sb = state.books.get(symbol);
        if (sb == null) {
            state.out.append("STATS ").append(symbol)
                    .append(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0\n");
            return;
        }
        state.out.append(sb.stats.format(symbol, sb.restingCount, sb.pendingStops.size()));
    }
}

/** Top-level command dispatcher for the matching engine. */
final class MatchingEngine {
    private final EngineState state = new EngineState();
    private final OrderMatcher matcher = new OrderMatcher(state);
    private final StopCascade stops = new StopCascade(state, matcher);
    private final BookQueryHandler queries = new BookQueryHandler(state);

    /** Returns the accumulated output string. */
    String output() {
        return state.out.toString();
    }

    /** Parses and executes a single command line. */
    void executeLine(String line) {
        String[] parts = line.split("\\s+");
        switch (parts[0]) {
            case "RISK" -> state.account(parts[1]).setCap(Long.parseLong(parts[2]));
            case "PLACE" -> handlePlace(PlaceRequest.parse(parts));
            case "CANCEL" -> handleCancel(Long.parseLong(parts[1]));
            case "MODIFY" -> handleModify(
                    Long.parseLong(parts[1]),
                    Long.parseLong(parts[2]),
                    Long.parseLong(parts[3]));
            case "BOOK" -> queries.handleBook(parts[1], Integer.parseInt(parts[2]));
            case "STATS" -> queries.handleStats(parts[1]);
            default -> throw new IllegalArgumentException("Unknown command: " + parts[0]);
        }
    }

    private void handlePlace(PlaceRequest req) {
        if (isRiskRejected(req)) {
            state.out.append("REJECTED ").append(req.spec().id()).append(" RISK_LIMIT\n");
            return;
        }
        if (req.type() == OrderType.STOP_LIMIT) {
            submitStopLimit(req);
            return;
        }
        SymbolBook sb = state.book(req.spec().symbol());
        if (req.type() == OrderType.FOK && !matcher.canFillFok(sb, req)) {
            state.out.append("REJECTED ").append(req.spec().id()).append(" FOK_UNFILLABLE\n");
            return;
        }
        Order order = new Order(req.spec(), req.type(), req.price(), req.qty(), state.nextPrio());
        stops.matchAndCascade(sb, order);
    }

    private boolean isRiskRejected(PlaceRequest req) {
        OrderType type = req.type();
        if (type != OrderType.LIMIT && type != OrderType.ICEBERG && type != OrderType.STOP_LIMIT) {
            return false;
        }
        return state.account(req.spec().account()).wouldExceed(req.qty() * req.price());
    }

    private void submitStopLimit(PlaceRequest req) {
        Order stop = new Order(req.spec(), OrderType.STOP_LIMIT, req.price(), req.qty(), state.nextPrio());
        stop.pendingStop = true;
        state.account(req.spec().account()).addNotional(req.qty() * req.price());
        state.book(req.spec().symbol()).pendingStops.add(stop);
        state.ordersById.put(req.spec().id(), stop);
    }

    private void handleCancel(long id) {
        Order order = state.ordersById.remove(id);
        if (order == null) {
            state.out.append("ERR ").append(id).append(" NOT_FOUND\n");
            return;
        }
        SymbolBook sb = state.book(order.spec.symbol());
        if (order.pendingStop) {
            sb.pendingStops.remove(order);
        } else {
            sb.removeResting(order);
        }
        state.account(order.spec.account()).addNotional(-order.totalRemaining() * order.price);
        state.out.append("CANCELLED ").append(id).append(" USER\n");
    }

    private void handleModify(long id, long newPrice, long newQty) {
        Order order = state.ordersById.get(id);
        if (order == null || order.pendingStop) {
            state.out.append("ERR ").append(id).append(" NOT_MODIFIABLE\n");
            return;
        }
        long oldNotional = order.totalRemaining() * order.price;
        long newNotional = newQty * newPrice;
        AccountState acc = state.account(order.spec.account());
        if (acc.wouldExceed(newNotional - oldNotional)) {
            state.out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
            return;
        }
        applyModify(order, acc, oldNotional, newPrice, newQty);
    }

    private void applyModify(
            Order order, AccountState acc, long oldNotional, long newPrice, long newQty) {
        state.out.append("MODIFIED ").append(order.spec.id()).append('\n');
        acc.addNotional(-oldNotional);
        SymbolBook sb = state.book(order.spec.symbol());
        if (newPrice == order.price && newQty <= order.totalRemaining()) {
            modifyInPlace(sb, order, newQty);
            acc.addNotional(newQty * newPrice);
            return;
        }
        state.ordersById.remove(order.spec.id());
        sb.removeResting(order);
        order.price = newPrice;
        order.visibleQty = newQty;
        order.hiddenQty = 0L;
        order.prio = state.nextPrio();
        stops.matchAndCascade(sb, order);
    }

    private void modifyInPlace(SymbolBook sb, Order order, long newQty) {
        PriceLevel level = sb.ownBook(order.spec.side()).get(order.price);
        long oldVis = order.visibleQty;
        long newVis = order.type == OrderType.ICEBERG ? Math.min(oldVis, newQty) : newQty;
        order.visibleQty = newVis;
        order.hiddenQty = newQty - newVis;
        level.totalVisibleQty += (newVis - oldVis);
    }
}
```

### Candidate Beta
- **Black-Box Tests:** 10/12 passed
- **Total Time:** 2004.2 ms | **Stress Time:** 385.9 ms
- **Single-File Compliant:** True

```java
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
```

## Model: `gemini-hydrogen-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3483.1 ms | **Stress Time:** 717.5 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Entry point for the Aegis Limit Order Book and Continuous Clearing Engine.
 */
public class Solution {
    /**
     * Reads commands from stdin, processes them through the matching engine,
     * and writes outputs to stdout.
     *
     * @param args command-line arguments (unused)
     * @throws IOException if reading stdin fails
     */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        StringBuilder out = new StringBuilder();
        OrderBookEngine engine = new OrderBookEngine(out);
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("END".equals(trimmed)) {
                break;
            }
            engine.processLine(trimmed);
        }
        System.out.print(out);
    }
}

/** Order side. */
enum Side {
    BUY,
    SELL;

    /** Returns the opposite side. */
    Side opposite() {
        return this == BUY ? SELL : BUY;
    }
}

/** Supported order types. */
enum OrderType {
    LIMIT,
    MARKET,
    IOC,
    FOK,
    ICEBERG,
    STOP_LIMIT
}

/** Self-trade prevention mode. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Immutable order identity and static configuration. */
record OrderSpec(
        long id,
        String account,
        String symbol,
        Side side,
        OrderType type,
        long displayQty,
        StpMode stp) {
}

/** Parsed PLACE command payload. */
record OrderRequest(OrderSpec spec, long price, long qty, long extra) {
}

/** Price range of trades executed during a single matching pass. */
record TradeRange(long minPrice, long maxPrice, boolean traded) {
    static final TradeRange NONE = new TradeRange(Long.MAX_VALUE, Long.MIN_VALUE, false);

    /** Returns an updated range including {@code execPrice}. */
    TradeRange include(long execPrice) {
        return new TradeRange(Math.min(minPrice, execPrice), Math.max(maxPrice, execPrice), true);
    }
}

/** Monotonic 1-based sequence generator. */
final class SequenceCounter {
    private long next = 1;

    /** Returns the next monotonic sequence value. */
    long next() {
        return next++;
    }
}

/** Buffered event output sink. */
final class EventLog {
    private final StringBuilder out;

    /** Creates an EventLog backed by {@code out}. */
    EventLog(StringBuilder out) {
        this.out = out;
    }

    /** Appends a single output line. */
    void emit(String line) {
        out.append(line).append('\n');
    }
}

/** Mutable state for an incoming or triggered order being matched. */
final class MatchCursor {
    final OrderSpec spec;
    final long price;
    final boolean notionalReserved;
    long rem;

    /** Creates a cursor for matching. */
    MatchCursor(OrderSpec spec, long price, long rem, boolean notionalReserved) {
        this.spec = spec;
        this.price = price;
        this.rem = rem;
        this.notionalReserved = notionalReserved;
    }
}

/** Pre-trade open-notional risk tracker for a single account. */
final class AccountRisk {
    private long openNotional;
    private long maxNotional;
    private boolean hasCap;

    /** Sets or updates the open-notional cap. */
    void setCap(long cap) {
        this.maxNotional = cap;
        this.hasCap = true;
    }

    /** Returns true if adding {@code additionalNotional} stays within cap. */
    boolean canAccept(long additionalNotional) {
        return !hasCap || additionalNotional <= maxNotional - openNotional;
    }

    /** Returns true if replacing {@code oldNotional} with {@code newNotional} stays within cap. */
    boolean canModify(long oldNotional, long newNotional) {
        if (!hasCap) {
            return true;
        }
        return newNotional <= maxNotional - (openNotional - oldNotional);
    }

    /** Adds {@code amount} to open notional. */
    void add(long amount) {
        openNotional += amount;
    }

    /** Releases {@code amount} from open notional. */
    void release(long amount) {
        openNotional -= amount;
    }
}

/** Active resting LIMIT or ICEBERG order on the book. */
final class RestingOrder {
    final OrderSpec spec;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;

    /** Creates a resting order from a match cursor. */
    RestingOrder(MatchCursor cursor, long visibleQty, long hiddenQty, long prio) {
        this.spec = cursor.spec;
        this.price = cursor.price;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
        this.prio = prio;
    }

    /** Returns total remaining quantity (visible + hidden). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns total remaining notional at the limit price. */
    long totalNotional() {
        return totalQty() * price;
    }
}

/** Pending untriggered STOP_LIMIT order. */
record StopOrder(OrderSpec spec, long price, long qty, long stopPrice, long prio) {
    /** Returns reserved notional for this pending stop order. */
    long notional() {
        return qty * price;
    }
}

/** Single price level maintaining FIFO order queue and aggregate visible quantity. */
final class PriceLevel {
    final long price;
    long totalVisibleQty;
    final LinkedHashMap<Long, RestingOrder> orders = new LinkedHashMap<>();

    /** Creates a price level at {@code price}. */
    PriceLevel(long price) {
        this.price = price;
    }

    /** Appends an order to the back of this price level. */
    void add(RestingOrder order) {
        orders.put(order.spec.id(), order);
        totalVisibleQty += order.visibleQty;
    }

    /** Removes an order from this price level. */
    void remove(RestingOrder order) {
        if (orders.remove(order.spec.id()) != null) {
            totalVisibleQty -= order.visibleQty;
        }
    }

    /** Returns the oldest order at this price level, or null if empty. */
    RestingOrder peek() {
        return orders.isEmpty() ? null : orders.values().iterator().next();
    }

    /** Reduces visible quantity of {@code order} by {@code qty}. */
    void consume(RestingOrder order, long qty) {
        order.visibleQty -= qty;
        totalVisibleQty -= qty;
    }

    /** Adjusts visible quantity delta for an in-place modify. */
    void adjustVisible(long delta) {
        totalVisibleQty += delta;
    }

    /** Replenishes an iceberg order and moves it to the back of the FIFO queue. */
    void replenishToBack(RestingOrder order, long newPrio) {
        orders.remove(order.spec.id());
        long slice = Math.min(order.spec.displayQty(), order.hiddenQty);
        order.visibleQty = slice;
        order.hiddenQty -= slice;
        order.prio = newPrio;
        orders.put(order.spec.id(), order);
        totalVisibleQty += slice;
    }

    /** Returns true if no orders remain at this level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** Lightweight copy of a resting order used during FOK atomicity simulation. */
final class SimSlice {
    final String account;
    long visibleQty;
    long hiddenQty;
    final long displayQty;

    /** Creates a simulation slice from a resting order. */
    SimSlice(RestingOrder order) {
        this.account = order.spec.account();
        this.visibleQty = order.visibleQty;
        this.hiddenQty = order.hiddenQty;
        this.displayQty = order.spec.displayQty();
    }
}

/** One side (BIDS or ASKS) of a symbol's order book. */
final class BookSide {
    private final boolean isBid;
    private final TreeMap<Long, PriceLevel> levels;

    /** Creates a book side sorted descending for bids or ascending for asks. */
    BookSide(boolean isBid) {
        this.isBid = isBid;
        this.levels = isBid ? new TreeMap<>(Comparator.reverseOrder()) : new TreeMap<>();
    }

    /** Adds a resting order to its price level. */
    void addOrder(RestingOrder order) {
        PriceLevel level = levels.computeIfAbsent(order.price, PriceLevel::new);
        level.add(order);
    }

    /** Removes a resting order and prunes its price level if empty. */
    void removeOrder(RestingOrder order) {
        PriceLevel level = levels.get(order.price);
        if (level == null) {
            return;
        }
        level.remove(order);
        if (level.isEmpty()) {
            levels.remove(order.price);
        }
    }

    /** Returns the price level at {@code price}, or null if absent. */
    PriceLevel levelOf(long price) {
        return levels.get(price);
    }

    /** Returns the best price level, or null if empty. */
    PriceLevel bestLevel() {
        return levels.isEmpty() ? null : levels.firstEntry().getValue();
    }

    /** Returns true if a resting order at {@code levelPrice} crosses the incoming order. */
    boolean crosses(long levelPrice, long incomingPrice, boolean isMarket) {
        if (isMarket) {
            return true;
        }
        return isBid ? levelPrice >= incomingPrice : levelPrice <= incomingPrice;
    }

    /** Formats up to {@code depth} visible price levels for BOOK output. */
    String formatDepth(int depth) {
        if (depth <= 0 || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (PriceLevel level : levels.values()) {
            if (count >= depth) {
                break;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.totalVisibleQty);
            count++;
        }
        return sb.toString();
    }

    /** Simulates FOK execution without mutating book state. */
    boolean canFillFok(OrderRequest req) {
        long rem = req.qty();
        for (PriceLevel level : levels.values()) {
            if (!crosses(level.price, req.price(), false)) {
                break;
            }
            rem = simulateLevel(level, req.spec(), rem);
            if (rem < 0) {
                return false;
            }
            if (rem == 0) {
                return true;
            }
        }
        return false;
    }

    private long simulateLevel(PriceLevel level, OrderSpec incoming, long rem) {
        Deque<SimSlice> queue = new ArrayDeque<>(level.orders.size());
        for (RestingOrder order : level.orders.values()) {
            queue.addLast(new SimSlice(order));
        }
        while (rem > 0 && !queue.isEmpty()) {
            SimSlice slice = queue.pollFirst();
            if (slice.account.equals(incoming.account()) && incoming.stp() != StpMode.NONE) {
                if (incoming.stp() == StpMode.CANCEL_NEWEST) {
                    return -1;
                }
                continue;
            }
            long fill = Math.min(rem, slice.visibleQty);
            rem -= fill;
            slice.visibleQty -= fill;
            if (slice.visibleQty == 0 && slice.hiddenQty > 0) {
                long next = Math.min(slice.displayQty, slice.hiddenQty);
                slice.visibleQty = next;
                slice.hiddenQty -= next;
                queue.addLast(slice);
            }
        }
        return rem;
    }
}

/** Pending STOP_LIMIT orders for a single symbol indexed by side and stop price. */
final class StopBook {
    private final TreeMap<Long, LinkedHashMap<Long, StopOrder>> buyStops = new TreeMap<>();
    private final TreeMap<Long, LinkedHashMap<Long, StopOrder>> sellStops = new TreeMap<>();
    private int totalCount;

    /** Adds a pending stop order. */
    void add(StopOrder stop) {
        TreeMap<Long, LinkedHashMap<Long, StopOrder>> map = mapFor(stop.spec().side());
        map.computeIfAbsent(stop.stopPrice(), k -> new LinkedHashMap<>()).put(stop.spec().id(), stop);
        totalCount++;
    }

    /** Removes a pending stop order. */
    void remove(StopOrder stop) {
        TreeMap<Long, LinkedHashMap<Long, StopOrder>> map = mapFor(stop.spec().side());
        LinkedHashMap<Long, StopOrder> bucket = map.get(stop.stopPrice());
        if (bucket != null && bucket.remove(stop.spec().id()) != null) {
            totalCount--;
            if (bucket.isEmpty()) {
                map.remove(stop.stopPrice());
            }
        }
    }

    /** Drains all triggered stops for {@code range}, sorted by original submission prio. */
    List<StopOrder> drainTriggered(TradeRange range) {
        List<StopOrder> triggered = new ArrayList<>();
        collectAndClear(buyStops.headMap(range.maxPrice(), true), triggered);
        collectAndClear(sellStops.tailMap(range.minPrice(), true), triggered);
        triggered.sort(Comparator.comparingLong(StopOrder::prio));
        totalCount -= triggered.size();
        return triggered;
    }

    /** Returns count of pending stop orders. */
    int count() {
        return totalCount;
    }

    private TreeMap<Long, LinkedHashMap<Long, StopOrder>> mapFor(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }

    private static void collectAndClear(
            Map<Long, LinkedHashMap<Long, StopOrder>> subMap, List<StopOrder> out) {
        if (subMap.isEmpty()) {
            return;
        }
        for (LinkedHashMap<Long, StopOrder> bucket : subMap.values()) {
            out.addAll(bucket.values());
        }
        subMap.clear();
    }
}

/** Per-symbol trade statistics. */
final class SymbolStats {
    private long tradeCount;
    private long totalVol;
    private long totalNotional;
    private long lastPrice;
    private boolean hasLast;

    /** Records an executed trade. */
    void recordTrade(long price, long qty) {
        tradeCount++;
        totalVol += qty;
        totalNotional += qty * price;
        lastPrice = price;
        hasLast = true;
    }

    /** Formats STATS output line. */
    String format(String symbol, int openCount, int stopCount) {
        String lastStr = hasLast ? Long.toString(lastPrice) : "NONE";
        return "STATS " + symbol + " TRADES " + tradeCount + " VOL " + totalVol
                + " NOTIONAL " + totalNotional + " LAST " + lastStr
                + " OPEN " + openCount + " STOPS " + stopCount;
    }
}

/** Complete order book state for a single symbol. */
final class SymbolBook {
    final String symbol;
    final BookSide bids = new BookSide(true);
    final BookSide asks = new BookSide(false);
    final StopBook stops = new StopBook();
    final SymbolStats stats = new SymbolStats();
    int openCount;

    /** Creates a symbol book. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the book side matching {@code side}. */
    BookSide side(Side side) {
        return side == Side.BUY ? bids : asks;
    }
}

/** Central registry of books, accounts, orders, and global sequences. */
record EngineState(
        Map<String, SymbolBook> books,
        Map<String, AccountRisk> accounts,
        Map<Long, RestingOrder> restingById,
        Map<Long, StopOrder> stopsById,
        SequenceCounter tradeSeq,
        SequenceCounter prioSeq,
        EventLog log) {

    /** Creates an empty EngineState writing output to {@code out}. */
    static EngineState create(StringBuilder out) {
        return new EngineState(
                new HashMap<>(),
                new HashMap<>(),
                new HashMap<>(),
                new HashMap<>(),
                new SequenceCounter(),
                new SequenceCounter(),
                new EventLog(out));
    }

    /** Returns or creates a SymbolBook for {@code symbol}. */
    SymbolBook book(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    /** Returns or creates an AccountRisk for {@code account}. */
    AccountRisk account(String account) {
        return accounts.computeIfAbsent(account, k -> new AccountRisk());
    }

    /** Allocates the next monotonic priority sequence number. */
    long nextPrio() {
        return prioSeq.next();
    }

    /** Appends a line to the output buffer. */
    void emit(String line) {
        log.emit(line);
    }
}

/** Executes matching, resting, and stop-trigger cascades against EngineState. */
final class MatchExecutor {
    private final EngineState state;

    /** Creates a MatchExecutor bound to {@code state}. */
    MatchExecutor(EngineState state) {
        this.state = state;
    }

    /** Executes matching, remainder handling, and stop cascade for {@code cursor}. */
    void execute(MatchCursor cursor) {
        SymbolBook book = state.book(cursor.spec.symbol());
        TradeRange range = matchLoop(book, cursor);
        if (range.traded()) {
            runStopCascade(book, range);
        }
    }

    private TradeRange matchLoop(SymbolBook book, MatchCursor cursor) {
        BookSide opp = book.side(cursor.spec.side().opposite());
        boolean isMarket = cursor.spec.type() == OrderType.MARKET;
        TradeRange range = TradeRange.NONE;
        boolean cancelledNewest = false;

        while (cursor.rem > 0) {
            PriceLevel best = opp.bestLevel();
            if (best == null || !opp.crosses(best.price, cursor.price, isMarket)) {
                break;
            }
            RestingOrder maker = best.peek();
            if (isSelfTrade(cursor, maker)) {
                if (cursor.spec.stp() == StpMode.CANCEL_NEWEST) {
                    cancelNewest(cursor);
                    cancelledNewest = true;
                    break;
                }
                cancelOldest(book, maker);
                continue;
            }
            range = range.include(fillOnce(book, best, cursor, maker));
        }

        if (!cancelledNewest && cursor.rem > 0) {
            handleRemainder(book, cursor);
        }
        return range;
    }

    private static boolean isSelfTrade(MatchCursor cursor, RestingOrder maker) {
        return cursor.spec.stp() != StpMode.NONE
                && maker.spec.account().equals(cursor.spec.account());
    }

    private void cancelNewest(MatchCursor cursor) {
        if (cursor.notionalReserved) {
            state.account(cursor.spec.account()).release(cursor.rem * cursor.price);
        }
        state.emit("CANCELLED " + cursor.spec.id() + " STP");
        cursor.rem = 0;
    }

    private void cancelOldest(SymbolBook book, RestingOrder maker) {
        removeResting(book, maker);
        state.account(maker.spec.account()).release(maker.totalNotional());
        state.emit("CANCELLED " + maker.spec.id() + " STP");
    }

    private long fillOnce(SymbolBook book, PriceLevel level, MatchCursor cursor, RestingOrder maker) {
        long fillQty = Math.min(cursor.rem, maker.visibleQty);
        long execPrice = maker.price;
        long seq = state.tradeSeq().next();
        long buyId = cursor.spec.side() == Side.BUY ? cursor.spec.id() : maker.spec.id();
        long sellId = cursor.spec.side() == Side.SELL ? cursor.spec.id() : maker.spec.id();

        state.emit("TRADE " + seq + " " + book.symbol + " " + buyId + " " + sellId + " " + execPrice + " " + fillQty);
        book.stats.recordTrade(execPrice, fillQty);

        cursor.rem -= fillQty;
        if (cursor.notionalReserved) {
            state.account(cursor.spec.account()).release(fillQty * cursor.price);
        }
        level.consume(maker, fillQty);
        state.account(maker.spec.account()).release(fillQty * maker.price);

        updateMakerAfterFill(book, level, maker);
        return execPrice;
    }

    private void updateMakerAfterFill(SymbolBook book, PriceLevel level, RestingOrder maker) {
        if (maker.visibleQty > 0) {
            return;
        }
        if (maker.hiddenQty > 0) {
            level.replenishToBack(maker, state.nextPrio());
            return;
        }
        removeResting(book, maker);
    }

    private void handleRemainder(SymbolBook book, MatchCursor cursor) {
        OrderType type = cursor.spec.type();
        if (type == OrderType.IOC) {
            state.emit("CANCELLED " + cursor.spec.id() + " IOC");
            return;
        }
        if (type == OrderType.MARKET) {
            state.emit("CANCELLED " + cursor.spec.id() + " MARKET_UNFILLED");
            return;
        }
        long vis = type == OrderType.ICEBERG
                ? Math.min(cursor.spec.displayQty(), cursor.rem)
                : cursor.rem;
        long hid = cursor.rem - vis;
        RestingOrder resting = new RestingOrder(cursor, vis, hid, state.nextPrio());
        book.side(cursor.spec.side()).addOrder(resting);
        state.restingById().put(cursor.spec.id(), resting);
        book.openCount++;
        if (!cursor.notionalReserved) {
            state.account(cursor.spec.account()).add(resting.totalNotional());
        }
    }

    private void runStopCascade(SymbolBook book, TradeRange initialRange) {
        Deque<StopOrder> queue = new ArrayDeque<>(book.stops.drainTriggered(initialRange));
        while (!queue.isEmpty()) {
            StopOrder stop = queue.pollFirst();
            state.stopsById().remove(stop.spec().id());
            state.emit("TRIGGERED " + stop.spec().id());
            OrderSpec limitSpec = new OrderSpec(
                    stop.spec().id(),
                    stop.spec().account(),
                    stop.spec().symbol(),
                    stop.spec().side(),
                    OrderType.LIMIT,
                    0,
                    stop.spec().stp());
            MatchCursor cursor = new MatchCursor(limitSpec, stop.price(), stop.qty(), true);
            TradeRange subRange = matchLoop(book, cursor);
            if (subRange.traded()) {
                queue.addAll(book.stops.drainTriggered(subRange));
            }
        }
    }

    /** Removes a resting order from its book side and global index. */
    void removeResting(SymbolBook book, RestingOrder order) {
        book.side(order.spec.side()).removeOrder(order);
        state.restingById().remove(order.spec.id());
        book.openCount--;
    }
}

/** Parses and dispatches commands for the Aegis matching engine. */
final class OrderBookEngine {
    private final EngineState state;
    private final MatchExecutor executor;

    /** Creates an OrderBookEngine writing output to {@code out}. */
    OrderBookEngine(StringBuilder out) {
        this.state = EngineState.create(out);
        this.executor = new MatchExecutor(state);
    }

    /** Parses and executes a single non-empty command line. */
    void processLine(String line) {
        String[] tok = line.split("\\s+");
        switch (tok[0]) {
            case "RISK" -> handleRisk(tok);
            case "PLACE" -> handlePlace(parsePlace(tok));
            case "CANCEL" -> handleCancel(Long.parseLong(tok[1]));
            case "MODIFY" -> handleModify(Long.parseLong(tok[1]), Long.parseLong(tok[2]), Long.parseLong(tok[3]));
            case "BOOK" -> handleBook(tok[1], Integer.parseInt(tok[2]));
            case "STATS" -> handleStats(tok[1]);
            default -> throw new IllegalArgumentException("Unknown command: " + tok[0]);
        }
    }

    private OrderRequest parsePlace(String[] tok) {
        OrderType type = OrderType.valueOf(tok[5]);
        long extra = Long.parseLong(tok[8]);
        long displayQty = type == OrderType.ICEBERG ? extra : 0;
        OrderSpec spec = new OrderSpec(
                Long.parseLong(tok[1]),
                tok[2],
                tok[3],
                Side.valueOf(tok[4]),
                type,
                displayQty,
                StpMode.valueOf(tok[9]));
        return new OrderRequest(spec, Long.parseLong(tok[6]), Long.parseLong(tok[7]), extra);
    }

    private void handleRisk(String[] tok) {
        state.account(tok[1]).setCap(Long.parseLong(tok[2]));
    }

    private void handlePlace(OrderRequest req) {
        OrderSpec spec = req.spec();
        if (requiresRiskCheck(spec.type()) && !state.account(spec.account()).canAccept(req.qty() * req.price())) {
            state.emit("REJECTED " + spec.id() + " RISK_LIMIT");
            return;
        }
        if (spec.type() == OrderType.STOP_LIMIT) {
            submitStop(req);
            return;
        }
        if (spec.type() == OrderType.FOK && !state.book(spec.symbol()).side(spec.side().opposite()).canFillFok(req)) {
            state.emit("REJECTED " + spec.id() + " FOK_UNFILLABLE");
            return;
        }
        state.nextPrio();
        executor.execute(new MatchCursor(spec, req.price(), req.qty(), false));
    }

    private static boolean requiresRiskCheck(OrderType type) {
        return type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT;
    }

    private void submitStop(OrderRequest req) {
        OrderSpec spec = req.spec();
        StopOrder stop = new StopOrder(spec, req.price(), req.qty(), req.extra(), state.nextPrio());
        state.book(spec.symbol()).stops.add(stop);
        state.stopsById().put(spec.id(), stop);
        state.account(spec.account()).add(stop.notional());
    }

    private void handleCancel(long orderId) {
        RestingOrder resting = state.restingById().get(orderId);
        if (resting != null) {
            executor.removeResting(state.book(resting.spec.symbol()), resting);
            state.account(resting.spec.account()).release(resting.totalNotional());
            state.emit("CANCELLED " + orderId + " USER");
            return;
        }
        StopOrder stop = state.stopsById().remove(orderId);
        if (stop != null) {
            state.book(stop.spec().symbol()).stops.remove(stop);
            state.account(stop.spec().account()).release(stop.notional());
            state.emit("CANCELLED " + orderId + " USER");
            return;
        }
        state.emit("ERR " + orderId + " NOT_FOUND");
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        RestingOrder order = state.restingById().get(orderId);
        if (order == null) {
            state.emit("ERR " + orderId + " NOT_MODIFIABLE");
            return;
        }
        AccountRisk risk = state.account(order.spec.account());
        long oldNotional = order.totalNotional();
        long newNotional = newQty * newPrice;
        if (!risk.canModify(oldNotional, newNotional)) {
            state.emit("REJECTED " + orderId + " RISK_LIMIT");
            return;
        }
        state.emit("MODIFIED " + orderId);
        risk.release(oldNotional);
        if (newPrice == order.price && newQty <= order.totalQty()) {
            modifyInPlace(order, newQty, risk, newNotional);
            return;
        }
        executor.removeResting(state.book(order.spec.symbol()), order);
        state.nextPrio();
        executor.execute(new MatchCursor(order.spec, newPrice, newQty, false));
    }

    private void modifyInPlace(RestingOrder order, long newQty, AccountRisk risk, long newNotional) {
        long oldVis = order.visibleQty;
        if (order.spec.type() == OrderType.ICEBERG) {
            order.visibleQty = Math.min(oldVis, newQty);
            order.hiddenQty = newQty - order.visibleQty;
        } else {
            order.visibleQty = newQty;
            order.hiddenQty = 0;
        }
        PriceLevel level = state.book(order.spec.symbol()).side(order.spec.side()).levelOf(order.price);
        level.adjustVisible(order.visibleQty - oldVis);
        risk.add(newNotional);
    }

    private void handleBook(String symbol, int depth) {
        SymbolBook book = state.book(symbol);
        String bidsStr = book.bids.formatDepth(depth);
        String asksStr = book.asks.formatDepth(depth);
        state.emit("BOOK " + symbol + " BIDS " + bidsStr + " ASKS " + asksStr);
    }

    private void handleStats(String symbol) {
        SymbolBook book = state.book(symbol);
        state.emit(book.stats.format(symbol, book.openCount, book.stops.count()));
    }
}
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1924.0 ms | **Stress Time:** 375.3 ms
- **Single-File Compliant:** True

```java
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
```

## Model: `gemini-neon-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2012.0 ms | **Stress Time:** 418.0 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3650.3 ms | **Stress Time:** 646.9 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.StringTokenizer;
import java.util.TreeMap;

/** Entry point and command dispatcher for the Aegis Limit Order Book engine. */
public class Solution {
    /** Reads commands from stdin, runs the matching engine, and writes events to stdout. */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        EventWriter writer = new EventWriter(new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8)));
        OrderBookEngine engine = new OrderBookEngine(writer);
        processStream(reader, engine);
        writer.flush();
    }

    private static void processStream(BufferedReader reader, OrderBookEngine engine) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if ("END".equals(cmd)) {
                break;
            }
            dispatch(cmd, st, engine);
        }
    }

    private static void dispatch(String cmd, StringTokenizer st, OrderBookEngine engine) throws IOException {
        switch (cmd) {
            case "RISK" -> engine.setRisk(st.nextToken(), Long.parseLong(st.nextToken()));
            case "PLACE" -> engine.place(parsePlace(st));
            case "CANCEL" -> engine.cancel(Long.parseLong(st.nextToken()));
            case "MODIFY" -> engine.modify(
                Long.parseLong(st.nextToken()),
                Long.parseLong(st.nextToken()),
                Long.parseLong(st.nextToken())
            );
            case "BOOK" -> engine.queryBook(st.nextToken(), Integer.parseInt(st.nextToken()));
            case "STATS" -> engine.queryStats(st.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }

    private static OrderRequest parsePlace(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        String account = st.nextToken();
        String symbol = st.nextToken();
        Side side = Side.valueOf(st.nextToken());
        OrderType type = OrderType.valueOf(st.nextToken());
        long price = Long.parseLong(st.nextToken());
        long qty = Long.parseLong(st.nextToken());
        long extra = Long.parseLong(st.nextToken());
        StpMode stp = StpMode.valueOf(st.nextToken());
        long displayQty = type == OrderType.ICEBERG ? extra : 0L;
        OrderSpec spec = new OrderSpec(orderId, account, symbol, side, type, displayQty, stp);
        return new OrderRequest(spec, price, qty, extra);
    }
}

/** Order side. */
enum Side {
    BUY,
    SELL
}

/** Supported order types. */
enum OrderType {
    LIMIT,
    MARKET,
    IOC,
    FOK,
    ICEBERG,
    STOP_LIMIT
}

/** Self-trade prevention policy. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Immutable order identity and static attributes. */
record OrderSpec(
    long orderId,
    String account,
    String symbol,
    Side side,
    OrderType type,
    long displayQty,
    StpMode stp
) {}

/** Parsed PLACE command payload. */
record OrderRequest(OrderSpec spec, long price, long qty, long extra) {}

/** Pending untriggered stop-limit order. */
record StopOrder(OrderSpec spec, long limitPrice, long stopPrice, long qty, long prio) {
    /** Returns the full notional value of this pending stop order. */
    long notional() {
        return qty * limitPrice;
    }

    /** Creates the activated LIMIT order specification for this stop. */
    OrderSpec toLimitSpec() {
        return new OrderSpec(spec.orderId(), spec.account(), spec.symbol(), spec.side(), OrderType.LIMIT, 0L, spec.stp());
    }
}

/** Active resting order on a price level. */
final class RestingOrder {
    final OrderSpec spec;
    final long price;
    long visibleQty;
    long hiddenQty;
    long prio;

    /** Creates a resting order with explicit visible and hidden quantities. */
    RestingOrder(OrderSpec spec, long price, long visibleQty, long hiddenQty, long prio) {
        this.spec = spec;
        this.price = price;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
        this.prio = prio;
    }

    /** Returns total remaining quantity including hidden reserve. */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns remaining open notional value. */
    long notional() {
        return totalQty() * price;
    }
}

/** Lightweight simulation entry for atomic FOK checks. */
final class SimEntry {
    final String account;
    long visible;
    long hidden;
    final long display;

    /** Creates a simulation snapshot of a resting order. */
    SimEntry(RestingOrder order) {
        this.account = order.spec.account();
        this.visible = order.visibleQty;
        this.hidden = order.hiddenQty;
        this.display = order.spec.displayQty();
    }
}

/** FIFO queue of resting orders at a single price level. */
final class PriceLevel {
    long totalVisible;
    final LinkedHashSet<RestingOrder> orders = new LinkedHashSet<>();

    /** Appends an order to the back of this price level. */
    void add(RestingOrder order) {
        orders.add(order);
        totalVisible += order.visibleQty;
    }

    /** Removes an order from this price level. */
    void remove(RestingOrder order) {
        if (orders.remove(order)) {
            totalVisible -= order.visibleQty;
        }
    }

    /** Returns the highest-priority order at this level, or null if empty. */
    RestingOrder peek() {
        return orders.isEmpty() ? null : orders.iterator().next();
    }

    /** Applies a fill or visibility adjustment to an order at this level. */
    void adjustVisible(RestingOrder order, long delta) {
        order.visibleQty += delta;
        totalVisible += delta;
    }

    /** Replenishes a depleted iceberg order and moves it to the back of the FIFO queue. */
    void replenish(RestingOrder order, long newPrio) {
        orders.remove(order);
        long nextVis = Math.min(order.spec.displayQty(), order.hiddenQty);
        order.visibleQty = nextVis;
        order.hiddenQty -= nextVis;
        order.prio = newPrio;
        orders.add(order);
        totalVisible += nextVis;
    }

    /** Returns true when no orders remain at this level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** Execution price range observed during a single matching step. */
final class TradeRange {
    private boolean hasTrades;
    private long minPrice = Long.MAX_VALUE;
    private long maxPrice = Long.MIN_VALUE;

    /** Records an executed trade price. */
    void record(long price) {
        hasTrades = true;
        if (price < minPrice) {
            minPrice = price;
        }
        if (price > maxPrice) {
            maxPrice = price;
        }
    }

    /** Returns true if at least one trade was recorded. */
    boolean hasTrades() {
        return hasTrades;
    }

    /** Returns the minimum executed trade price. */
    long minPrice() {
        return minPrice;
    }

    /** Returns the maximum executed trade price. */
    long maxPrice() {
        return maxPrice;
    }
}

/** Per-symbol trade statistics. */
final class SymbolStats {
    private long tradeCount;
    private long totalVol;
    private long totalNotional;
    private long lastTradePrice = -1L;

    /** Updates statistics for a single executed trade. */
    void recordTrade(long price, long qty) {
        tradeCount++;
        totalVol += qty;
        totalNotional += qty * price;
        lastTradePrice = price;
    }

    /** Formats the STATS output line for the given symbol and counts. */
    String format(String symbol, int openCount, int stopCount) {
        String last = tradeCount == 0 ? "NONE" : Long.toString(lastTradePrice);
        return "STATS " + symbol + " TRADES " + tradeCount
            + " VOL " + totalVol + " NOTIONAL " + totalNotional
            + " LAST " + last + " OPEN " + openCount + " STOPS " + stopCount;
    }
}

/** Indexed storage of pending stop-limit orders for one symbol. */
final class StopBook {
    private final TreeMap<Long, List<StopOrder>> buyStops = new TreeMap<>();
    private final TreeMap<Long, List<StopOrder>> sellStops = new TreeMap<>();
    private int count;

    /** Adds a pending stop order. */
    void add(StopOrder stop) {
        TreeMap<Long, List<StopOrder>> target = stop.spec().side() == Side.BUY ? buyStops : sellStops;
        target.computeIfAbsent(stop.stopPrice(), k -> new ArrayList<>()).add(stop);
        count++;
    }

    /** Removes a pending stop order. */
    void remove(StopOrder stop) {
        TreeMap<Long, List<StopOrder>> target = stop.spec().side() == Side.BUY ? buyStops : sellStops;
        List<StopOrder> bucket = target.get(stop.stopPrice());
        if (bucket != null && bucket.remove(stop)) {
            count--;
            if (bucket.isEmpty()) {
                target.remove(stop.stopPrice());
            }
        }
    }

    /** Extracts all stops triggered by the given trade price range, sorted by ascending prio. */
    List<StopOrder> popTriggered(TradeRange range) {
        List<StopOrder> triggered = new ArrayList<>();
        collectRange(buyStops.headMap(range.maxPrice(), true), triggered);
        collectRange(sellStops.tailMap(range.minPrice(), true), triggered);
        triggered.sort(Comparator.comparingLong(StopOrder::prio));
        return triggered;
    }

    /** Returns the number of pending stop orders. */
    int count() {
        return count;
    }

    private void collectRange(NavigableMap<Long, List<StopOrder>> slice, List<StopOrder> out) {
        Iterator<Map.Entry<Long, List<StopOrder>>> it = slice.entrySet().iterator();
        while (it.hasNext()) {
            List<StopOrder> bucket = it.next().getValue();
            out.addAll(bucket);
            count -= bucket.size();
            it.remove();
        }
    }
}

/** Order book, pending stops, and statistics for a single symbol. */
final class SymbolBook {
    final String symbol;
    final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    final StopBook stops = new StopBook();
    final SymbolStats stats = new SymbolStats();
    int openCount;

    /** Creates an empty order book for the given symbol. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the book side matching the given side. */
    TreeMap<Long, PriceLevel> sideMap(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite book side for matching. */
    TreeMap<Long, PriceLevel> oppositeMap(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Adds a resting order to its price level. */
    void addResting(RestingOrder order) {
        TreeMap<Long, PriceLevel> map = sideMap(order.spec.side());
        map.computeIfAbsent(order.price, k -> new PriceLevel()).add(order);
        openCount++;
    }

    /** Removes a resting order from its price level. */
    void removeResting(RestingOrder order) {
        TreeMap<Long, PriceLevel> map = sideMap(order.spec.side());
        PriceLevel level = map.get(order.price);
        if (level != null) {
            level.remove(order);
            openCount--;
            if (level.isEmpty()) {
                map.remove(order.price);
            }
        }
    }

    /** Formats the BOOK query output up to the requested depth. */
    String formatBook(int depth) {
        return "BOOK " + symbol + " BIDS " + formatSide(bids, depth) + " ASKS " + formatSide(asks, depth);
    }

    private String formatSide(TreeMap<Long, PriceLevel> levels, int depth) {
        if (depth <= 0 || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int taken = 0;
        for (Map.Entry<Long, PriceLevel> entry : levels.entrySet()) {
            if (taken > 0) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append(':').append(entry.getValue().totalVisible);
            if (++taken == depth) {
                break;
            }
        }
        return sb.toString();
    }
}

/** Tracks per-account open notional exposure and configured risk limits. */
final class RiskLedger {
    private final Map<String, Long> maxNotional = new HashMap<>();
    private final Map<String, Long> openNotional = new HashMap<>();

    /** Sets or updates the maximum open notional for an account. */
    void setLimit(String account, long cap) {
        maxNotional.put(account, cap);
    }

    /** Returns true if adding delta notional would breach the account's configured cap. */
    boolean wouldExceed(String account, long delta) {
        Long cap = maxNotional.get(account);
        if (cap == null) {
            return false;
        }
        return openNotional.getOrDefault(account, 0L) + delta > cap;
    }

    /** Adds open notional exposure for an account. */
    void add(String account, long amount) {
        if (amount != 0L) {
            openNotional.merge(account, amount, Long::sum);
        }
    }

    /** Releases open notional exposure for an account. */
    void release(String account, long amount) {
        if (amount != 0L) {
            openNotional.merge(account, -amount, Long::sum);
        }
    }
}

/** Buffered output emitter for engine events and query responses. */
final class EventWriter {
    private final BufferedWriter out;

    /** Creates an event writer backed by the given writer. */
    EventWriter(BufferedWriter out) {
        this.out = out;
    }

    /** Emits a TRADE event. */
    void trade(long seq, String symbol, long buyId, long sellId, long price, long qty) throws IOException {
        out.write("TRADE " + seq + " " + symbol + " " + buyId + " " + sellId + " " + price + " " + qty);
        out.newLine();
    }

    /** Emits a single-reason order status line (CANCELLED, REJECTED, ERR). */
    void status(String verb, long orderId, String reason) throws IOException {
        out.write(verb + " " + orderId + " " + reason);
        out.newLine();
    }

    /** Emits a simple order event line (TRIGGERED, MODIFIED). */
    void event(String verb, long orderId) throws IOException {
        out.write(verb + " " + orderId);
        out.newLine();
    }

    /** Emits a preformatted query response line. */
    void line(String text) throws IOException {
        out.write(text);
        out.newLine();
    }

    /** Flushes buffered output. */
    void flush() throws IOException {
        out.flush();
    }
}

/** Stateless FOK fillability simulator that preserves all book state. */
final class FokSimulator {
    private FokSimulator() {}

    /** Returns true if an incoming FOK order can be completely filled without mutating state. */
    static boolean canFill(SymbolBook book, OrderSpec spec, long price, long qty) {
        long rem = qty;
        for (Map.Entry<Long, PriceLevel> entry : book.oppositeMap(spec.side()).entrySet()) {
            if (!pricesCross(spec.side(), price, entry.getKey())) {
                break;
            }
            rem = simulateLevel(entry.getValue(), spec, rem);
            if (rem <= 0L) {
                return rem == 0L;
            }
        }
        return rem == 0L;
    }

    private static long simulateLevel(PriceLevel level, OrderSpec spec, long rem) {
        Deque<SimEntry> queue = new ArrayDeque<>(level.orders.size());
        for (RestingOrder order : level.orders) {
            queue.addLast(new SimEntry(order));
        }
        long remaining = rem;
        while (remaining > 0L && !queue.isEmpty()) {
            SimEntry entry = queue.pollFirst();
            if (entry.account.equals(spec.account()) && spec.stp() != StpMode.NONE) {
                if (spec.stp() == StpMode.CANCEL_NEWEST) {
                    return -1L;
                }
                continue;
            }
            remaining = applySimFill(queue, entry, remaining);
        }
        return remaining;
    }

    private static long applySimFill(Deque<SimEntry> queue, SimEntry entry, long rem) {
        long fill = Math.min(rem, entry.visible);
        entry.visible -= fill;
        if (entry.visible == 0L && entry.hidden > 0L) {
            long nextVis = Math.min(entry.display, entry.hidden);
            entry.visible = nextVis;
            entry.hidden -= nextVis;
            queue.addLast(entry);
        }
        return rem - fill;
    }

    private static boolean pricesCross(Side side, long incomingPrice, long restingPrice) {
        return side == Side.BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }
}

/** Monotonic 1-based sequence counter. */
final class SequenceCounter {
    private long value;

    /** Advances and returns the next sequence number. */
    long next() {
        return ++value;
    }
}

/** Shared state registry for books, active orders, risk, and global sequences. */
final class OrderRegistry {
    final RiskLedger risk = new RiskLedger();
    final EventWriter writer;
    final Map<String, SymbolBook> books = new HashMap<>();
    final Map<Long, RestingOrder> restingById = new HashMap<>();
    final Map<Long, StopOrder> stopsById = new HashMap<>();
    final SequenceCounter tradeSeq = new SequenceCounter();
    final SequenceCounter prioSeq = new SequenceCounter();

    /** Creates an empty order registry writing events to the given writer. */
    OrderRegistry(EventWriter writer) {
        this.writer = writer;
    }

    /** Returns or creates the order book for a symbol. */
    SymbolBook bookFor(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    /** Registers a resting order on its book and in the risk ledger. */
    void addResting(RestingOrder order) {
        bookFor(order.spec.symbol()).addResting(order);
        restingById.put(order.spec.orderId(), order);
        risk.add(order.spec.account(), order.notional());
    }

    /** Removes a resting order from its book, lookup map, and risk ledger. */
    void removeResting(RestingOrder order) {
        restingById.remove(order.spec.orderId());
        bookFor(order.spec.symbol()).removeResting(order);
        risk.release(order.spec.account(), order.notional());
    }

    /** Registers a pending stop order on its book and in the risk ledger. */
    void addStop(StopOrder stop) {
        bookFor(stop.spec().symbol()).stops.add(stop);
        stopsById.put(stop.spec().orderId(), stop);
        risk.add(stop.spec().account(), stop.notional());
    }

    /** Cancels an active resting or pending stop order by ID, returning true if found. */
    boolean cancelById(long orderId) {
        RestingOrder resting = restingById.get(orderId);
        if (resting != null) {
            removeResting(resting);
            return true;
        }
        StopOrder stop = stopsById.remove(orderId);
        if (stop != null) {
            bookFor(stop.spec().symbol()).stops.remove(stop);
            risk.release(stop.spec().account(), stop.notional());
            return true;
        }
        return false;
    }
}

/** Executes aggressive price-time matching, iceberg replenishment, and stop cascades. */
final class OrderMatcher {
    private final OrderRegistry reg;

    /** Creates a matcher backed by the given registry. */
    OrderMatcher(OrderRegistry reg) {
        this.reg = reg;
    }

    /** Runs aggressive matching for an incoming order and cascades any triggered stops. */
    void matchAndCascade(SymbolBook book, OrderSpec spec, long price, long qty) throws IOException {
        TradeRange range = executeAggressive(book, spec, price, qty);
        if (range.hasTrades()) {
            cascadeStops(book, range);
        }
    }

    private TradeRange executeAggressive(SymbolBook book, OrderSpec spec, long price, long qty) throws IOException {
        long incomingPrio = reg.prioSeq.next();
        TradeRange range = new TradeRange();
        long rem = matchLoop(book, spec, price, qty, range);
        if (rem > 0L) {
            handleRemainder(spec, price, rem, incomingPrio);
        }
        return range;
    }

    private long matchLoop(SymbolBook book, OrderSpec spec, long price, long qty, TradeRange range) throws IOException {
        long rem = qty;
        TreeMap<Long, PriceLevel> opp = book.oppositeMap(spec.side());
        while (rem > 0L && !opp.isEmpty()) {
            Map.Entry<Long, PriceLevel> best = opp.firstEntry();
            if (!canCross(spec, price, best.getKey())) {
                break;
            }
            RestingOrder maker = best.getValue().peek();
            if (isSelfTrade(spec, maker)) {
                if (spec.stp() == StpMode.CANCEL_NEWEST) {
                    reg.writer.status("CANCELLED", spec.orderId(), "STP");
                    return -1L;
                }
                reg.removeResting(maker);
                reg.writer.status("CANCELLED", maker.spec.orderId(), "STP");
                continue;
            }
            rem -= executeFill(book, best.getValue(), spec, maker, rem, range);
        }
        return rem;
    }

    private long executeFill(
        SymbolBook book,
        PriceLevel level,
        OrderSpec taker,
        RestingOrder maker,
        long rem,
        TradeRange range
    ) throws IOException {
        long fillQty = Math.min(rem, maker.visibleQty);
        long execPrice = maker.price;
        long buyId = taker.side() == Side.BUY ? taker.orderId() : maker.spec.orderId();
        long sellId = taker.side() == Side.SELL ? taker.orderId() : maker.spec.orderId();
        reg.writer.trade(reg.tradeSeq.next(), book.symbol, buyId, sellId, execPrice, fillQty);
        book.stats.recordTrade(execPrice, fillQty);
        range.record(execPrice);
        level.adjustVisible(maker, -fillQty);
        reg.risk.release(maker.spec.account(), fillQty * maker.price);
        settleMaker(book, level, maker);
        return fillQty;
    }

    private void settleMaker(SymbolBook book, PriceLevel level, RestingOrder maker) {
        if (maker.visibleQty > 0L) {
            return;
        }
        if (maker.hiddenQty > 0L) {
            level.replenish(maker, reg.prioSeq.next());
            return;
        }
        reg.restingById.remove(maker.spec.orderId());
        book.removeResting(maker);
    }

    private void handleRemainder(OrderSpec spec, long price, long rem, long prio) throws IOException {
        if (spec.type() == OrderType.IOC) {
            reg.writer.status("CANCELLED", spec.orderId(), "IOC");
            return;
        }
        if (spec.type() == OrderType.MARKET) {
            reg.writer.status("CANCELLED", spec.orderId(), "MARKET_UNFILLED");
            return;
        }
        long vis = spec.type() == OrderType.ICEBERG ? Math.min(spec.displayQty(), rem) : rem;
        reg.addResting(new RestingOrder(spec, price, vis, rem - vis, prio));
    }

    private void cascadeStops(SymbolBook book, TradeRange initialRange) throws IOException {
        Deque<StopOrder> queue = new ArrayDeque<>();
        enqueueTriggered(book, initialRange, queue);
        while (!queue.isEmpty()) {
            StopOrder stop = queue.pollFirst();
            reg.writer.event("TRIGGERED", stop.spec().orderId());
            reg.risk.release(stop.spec().account(), stop.notional());
            TradeRange nextRange = executeAggressive(book, stop.toLimitSpec(), stop.limitPrice(), stop.qty());
            if (nextRange.hasTrades()) {
                enqueueTriggered(book, nextRange, queue);
            }
        }
    }

    private void enqueueTriggered(SymbolBook book, TradeRange range, Deque<StopOrder> queue) {
        for (StopOrder stop : book.stops.popTriggered(range)) {
            reg.stopsById.remove(stop.spec().orderId());
            queue.addLast(stop);
        }
    }

    private static boolean canCross(OrderSpec spec, long incomingPrice, long restingPrice) {
        if (spec.type() == OrderType.MARKET) {
            return true;
        }
        return spec.side() == Side.BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }

    private static boolean isSelfTrade(OrderSpec taker, RestingOrder maker) {
        return taker.stp() != StpMode.NONE && taker.account().equals(maker.spec.account());
    }
}

/** Command coordinator for risk, order placement, cancellation, modification, and queries. */
final class OrderBookEngine {
    private final OrderRegistry reg;
    private final OrderMatcher matcher;

    /** Creates an order book engine writing events to the given writer. */
    OrderBookEngine(EventWriter writer) {
        this.reg = new OrderRegistry(writer);
        this.matcher = new OrderMatcher(reg);
    }

    /** Sets the risk limit for an account. */
    void setRisk(String account, long maxNotional) {
        reg.risk.setLimit(account, maxNotional);
    }

    /** Handles a PLACE command. */
    void place(OrderRequest req) throws IOException {
        OrderSpec spec = req.spec();
        if (requiresRiskCheck(spec.type()) && reg.risk.wouldExceed(spec.account(), req.qty() * req.price())) {
            reg.writer.status("REJECTED", spec.orderId(), "RISK_LIMIT");
            return;
        }
        SymbolBook book = reg.bookFor(spec.symbol());
        if (spec.type() == OrderType.STOP_LIMIT) {
            reg.addStop(new StopOrder(spec, req.price(), req.extra(), req.qty(), reg.prioSeq.next()));
            return;
        }
        if (spec.type() == OrderType.FOK && !FokSimulator.canFill(book, spec, req.price(), req.qty())) {
            reg.writer.status("REJECTED", spec.orderId(), "FOK_UNFILLABLE");
            return;
        }
        matcher.matchAndCascade(book, spec, req.price(), req.qty());
    }

    /** Handles a CANCEL command. */
    void cancel(long orderId) throws IOException {
        boolean removed = reg.cancelById(orderId);
        reg.writer.status(removed ? "CANCELLED" : "ERR", orderId, removed ? "USER" : "NOT_FOUND");
    }

    /** Handles a MODIFY command. */
    void modify(long orderId, long newPrice, long newQty) throws IOException {
        RestingOrder order = reg.restingById.get(orderId);
        if (order == null) {
            reg.writer.status("ERR", orderId, "NOT_MODIFIABLE");
            return;
        }
        long deltaNotional = newQty * newPrice - order.notional();
        if (reg.risk.wouldExceed(order.spec.account(), deltaNotional)) {
            reg.writer.status("REJECTED", orderId, "RISK_LIMIT");
            return;
        }
        reg.writer.event("MODIFIED", orderId);
        if (newPrice == order.price && newQty <= order.totalQty()) {
            modifyInPlace(order, newQty, deltaNotional);
            return;
        }
        rematchModified(order, newPrice, newQty);
    }

    /** Handles a BOOK query. */
    void queryBook(String symbol, int depth) throws IOException {
        SymbolBook book = reg.books.get(symbol);
        String line = book == null ? "BOOK " + symbol + " BIDS NONE ASKS NONE" : book.formatBook(depth);
        reg.writer.line(line);
    }

    /** Handles a STATS query. */
    void queryStats(String symbol) throws IOException {
        SymbolBook book = reg.books.get(symbol);
        if (book == null) {
            reg.writer.line("STATS " + symbol + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        reg.writer.line(book.stats.format(symbol, book.openCount, book.stops.count()));
    }

    private void modifyInPlace(RestingOrder order, long newQty, long deltaNotional) {
        SymbolBook book = reg.bookFor(order.spec.symbol());
        PriceLevel level = book.sideMap(order.spec.side()).get(order.price);
        long oldVis = order.visibleQty;
        long newVis = order.spec.type() == OrderType.ICEBERG ? Math.min(oldVis, newQty) : newQty;
        order.hiddenQty = newQty - newVis;
        level.adjustVisible(order, newVis - oldVis);
        reg.risk.add(order.spec.account(), deltaNotional);
    }

    private void rematchModified(RestingOrder order, long newPrice, long newQty) throws IOException {
        SymbolBook book = reg.bookFor(order.spec.symbol());
        reg.removeResting(order);
        matcher.matchAndCascade(book, order.spec, newPrice, newQty);
    }

    private static boolean requiresRiskCheck(OrderType type) {
        return type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT;
    }
}
```

## Model: `gemini-neon-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2246.7 ms | **Stress Time:** 467.5 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3017.1 ms | **Stress Time:** 597.8 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Entry point for the Aegis Limit Order Book and Continuous Clearing Engine.
 */
public class Solution {

    /**
     * Reads commands from stdin and writes deterministic engine output to stdout.
     *
     * @param args command-line arguments (unused)
     * @throws IOException if an I/O error occurs
     */
    public static void main(String[] args) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
                BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(System.out))) {
            CommandProcessor processor = new CommandProcessor(new ClearingEngine(new EventWriter(writer)));
            processor.processStream(reader);
            writer.flush();
        }
    }
}

/** Order side in the limit order book. */
enum Side {
    BUY,
    SELL;

    /** Returns the opposite side of the book. */
    Side opposite() {
        return this == BUY ? SELL : BUY;
    }

    /** Returns true if a resting order on this side crosses an incoming order. */
    boolean crossesIncoming(long restingPrice, long incomingPrice, boolean isMarket) {
        if (isMarket) {
            return true;
        }
        return this == SELL ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }
}

/** Supported order execution types. */
enum OrderType {
    LIMIT,
    MARKET,
    IOC,
    FOK,
    ICEBERG,
    STOP_LIMIT;

    /** Returns true if this order type is subject to pre-trade open-notional risk checks. */
    boolean requiresRiskCheck() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }

    /** Returns true if unfilled remainder rests on the order book. */
    boolean restsOnBook() {
        return this == LIMIT || this == ICEBERG;
    }
}

/** Self-trade prevention mode. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Lifecycle state of a tracked order. */
enum OrderState {
    PENDING_STOP,
    RESTING,
    INACTIVE
}

/** Immutable identity of an order. */
record OrderIdentity(long id, String account, String symbol, Side side) {}

/** Immutable execution policy of an order. */
record OrderPolicy(OrderType type, long displayQty, long stopPrice, StpMode stp) {}

/** Price range executed during a single matching step. */
record PriceRange(long minPrice, long maxPrice, boolean traded) {
    static final PriceRange EMPTY = new PriceRange(Long.MAX_VALUE, Long.MIN_VALUE, false);

    /** Returns an expanded range including the given execution price. */
    PriceRange include(long execPrice) {
        if (!traded) {
            return new PriceRange(execPrice, execPrice, true);
        }
        return new PriceRange(Math.min(minPrice, execPrice), Math.max(maxPrice, execPrice), true);
    }
}

/** Incoming order parameters parsed from a PLACE command. */
record PlaceRequest(OrderIdentity identity, OrderPolicy policy, long price, long qty) {}

/** Mutable order entity tracked across pending stops and resting book levels. */
final class Order {
    final OrderIdentity identity;
    final OrderPolicy policy;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    OrderState state;

    /** Creates an order with initial visible quantity and inactive state. */
    Order(OrderIdentity identity, OrderPolicy policy, long price, long qty) {
        this.identity = identity;
        this.policy = policy;
        this.price = price;
        this.visibleQty = qty;
        this.hiddenQty = 0;
        this.prio = 0;
        this.state = OrderState.INACTIVE;
    }

    /** Returns the total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns the total remaining notional value at this order's limit price. */
    long remainingNotional() {
        return totalQty() * price;
    }

    /** Prepares this order to rest on the book with the given remaining quantity. */
    void prepareToRest(long remQty) {
        if (policy.type() == OrderType.ICEBERG) {
            this.visibleQty = Math.min(policy.displayQty(), remQty);
            this.hiddenQty = remQty - this.visibleQty;
        } else {
            this.visibleQty = remQty;
            this.hiddenQty = 0;
        }
        this.state = OrderState.RESTING;
    }

    /** Creates a triggered LIMIT order copy preserving identity, price, quantity, and STP mode. */
    Order asTriggeredLimit() {
        OrderPolicy limitPolicy = new OrderPolicy(OrderType.LIMIT, 0, 0, policy.stp());
        return new Order(identity, limitPolicy, price, totalQty());
    }

    /** Returns true if matching this incoming order against resting triggers self-trade prevention. */
    boolean triggersStpWith(Order resting) {
        return policy.stp() != StpMode.NONE
                && identity.account().equals(resting.identity.account());
    }
}

/** Single price level maintaining strict FIFO order and aggregated visible volume. */
final class PriceLevel {
    final long price;
    final LinkedHashSet<Order> orders = new LinkedHashSet<>();
    long totalVisibleQty;

    /** Creates an empty price level at the specified price. */
    PriceLevel(long price) {
        this.price = price;
    }

    /** Appends an order to the back of this level's FIFO queue. */
    void add(Order order) {
        orders.add(order);
        totalVisibleQty += order.visibleQty;
    }

    /** Removes an order from this level and subtracts its visible quantity. */
    void remove(Order order) {
        if (orders.remove(order)) {
            totalVisibleQty -= order.visibleQty;
        }
    }

    /** Returns the highest-priority (front) order at this price level. */
    Order first() {
        return orders.getFirst();
    }

    /** Applies a fill to the front order and updates aggregated visible volume. */
    void reduceVisible(Order order, long fillQty) {
        order.visibleQty -= fillQty;
        totalVisibleQty -= fillQty;
    }

    /** Replenishes a resting iceberg order and moves it to the back of this level. */
    void replenishIceberg(Order order, long newPrio) {
        long slice = Math.min(order.policy.displayQty(), order.hiddenQty);
        order.visibleQty = slice;
        order.hiddenQty -= slice;
        order.prio = newPrio;
        orders.remove(order);
        orders.add(order);
        totalVisibleQty += slice;
    }

    /** Shrinks an order's quantities in place while preserving its FIFO position. */
    void shrinkInPlace(Order order, long newQty) {
        long newVisible = order.policy.type() == OrderType.ICEBERG
                ? Math.min(order.visibleQty, newQty)
                : newQty;
        totalVisibleQty += newVisible - order.visibleQty;
        order.visibleQty = newVisible;
        order.hiddenQty = newQty - newVisible;
    }

    /** Returns true if no orders remain at this price level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** One side (BIDS or ASKS) of a symbol's resting limit order book. */
final class SideBook {
    final Side side;
    final TreeMap<Long, PriceLevel> levels;
    int openCount;

    /** Creates a side book ordered by best price first. */
    SideBook(Side side) {
        this.side = side;
        this.levels = side == Side.BUY
                ? new TreeMap<>(Comparator.reverseOrder())
                : new TreeMap<>();
    }

    /** Inserts a resting order into its price level. */
    void addOrder(Order order) {
        PriceLevel level = levels.computeIfAbsent(order.price, PriceLevel::new);
        level.add(order);
        openCount++;
    }

    /** Removes a resting order from its price level and prunes empty levels. */
    void removeOrder(Order order) {
        PriceLevel level = levels.get(order.price);
        if (level == null) {
            return;
        }
        level.remove(order);
        openCount--;
        if (level.isEmpty()) {
            levels.remove(order.price);
        }
    }

    /** Returns the best price level, or null if empty. */
    PriceLevel bestLevel() {
        return levels.isEmpty() ? null : levels.firstEntry().getValue();
    }

    /** Formats up to depth visible price levels for the BOOK query. */
    void formatDepth(int depth, StringBuilder out) {
        if (depth <= 0 || levels.isEmpty()) {
            out.append("NONE");
            return;
        }
        int count = 0;
        for (PriceLevel level : levels.values()) {
            if (count > 0) {
                out.append(',');
            }
            out.append(level.price).append(':').append(level.totalVisibleQty);
            count++;
            if (count >= depth) {
                break;
            }
        }
    }
}

/** Pending STOP_LIMIT orders for a single symbol, indexed by trigger price. */
final class StopBook {
    private static final Comparator<Order> BUY_STOP_ORDER = Comparator
            .comparingLong((Order o) -> o.policy.stopPrice())
            .thenComparingLong(o -> o.prio);

    private static final Comparator<Order> SELL_STOP_ORDER = Comparator
            .comparingLong((Order o) -> o.policy.stopPrice()).reversed()
            .thenComparingLong(o -> o.prio);

    final TreeSet<Order> buyStops = new TreeSet<>(BUY_STOP_ORDER);
    final TreeSet<Order> sellStops = new TreeSet<>(SELL_STOP_ORDER);

    /** Adds a pending STOP_LIMIT order to the appropriate trigger index. */
    void add(Order order) {
        treeFor(order.identity.side()).add(order);
    }

    /** Removes a pending STOP_LIMIT order from its trigger index. */
    void remove(Order order) {
        treeFor(order.identity.side()).remove(order);
    }

    /** Removes and returns all stops triggered by the given execution price range, sorted by prio. */
    List<Order> drainTriggered(PriceRange range) {
        List<Order> triggered = new ArrayList<>();
        drainSide(buyStops, range.maxPrice(), true, triggered);
        drainSide(sellStops, range.minPrice(), false, triggered);
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        return triggered;
    }

    /** Returns the total count of pending stops on this symbol. */
    int size() {
        return buyStops.size() + sellStops.size();
    }

    private TreeSet<Order> treeFor(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }

    private void drainSide(TreeSet<Order> tree, long bound, boolean isBuy, List<Order> out) {
        while (!tree.isEmpty()) {
            Order first = tree.first();
            long stopPrice = first.policy.stopPrice();
            boolean shouldTrigger = isBuy ? stopPrice <= bound : stopPrice >= bound;
            if (!shouldTrigger) {
                break;
            }
            tree.pollFirst();
            out.add(first);
        }
    }
}

/** Per-symbol trade statistics accumulator. */
final class SymbolStats {
    long tradeCount;
    long totalVol;
    long totalNotional;
    long lastTradePrice;

    /** Records an executed trade into the symbol's cumulative statistics. */
    void recordTrade(long execPrice, long fillQty) {
        tradeCount++;
        totalVol += fillQty;
        totalNotional += fillQty * execPrice;
        lastTradePrice = execPrice;
    }

    /** Formats the STATS output line for this symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String lastStr = tradeCount == 0 ? "NONE" : Long.toString(lastTradePrice);
        return "STATS " + symbol
                + " TRADES " + tradeCount
                + " VOL " + totalVol
                + " NOTIONAL " + totalNotional
                + " LAST " + lastStr
                + " OPEN " + openCount
                + " STOPS " + stopCount;
    }
}

/** Container grouping both book sides, pending stops, and trade statistics for one symbol. */
final class SymbolBook {
    final String symbol;
    final SideBook bids = new SideBook(Side.BUY);
    final SideBook asks = new SideBook(Side.SELL);
    final StopBook stops = new StopBook();
    final SymbolStats stats = new SymbolStats();

    /** Creates an empty order book for the specified symbol. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the SideBook for the given side. */
    SideBook side(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite SideBook for the given side. */
    SideBook opposite(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Returns the total number of active resting orders across both sides. */
    int openCount() {
        return bids.openCount + asks.openCount;
    }

    /** Formats the BOOK L2 snapshot line up to the requested depth. */
    String formatBook(int depth) {
        StringBuilder sb = new StringBuilder(64);
        sb.append("BOOK ").append(symbol).append(" BIDS ");
        bids.formatDepth(depth, sb);
        sb.append(" ASKS ");
        asks.formatDepth(depth, sb);
        return sb.toString();
    }

    /** Formats the STATS line for this symbol. */
    String formatStats() {
        return stats.format(symbol, openCount(), stops.size());
    }
}

/** Pre-trade open-notional risk ledger per account. */
final class RiskLedger {
    private final Map<String, Long> maxNotionals = new HashMap<>();
    private final Map<String, Long> openNotionals = new HashMap<>();

    /** Sets or updates the maximum open notional limit for an account. */
    void setLimit(String account, long limit) {
        maxNotionals.put(account, limit);
    }

    /** Returns true if adding deltaNotional respects the account's configured cap. */
    boolean canAdd(String account, long deltaNotional) {
        return canModify(account, 0L, deltaNotional);
    }

    /** Returns true if replacing oldNotional with newNotional respects the account's cap. */
    boolean canModify(String account, long oldNotional, long newNotional) {
        Long cap = maxNotionals.get(account);
        if (cap == null) {
            return true;
        }
        long base = openNotionals.getOrDefault(account, 0L) - oldNotional;
        return base <= cap && newNotional <= cap - base;
    }

    /** Adds resting or pending notional exposure for an account. */
    void add(String account, long deltaNotional) {
        if (deltaNotional > 0) {
            openNotionals.merge(account, deltaNotional, Long::sum);
        }
    }

    /** Releases notional exposure for an account. */
    void release(String account, long deltaNotional) {
        if (deltaNotional > 0) {
            openNotionals.merge(account, -deltaNotional, Long::sum);
        }
    }
}

/** Lightweight mutable slice used during side-effect-free FOK simulation. */
final class SimSlice {
    final String account;
    long visibleQty;
    long hiddenQty;
    final long displayQty;

    /** Copies the simulation-relevant fields of a resting order. */
    SimSlice(Order order) {
        this.account = order.identity.account();
        this.visibleQty = order.visibleQty;
        this.hiddenQty = order.hiddenQty;
        this.displayQty = order.policy.displayQty();
    }

    /** Replenishes visible quantity from hidden reserve if available. */
    boolean replenish() {
        if (hiddenQty <= 0) {
            return false;
        }
        long slice = Math.min(displayQty, hiddenQty);
        visibleQty = slice;
        hiddenQty -= slice;
        return true;
    }
}

/** Pure, side-effect-free Fill-or-Kill fillability simulator. */
final class FokSimulator {

    /** Returns true if the incoming FOK order can be completely filled without mutating state. */
    static boolean canFill(SideBook oppositeBook, PlaceRequest request) {
        long rem = request.qty();
        for (PriceLevel level : oppositeBook.levels.values()) {
            if (!oppositeBook.side.crossesIncoming(level.price, request.price(), false)) {
                break;
            }
            rem = simulateLevel(level, request, rem);
            if (rem <= 0) {
                return rem == 0;
            }
        }
        return false;
    }

    private static long simulateLevel(PriceLevel level, PlaceRequest request, long rem) {
        Deque<SimSlice> queue = buildQueue(level);
        String account = request.identity().account();
        StpMode stp = request.policy().stp();
        while (rem > 0 && !queue.isEmpty()) {
            SimSlice top = queue.pollFirst();
            if (top.account.equals(account) && stp != StpMode.NONE) {
                if (stp == StpMode.CANCEL_NEWEST) {
                    return -1;
                }
                continue;
            }
            rem = consumeSlice(queue, top, rem);
        }
        return rem;
    }

    private static Deque<SimSlice> buildQueue(PriceLevel level) {
        Deque<SimSlice> queue = new ArrayDeque<>(level.orders.size());
        for (Order order : level.orders) {
            queue.addLast(new SimSlice(order));
        }
        return queue;
    }

    private static long consumeSlice(Deque<SimSlice> queue, SimSlice top, long rem) {
        long fill = Math.min(rem, top.visibleQty);
        top.visibleQty -= fill;
        if (top.visibleQty == 0 && top.replenish()) {
            queue.addLast(top);
        }
        return rem - fill;
    }
}

/** Buffered output formatter for engine events and query responses. */
final class EventWriter {
    private final BufferedWriter writer;

    /** Creates an event writer backed by the given BufferedWriter. */
    EventWriter(BufferedWriter writer) {
        this.writer = writer;
    }

    /** Emits a raw formatted line. */
    void line(String text) throws IOException {
        writer.write(text);
        writer.newLine();
    }

    /** Emits a TRADE execution line. */
    void trade(long seq, String symbol, long buyId, long sellId, long price, long qty) throws IOException {
        writer.write("TRADE ");
        writer.write(Long.toString(seq));
        writer.write(' ');
        writer.write(symbol);
        writer.write(' ');
        writer.write(Long.toString(buyId));
        writer.write(' ');
        writer.write(Long.toString(sellId));
        writer.write(' ');
        writer.write(Long.toString(price));
        writer.write(' ');
        writer.write(Long.toString(qty));
        writer.newLine();
    }

    /** Emits a REJECTED event line. */
    void rejected(long orderId, String reason) throws IOException {
        emitCode("REJECTED ", orderId, reason);
    }

    /** Emits a CANCELLED event line. */
    void cancelled(long orderId, String reason) throws IOException {
        emitCode("CANCELLED ", orderId, reason);
    }

    /** Emits an ERR event line. */
    void error(long orderId, String reason) throws IOException {
        emitCode("ERR ", orderId, reason);
    }

    /** Emits a TRIGGERED event line. */
    void triggered(long orderId) throws IOException {
        emitSingle("TRIGGERED ", orderId);
    }

    /** Emits a MODIFIED event line. */
    void modified(long orderId) throws IOException {
        emitSingle("MODIFIED ", orderId);
    }

    private void emitCode(String prefix, long orderId, String reason) throws IOException {
        writer.write(prefix);
        writer.write(Long.toString(orderId));
        writer.write(' ');
        writer.write(reason);
        writer.newLine();
    }

    private void emitSingle(String prefix, long orderId) throws IOException {
        writer.write(prefix);
        writer.write(Long.toString(orderId));
        writer.newLine();
    }
}

/** Monotonic global sequence generator for trades and time-priority tokens. */
final class SequenceClock {
    private long tradeSeq;
    private long prioSeq;

    /** Returns the next 1-based global trade sequence number. */
    long nextTradeSeq() {
        return ++tradeSeq;
    }

    /** Returns the next 1-based global priority sequence number. */
    long nextPrio() {
        return ++prioSeq;
    }
}

/** Outcome of running Step D matching for a single incoming order. */
record MatchOutcome(long remainingQty, boolean cancelledByStp, PriceRange tradeRange) {}

/** Core price-time matching, post-match resting, and BFS stop-trigger execution. */
final class MatchingKernel {
    private final SequenceClock clock;
    private final RiskLedger risk;
    private final Map<Long, Order> activeOrders;
    private final EventWriter out;

    /** Creates a matching kernel sharing engine state and event output. */
    MatchingKernel(SequenceClock clock, RiskLedger risk, Map<Long, Order> activeOrders, EventWriter out) {
        this.clock = clock;
        this.risk = risk;
        this.activeOrders = activeOrders;
        this.out = out;
    }

    /** Executes aggressive matching, post-match handling, and BFS stop trigger cascade. */
    void executeWithCascade(SymbolBook book, Order incoming) throws IOException {
        PriceRange initialRange = matchAndHandleRemainder(book, incoming);
        if (initialRange.traded()) {
            runStopCascade(book, initialRange);
        }
    }

    private PriceRange matchAndHandleRemainder(SymbolBook book, Order incoming) throws IOException {
        incoming.prio = clock.nextPrio();
        MatchOutcome outcome = runMatchingLoop(book, incoming);
        if (outcome.remainingQty() > 0 && !outcome.cancelledByStp()) {
            handleRemainder(book, incoming, outcome.remainingQty());
        }
        return outcome.tradeRange();
    }

    private MatchOutcome runMatchingLoop(SymbolBook book, Order incoming) throws IOException {
        SideBook opposite = book.opposite(incoming.identity.side());
        boolean isMarket = incoming.policy.type() == OrderType.MARKET;
        long rem = incoming.visibleQty;
        PriceRange range = PriceRange.EMPTY;

        while (rem > 0) {
            PriceLevel best = opposite.bestLevel();
            if (best == null || !opposite.side.crossesIncoming(best.price, incoming.price, isMarket)) {
                break;
            }
            Order resting = best.first();
            if (incoming.triggersStpWith(resting)) {
                if (incoming.policy.stp() == StpMode.CANCEL_NEWEST) {
                    out.cancelled(incoming.identity.id(), "STP");
                    return new MatchOutcome(rem, true, range);
                }
                cancelRestingForStp(opposite, resting);
                continue;
            }
            long fillQty = Math.min(rem, resting.visibleQty);
            executeFill(book, incoming, resting, fillQty);
            rem -= fillQty;
            range = range.include(resting.price);
        }
        return new MatchOutcome(rem, false, range);
    }

    private void cancelRestingForStp(SideBook opposite, Order resting) throws IOException {
        opposite.removeOrder(resting);
        deactivateAndRelease(resting);
        out.cancelled(resting.identity.id(), "STP");
    }

    private void deactivateAndRelease(Order order) {
        activeOrders.remove(order.identity.id());
        order.state = OrderState.INACTIVE;
        risk.release(order.identity.account(), order.remainingNotional());
    }

    private void executeFill(SymbolBook book, Order incoming, Order resting, long fillQty) throws IOException {
        SideBook opposite = book.opposite(incoming.identity.side());
        PriceLevel level = opposite.bestLevel();
        long execPrice = resting.price;
        long buyId = incoming.identity.side() == Side.BUY ? incoming.identity.id() : resting.identity.id();
        long sellId = incoming.identity.side() == Side.BUY ? resting.identity.id() : incoming.identity.id();
        out.trade(clock.nextTradeSeq(), book.symbol, buyId, sellId, execPrice, fillQty);
        book.stats.recordTrade(execPrice, fillQty);
        level.reduceVisible(resting, fillQty);
        risk.release(resting.identity.account(), fillQty * resting.price);
        finishRestingFill(opposite, level, resting);
    }

    private void finishRestingFill(SideBook opposite, PriceLevel level, Order resting) {
        if (resting.visibleQty > 0) {
            return;
        }
        if (resting.hiddenQty > 0) {
            level.replenishIceberg(resting, clock.nextPrio());
            return;
        }
        opposite.removeOrder(resting);
        activeOrders.remove(resting.identity.id());
        resting.state = OrderState.INACTIVE;
    }

    private void handleRemainder(SymbolBook book, Order incoming, long rem) throws IOException {
        OrderType type = incoming.policy.type();
        if (type.restsOnBook()) {
            incoming.prepareToRest(rem);
            book.side(incoming.identity.side()).addOrder(incoming);
            activeOrders.put(incoming.identity.id(), incoming);
            risk.add(incoming.identity.account(), rem * incoming.price);
        } else if (type == OrderType.IOC) {
            out.cancelled(incoming.identity.id(), "IOC");
        } else if (type == OrderType.MARKET) {
            out.cancelled(incoming.identity.id(), "MARKET_UNFILLED");
        }
    }

    private void runStopCascade(SymbolBook book, PriceRange initialRange) throws IOException {
        Deque<Order> queue = new ArrayDeque<>();
        enqueueTriggered(book, initialRange, queue);
        while (!queue.isEmpty()) {
            Order stop = queue.pollFirst();
            deactivateAndRelease(stop);
            out.triggered(stop.identity.id());
            PriceRange nextRange = matchAndHandleRemainder(book, stop.asTriggeredLimit());
            if (nextRange.traded()) {
                enqueueTriggered(book, nextRange, queue);
            }
        }
    }

    private void enqueueTriggered(SymbolBook book, PriceRange range, Deque<Order> queue) {
        for (Order stop : book.stops.drainTriggered(range)) {
            queue.addLast(stop);
        }
    }
}

/** Multi-symbol clearing engine coordinating risk, order books, and lifecycle commands. */
final class ClearingEngine {
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, Order> activeOrders = new HashMap<>();
    private final RiskLedger risk = new RiskLedger();
    private final SequenceClock clock = new SequenceClock();
    private final EventWriter out;
    private final MatchingKernel matcher;

    /** Creates a clearing engine writing events to the given EventWriter. */
    ClearingEngine(EventWriter out) {
        this.out = out;
        this.matcher = new MatchingKernel(clock, risk, activeOrders, out);
    }

    /** Sets or updates an account's open-notional risk cap. */
    void handleRisk(String account, long maxNotional) {
        risk.setLimit(account, maxNotional);
    }

    /** Processes a PLACE command across risk check, stop submission, FOK check, and matching. */
    void handlePlace(PlaceRequest request) throws IOException {
        OrderPolicy policy = request.policy();
        OrderIdentity id = request.identity();
        if (policy.type().requiresRiskCheck() && !risk.canAdd(id.account(), request.qty() * request.price())) {
            out.rejected(id.id(), "RISK_LIMIT");
            return;
        }
        SymbolBook book = bookFor(id.symbol());
        if (policy.type() == OrderType.STOP_LIMIT) {
            submitStopOrder(book, request);
            return;
        }
        if (policy.type() == OrderType.FOK && !FokSimulator.canFill(book.opposite(id.side()), request)) {
            out.rejected(id.id(), "FOK_UNFILLABLE");
            return;
        }
        matcher.executeWithCascade(book, new Order(id, policy, request.price(), request.qty()));
    }

    /** Cancels an active resting order or pending STOP_LIMIT order. */
    void handleCancel(long orderId) throws IOException {
        Order order = activeOrders.remove(orderId);
        if (order == null) {
            out.error(orderId, "NOT_FOUND");
            return;
        }
        SymbolBook book = bookFor(order.identity.symbol());
        if (order.state == OrderState.PENDING_STOP) {
            book.stops.remove(order);
        } else {
            book.side(order.identity.side()).removeOrder(order);
        }
        order.state = OrderState.INACTIVE;
        risk.release(order.identity.account(), order.remainingNotional());
        out.cancelled(orderId, "USER");
    }

    /** Modifies price and quantity of an active resting LIMIT or ICEBERG order. */
    void handleModify(long orderId, long newPrice, long newQty) throws IOException {
        Order order = activeOrders.get(orderId);
        if (order == null || order.state != OrderState.RESTING) {
            out.error(orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldNotional = order.remainingNotional();
        long newNotional = newQty * newPrice;
        if (!risk.canModify(order.identity.account(), oldNotional, newNotional)) {
            out.rejected(orderId, "RISK_LIMIT");
            return;
        }
        out.modified(orderId);
        risk.release(order.identity.account(), oldNotional);
        applyModify(order, newPrice, newQty, newNotional);
    }

    /** Emits the visible L2 order book snapshot for a symbol. */
    void handleBook(String symbol, int depth) throws IOException {
        SymbolBook book = books.get(symbol);
        String line = book == null
                ? "BOOK " + symbol + " BIDS NONE ASKS NONE"
                : book.formatBook(depth);
        out.line(line);
    }

    /** Emits cumulative trade and open-order statistics for a symbol. */
    void handleStats(String symbol) throws IOException {
        SymbolBook book = books.get(symbol);
        String line = book == null
                ? "STATS " + symbol + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0"
                : book.formatStats();
        out.line(line);
    }

    private SymbolBook bookFor(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    private void submitStopOrder(SymbolBook book, PlaceRequest request) {
        Order order = new Order(request.identity(), request.policy(), request.price(), request.qty());
        order.prio = clock.nextPrio();
        order.state = OrderState.PENDING_STOP;
        book.stops.add(order);
        activeOrders.put(order.identity.id(), order);
        risk.add(order.identity.account(), request.qty() * request.price());
    }

    private void applyModify(Order order, long newPrice, long newQty, long newNotional) throws IOException {
        SymbolBook book = bookFor(order.identity.symbol());
        SideBook sideBook = book.side(order.identity.side());
        if (newPrice == order.price && newQty <= order.totalQty()) {
            sideBook.levels.get(order.price).shrinkInPlace(order, newQty);
            risk.add(order.identity.account(), newNotional);
            return;
        }
        sideBook.removeOrder(order);
        activeOrders.remove(order.identity.id());
        order.state = OrderState.INACTIVE;
        Order replacement = new Order(order.identity, order.policy, newPrice, newQty);
        matcher.executeWithCascade(book, replacement);
    }
}

/** Parses whitespace-delimited command lines and dispatches them to the ClearingEngine. */
final class CommandProcessor {
    private final ClearingEngine engine;

    /** Creates a command processor targeting the given ClearingEngine. */
    CommandProcessor(ClearingEngine engine) {
        this.engine = engine;
    }

    /** Reads and executes commands until END or EOF. */
    void processStream(BufferedReader reader) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            StringTokenizer tok = new StringTokenizer(line);
            if (!tok.hasMoreTokens()) {
                continue;
            }
            String cmd = tok.nextToken();
            if ("END".equals(cmd)) {
                break;
            }
            dispatch(cmd, tok);
        }
    }

    private void dispatch(String cmd, StringTokenizer tok) throws IOException {
        switch (cmd) {
            case "RISK" -> engine.handleRisk(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "PLACE" -> engine.handlePlace(parsePlace(tok));
            case "CANCEL" -> engine.handleCancel(Long.parseLong(tok.nextToken()));
            case "MODIFY" -> engine.handleModify(
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()));
            case "BOOK" -> engine.handleBook(tok.nextToken(), Integer.parseInt(tok.nextToken()));
            case "STATS" -> engine.handleStats(tok.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }

    private PlaceRequest parsePlace(StringTokenizer tok) {
        long orderId = Long.parseLong(tok.nextToken());
        String account = tok.nextToken();
        String symbol = tok.nextToken();
        Side side = Side.valueOf(tok.nextToken());
        OrderType type = OrderType.valueOf(tok.nextToken());
        long price = Long.parseLong(tok.nextToken());
        long qty = Long.parseLong(tok.nextToken());
        long extra = Long.parseLong(tok.nextToken());
        StpMode stp = StpMode.valueOf(tok.nextToken());
        long displayQty = type == OrderType.ICEBERG ? extra : 0;
        long stopPrice = type == OrderType.STOP_LIMIT ? extra : 0;
        return new PlaceRequest(
                new OrderIdentity(orderId, account, symbol, side),
                new OrderPolicy(type, displayQty, stopPrice, stp),
                price,
                qty);
    }
}
```
