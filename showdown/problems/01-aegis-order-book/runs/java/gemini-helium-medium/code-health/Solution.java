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
