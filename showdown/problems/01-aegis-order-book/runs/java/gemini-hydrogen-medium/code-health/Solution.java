import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Entry point for the Aegis Limit Order Book and Continuous Clearing Engine.
 */
public class Solution {

    /**
     * Reads order-book commands from standard input until END or EOF and writes outputs to stdout.
     *
     * @param args command-line arguments (unused)
     * @throws IOException if reading from standard input fails
     */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        EventLog log = new EventLog(new StringBuilder(1 << 16));
        EngineState state = new EngineState(log);
        CommandProcessor processor = new CommandProcessor(state);
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("END".equals(trimmed)) {
                break;
            }
            processor.processLine(trimmed);
        }
        System.out.print(log.render());
    }
}

/** Order side. */
enum Side {
    BUY, SELL
}

/** Supported order types. */
enum OrderType {
    LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT
}

/** Self-trade prevention mode. */
enum StpMode {
    NONE, CANCEL_NEWEST, CANCEL_OLDEST
}

/** Immutable specification of a submitted order. */
record OrderSpec(
        long id,
        String account,
        String symbol,
        Side side,
        OrderType type,
        StpMode stp,
        long extra) {
}

/** Incoming order pricing and reservation context for matching. */
record MatchRequest(OrderSpec spec, long price, long qty, boolean preReserved) {
}

/** Simulated iceberg slice used during non-mutating FOK fillability checks. */
record SimSlice(String account, long visible, long hidden, long display) {
}

/** Buffered formatter for all clearing engine stdout events. */
final class EventLog {
    private final StringBuilder out;

    /** Creates an event log backed by the given buffer. */
    EventLog(StringBuilder out) {
        this.out = out;
    }

    /** Appends a TRADE event line. */
    void trade(long seq, String symbol, long buyId, long sellId, long execPrice, long fillQty) {
        out.append("TRADE ").append(seq).append(' ').append(symbol).append(' ')
                .append(buyId).append(' ').append(sellId).append(' ')
                .append(execPrice).append(' ').append(fillQty).append('\n');
    }

    /** Appends a simple two-token order event such as TRIGGERED or MODIFIED. */
    void orderEvent(String event, long orderId) {
        out.append(event).append(' ').append(orderId).append('\n');
    }

    /** Appends a three-token order event with a reason or error code. */
    void orderReason(String event, long orderId, String reason) {
        out.append(event).append(' ').append(orderId).append(' ').append(reason).append('\n');
    }

    /** Appends a BOOK snapshot line. */
    void book(String symbol, String bids, String asks) {
        out.append("BOOK ").append(symbol)
                .append(" BIDS ").append(bids)
                .append(" ASKS ").append(asks).append('\n');
    }

    /** Appends a STATS summary line. */
    void stats(String symbol, SymbolStats s, int open, int stops) {
        out.append("STATS ").append(symbol)
                .append(" TRADES ").append(s.tradeCount)
                .append(" VOL ").append(s.totalVol)
                .append(" NOTIONAL ").append(s.totalNotional)
                .append(" LAST ").append(s.lastPriceText())
                .append(" OPEN ").append(open)
                .append(" STOPS ").append(stops).append('\n');
    }

    /** Returns the full accumulated output text. */
    String render() {
        return out.toString();
    }
}

/** Monotonic global sequence generator for priorities and trade IDs. */
final class SequenceGen {
    private long nextPrio = 1L;
    private long nextTradeSeq = 1L;

    /** Allocates the next global monotonic priority sequence number. */
    long nextPrio() {
        return nextPrio++;
    }

    /** Allocates the next global monotonic trade sequence number. */
    long nextTradeSeq() {
        return nextTradeSeq++;
    }
}

/** Price range of trades executed during a single matching pass. */
final class TradeRange {
    long minPrice = Long.MAX_VALUE;
    long maxPrice = Long.MIN_VALUE;
    boolean anyTrade = false;

    /** Records an executed trade price into this range. */
    void record(long price) {
        anyTrade = true;
        if (price < minPrice) {
            minPrice = price;
        }
        if (price > maxPrice) {
            maxPrice = price;
        }
    }
}

/** Mutable state of a resting or pending order. */
final class Order {
    final OrderSpec spec;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean active;

    /** Creates an active order with initial price, visible/hidden quantities, and priority. */
    Order(OrderSpec spec, long price, long visibleQty, long hiddenQty, long prio) {
        this.spec = spec;
        this.price = price;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
        this.prio = prio;
        this.active = true;
    }

    /** Returns total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }
}

/** Single price level holding orders in FIFO time-priority order. */
final class PriceLevel {
    final long price;
    long totalVisibleQty;
    final LinkedHashMap<Long, Order> orders = new LinkedHashMap<>();

    /** Creates an empty price level for the given limit price. */
    PriceLevel(long price) {
        this.price = price;
    }

    /** Appends an order to the tail of this price level. */
    void addOrder(Order order) {
        orders.put(order.spec.id(), order);
        totalVisibleQty += order.visibleQty;
    }

    /** Removes an order from this price level and updates visible volume. */
    void removeOrder(Order order) {
        Order removed = orders.remove(order.spec.id());
        if (removed != null) {
            totalVisibleQty -= removed.visibleQty;
        }
    }

    /** Adjusts the visible quantity of an existing order in this level. */
    void adjustVisible(Order order, long newVisible) {
        totalVisibleQty += (newVisible - order.visibleQty);
        order.visibleQty = newVisible;
    }

    /** Returns the highest-priority (oldest) order at this price level. */
    Order firstOrder() {
        return orders.values().iterator().next();
    }

    /** Returns true if no orders remain at this price level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** One side (bids or asks) of a symbol's limit book and pending stop orders. */
final class SideBook {
    final boolean isBid;
    final TreeMap<Long, PriceLevel> levels;
    final TreeMap<Long, LinkedHashMap<Long, Order>> stops = new TreeMap<>();

    /** Creates a side book ordered descending for bids or ascending for asks. */
    SideBook(boolean isBid) {
        this.isBid = isBid;
        this.levels = isBid ? new TreeMap<>(Comparator.reverseOrder()) : new TreeMap<>();
    }

    /** Returns the best price level, or null if empty. */
    PriceLevel bestLevel() {
        Map.Entry<Long, PriceLevel> entry = levels.firstEntry();
        return entry == null ? null : entry.getValue();
    }

    /** Adds a resting order to its limit price level. */
    void addResting(Order order) {
        PriceLevel level = levels.computeIfAbsent(order.price, PriceLevel::new);
        level.addOrder(order);
    }

    /** Removes a resting order from its limit price level, pruning empty levels. */
    void removeResting(Order order) {
        PriceLevel level = levels.get(order.price);
        if (level == null) {
            return;
        }
        level.removeOrder(order);
        if (level.isEmpty()) {
            levels.remove(order.price);
        }
    }

    /** Registers a pending stop order at its stop trigger price. */
    void addStop(Order order) {
        stops.computeIfAbsent(order.spec.extra(), k -> new LinkedHashMap<>())
                .put(order.spec.id(), order);
    }

    /** Removes a pending stop order from its stop trigger bucket. */
    void removeStop(Order order) {
        LinkedHashMap<Long, Order> bucket = stops.get(order.spec.extra());
        if (bucket == null) {
            return;
        }
        bucket.remove(order.spec.id());
        if (bucket.isEmpty()) {
            stops.remove(order.spec.extra());
        }
    }

    /** Drains all pending stops triggered by the given trade price range, sorted by prio. */
    List<Order> drainTriggeredStops(TradeRange range) {
        NavigableMap<Long, LinkedHashMap<Long, Order>> sub = isBid
                ? stops.headMap(range.maxPrice, true)
                : stops.tailMap(range.minPrice, true);
        if (sub.isEmpty()) {
            return List.of();
        }
        List<Order> triggered = new ArrayList<>();
        Iterator<Map.Entry<Long, LinkedHashMap<Long, Order>>> it = sub.entrySet().iterator();
        while (it.hasNext()) {
            triggered.addAll(it.next().getValue().values());
            it.remove();
        }
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        return triggered;
    }

    /** Formats up to depth visible price levels for BOOK output. */
    String formatDepth(int depth) {
        if (depth <= 0 || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (PriceLevel level : levels.values()) {
            if (level.totalVisibleQty <= 0) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.totalVisibleQty);
            count++;
            if (count == depth) {
                break;
            }
        }
        return count == 0 ? "NONE" : sb.toString();
    }
}

/** Per-symbol trade statistics. */
final class SymbolStats {
    long tradeCount;
    long totalVol;
    long totalNotional;
    Long lastPrice;

    /** Updates cumulative statistics for an executed trade. */
    void recordTrade(long execPrice, long fillQty) {
        tradeCount++;
        totalVol += fillQty;
        totalNotional += fillQty * execPrice;
        lastPrice = execPrice;
    }

    /** Returns the formatted last trade price or NONE. */
    String lastPriceText() {
        return lastPrice == null ? "NONE" : Long.toString(lastPrice);
    }
}

/** Complete order book and statistics for a single trading symbol. */
final class SymbolBook {
    final String symbol;
    final SideBook bids = new SideBook(true);
    final SideBook asks = new SideBook(false);
    final SymbolStats stats = new SymbolStats();

    /** Creates an empty book for the given symbol. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the book side matching the given order side. */
    SideBook side(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite book side for matching against the given side. */
    SideBook opposite(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Counts total active resting orders across both sides. */
    int openCount() {
        return countOrders(bids) + countOrders(asks);
    }

    /** Counts total pending stop orders across both sides. */
    int stopCount() {
        return countStops(bids) + countStops(asks);
    }

    private static int countOrders(SideBook book) {
        int total = 0;
        for (PriceLevel level : book.levels.values()) {
            total += level.orders.size();
        }
        return total;
    }

    private static int countStops(SideBook book) {
        int total = 0;
        for (LinkedHashMap<Long, Order> bucket : book.stops.values()) {
            total += bucket.size();
        }
        return total;
    }
}

/** Pre-trade open-notional risk tracker across all accounts. */
final class AccountRisk {
    private final Map<String, Long> limits = new HashMap<>();
    private final Map<String, Long> openNotionals = new HashMap<>();

    /** Sets or updates the maximum open-notional limit for an account. */
    void setLimit(String account, long maxNotional) {
        limits.put(account, maxNotional);
    }

    /** Returns true if adding deltaNotional stays within the account's limit. */
    boolean canAdd(String account, long deltaNotional) {
        return canReplace(account, 0L, deltaNotional);
    }

    /** Returns true if replacing oldNotional with newNotional stays within the account's limit. */
    boolean canReplace(String account, long oldNotional, long newNotional) {
        Long limit = limits.get(account);
        if (limit == null) {
            return true;
        }
        long afterRelease = openNotionals.getOrDefault(account, 0L) - oldNotional;
        return afterRelease <= limit && newNotional <= limit - afterRelease;
    }

    /** Adds notional exposure to an account. */
    void add(String account, long notional) {
        if (notional > 0) {
            openNotionals.merge(account, notional, Long::sum);
        }
    }

    /** Releases notional exposure from an account. */
    void release(String account, long notional) {
        if (notional > 0) {
            openNotionals.merge(account, -notional, Long::sum);
        }
    }
}

/** Shared mutable engine state passed across matching, stop cascade, and command handlers. */
final class EngineState {
    final AccountRisk risk = new AccountRisk();
    final Map<String, SymbolBook> books = new HashMap<>();
    final Map<Long, Order> restingOrders = new HashMap<>();
    final Map<Long, Order> pendingStops = new HashMap<>();
    final SequenceGen seq = new SequenceGen();
    final EventLog log;

    /** Creates engine state writing formatted events to the given event log. */
    EngineState(EventLog log) {
        this.log = log;
    }

    /** Returns or creates the symbol book for the given symbol. */
    SymbolBook bookFor(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    /** Registers an active resting order on its symbol book and risk ledger. */
    void addRestingOrder(Order order, boolean addRisk) {
        bookFor(order.spec.symbol()).side(order.spec.side()).addResting(order);
        restingOrders.put(order.spec.id(), order);
        if (addRisk) {
            risk.add(order.spec.account(), order.totalQty() * order.price);
        }
    }

    /** Registers a pending stop order on its symbol book and risk ledger. */
    void addPendingStop(Order stop) {
        bookFor(stop.spec.symbol()).side(stop.spec.side()).addStop(stop);
        pendingStops.put(stop.spec.id(), stop);
        risk.add(stop.spec.account(), stop.totalQty() * stop.price);
    }
}

/** Non-mutating FOK fillability simulator. */
final class FokChecker {
    private final EngineState state;

    /** Creates a FOK checker bound to the engine state. */
    FokChecker(EngineState state) {
        this.state = state;
    }

    /** Returns true if an incoming FOK order can be completely filled without mutating state. */
    boolean canFill(OrderSpec spec, long price, long qty) {
        SymbolBook book = state.books.get(spec.symbol());
        if (book == null) {
            return false;
        }
        SideBook opposite = book.opposite(spec.side());
        long rem = qty;
        for (PriceLevel level : opposite.levels.values()) {
            if (!OrderMatcher.priceCrosses(spec.side(), OrderType.FOK, price, level.price)) {
                break;
            }
            rem = simulateLevel(level, spec, rem);
            if (rem <= 0) {
                return rem == 0;
            }
        }
        return false;
    }

    private long simulateLevel(PriceLevel level, OrderSpec spec, long rem) {
        Deque<SimSlice> replenished = new ArrayDeque<>();
        for (Order resting : level.orders.values()) {
            SimSlice slice = new SimSlice(
                    resting.spec.account(), resting.visibleQty, resting.hiddenQty, resting.spec.extra());
            rem = simulateSlice(slice, spec, rem, replenished);
            if (rem <= 0) {
                return rem;
            }
        }
        while (!replenished.isEmpty()) {
            rem = simulateSlice(replenished.pollFirst(), spec, rem, replenished);
            if (rem <= 0) {
                return rem;
            }
        }
        return rem;
    }

    private long simulateSlice(
            SimSlice slice,
            OrderSpec incoming,
            long rem,
            Deque<SimSlice> replenished) {
        if (incoming.account().equals(slice.account()) && incoming.stp() != StpMode.NONE) {
            return incoming.stp() == StpMode.CANCEL_NEWEST ? -1L : rem;
        }
        long fill = Math.min(rem, slice.visible());
        long nextRem = rem - fill;
        if (nextRem > 0 && slice.visible() - fill == 0 && slice.hidden() > 0) {
            long nextVis = Math.min(slice.display(), slice.hidden());
            replenished.addLast(new SimSlice(
                    slice.account(), nextVis, slice.hidden() - nextVis, slice.display()));
        }
        return nextRem;
    }
}

/** Core price-time priority matcher, STP handler, and remainder processor. */
final class OrderMatcher {
    private final EngineState state;

    /** Creates an order matcher operating on the shared engine state. */
    OrderMatcher(EngineState state) {
        this.state = state;
    }

    /** Returns true if an incoming price crosses a resting opposite price. */
    static boolean priceCrosses(Side side, OrderType type, long incomingPrice, long restingPrice) {
        if (type == OrderType.MARKET) {
            return true;
        }
        return side == Side.BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }

    /** Executes aggressive matching and remainder handling for an accepted order. */
    TradeRange execute(MatchRequest req) {
        SymbolBook book = state.bookFor(req.spec().symbol());
        SideBook opposite = book.opposite(req.spec().side());
        TradeRange range = new TradeRange();
        long rem = req.qty();

        while (rem > 0) {
            PriceLevel best = opposite.bestLevel();
            if (best == null || !priceCrosses(req.spec().side(), req.spec().type(), req.price(), best.price)) {
                break;
            }
            long nextRem = matchAgainstBest(book, opposite, best.firstOrder(), req, rem, range);
            if (nextRem < 0) {
                return range;
            }
            rem = nextRem;
        }

        if (rem > 0) {
            handleRemainder(req, rem);
        }
        return range;
    }

    private long matchAgainstBest(
            SymbolBook book,
            SideBook opposite,
            Order resting,
            MatchRequest req,
            long rem,
            TradeRange range) {
        if (isSelfTrade(req.spec(), resting)) {
            if (req.spec().stp() == StpMode.CANCEL_NEWEST) {
                handleCancelNewest(req, rem);
                return -1L;
            }
            cancelRestingStp(opposite, resting);
            return rem;
        }
        long fill = Math.min(rem, resting.visibleQty);
        applyFill(book, req, resting, fill);
        range.record(resting.price);
        handleRestingPostFill(opposite, resting);
        return rem - fill;
    }

    private static boolean isSelfTrade(OrderSpec incoming, Order resting) {
        return incoming.account().equals(resting.spec.account()) && incoming.stp() != StpMode.NONE;
    }

    private void handleCancelNewest(MatchRequest req, long rem) {
        if (req.preReserved()) {
            state.risk.release(req.spec().account(), rem * req.price());
        }
        state.log.orderReason("CANCELLED", req.spec().id(), "STP");
    }

    private void cancelRestingStp(SideBook opposite, Order resting) {
        opposite.removeResting(resting);
        state.restingOrders.remove(resting.spec.id());
        resting.active = false;
        state.risk.release(resting.spec.account(), resting.totalQty() * resting.price);
        state.log.orderReason("CANCELLED", resting.spec.id(), "STP");
    }

    private void applyFill(SymbolBook book, MatchRequest req, Order resting, long fill) {
        OrderSpec incoming = req.spec();
        long seq = state.seq.nextTradeSeq();
        long buyId = incoming.side() == Side.BUY ? incoming.id() : resting.spec.id();
        long sellId = incoming.side() == Side.SELL ? incoming.id() : resting.spec.id();
        long execPrice = resting.price;

        state.log.trade(seq, book.symbol, buyId, sellId, execPrice, fill);
        book.stats.recordTrade(execPrice, fill);
        state.risk.release(resting.spec.account(), fill * resting.price);
        if (req.preReserved()) {
            state.risk.release(incoming.account(), fill * req.price());
        }
        PriceLevel level = book.opposite(incoming.side()).levels.get(execPrice);
        if (level != null) {
            level.adjustVisible(resting, resting.visibleQty - fill);
        }
    }

    private void handleRestingPostFill(SideBook opposite, Order resting) {
        if (resting.visibleQty > 0) {
            return;
        }
        opposite.removeResting(resting);
        if (resting.hiddenQty > 0) {
            long nextVis = Math.min(resting.spec.extra(), resting.hiddenQty);
            resting.visibleQty = nextVis;
            resting.hiddenQty -= nextVis;
            resting.prio = state.seq.nextPrio();
            opposite.addResting(resting);
        } else {
            state.restingOrders.remove(resting.spec.id());
            resting.active = false;
        }
    }

    private void handleRemainder(MatchRequest req, long rem) {
        OrderSpec spec = req.spec();
        if (spec.type() == OrderType.IOC) {
            state.log.orderReason("CANCELLED", spec.id(), "IOC");
            return;
        }
        if (spec.type() == OrderType.MARKET) {
            state.log.orderReason("CANCELLED", spec.id(), "MARKET_UNFILLED");
            return;
        }
        long vis = spec.type() == OrderType.ICEBERG ? Math.min(spec.extra(), rem) : rem;
        Order resting = new Order(spec, req.price(), vis, rem - vis, state.seq.nextPrio());
        state.addRestingOrder(resting, !req.preReserved());
    }
}

/** Breadth-first STOP_LIMIT trigger cascade processor. */
final class StopActivator {
    private final EngineState state;
    private final OrderMatcher matcher;

    /** Creates a stop activator using the given state and matcher. */
    StopActivator(EngineState state, OrderMatcher matcher) {
        this.state = state;
        this.matcher = matcher;
    }

    /** Triggers all pending stops on the symbol in BFS order starting from initialRange. */
    void cascade(String symbol, TradeRange initialRange) {
        if (!initialRange.anyTrade) {
            return;
        }
        SymbolBook book = state.books.get(symbol);
        if (book == null) {
            return;
        }
        Deque<Order> queue = new ArrayDeque<>();
        enqueueTriggered(book, initialRange, queue);
        while (!queue.isEmpty()) {
            Order stop = queue.pollFirst();
            state.pendingStops.remove(stop.spec.id());
            stop.active = false;
            state.log.orderEvent("TRIGGERED", stop.spec.id());
            state.seq.nextPrio();
            OrderSpec limitSpec = new OrderSpec(
                    stop.spec.id(), stop.spec.account(), stop.spec.symbol(),
                    stop.spec.side(), OrderType.LIMIT, stop.spec.stp(), 0L);
            TradeRange nextRange = matcher.execute(
                    new MatchRequest(limitSpec, stop.price, stop.totalQty(), true));
            if (nextRange.anyTrade) {
                enqueueTriggered(book, nextRange, queue);
            }
        }
    }

    private void enqueueTriggered(SymbolBook book, TradeRange range, Deque<Order> queue) {
        List<Order> triggered = new ArrayList<>();
        triggered.addAll(book.bids.drainTriggeredStops(range));
        triggered.addAll(book.asks.drainTriggeredStops(range));
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        queue.addAll(triggered);
    }
}

/** Handles mutating order lifecycle commands: PLACE, CANCEL, and MODIFY. */
final class OrderCommandHandler {
    private final EngineState state;
    private final FokChecker fokChecker;
    private final OrderMatcher matcher;
    private final StopActivator stopActivator;

    /** Creates an order command handler wired to the engine state. */
    OrderCommandHandler(EngineState state) {
        this.state = state;
        this.fokChecker = new FokChecker(state);
        this.matcher = new OrderMatcher(state);
        this.stopActivator = new StopActivator(state, matcher);
    }

    /** Handles a PLACE command. */
    void handlePlace(String[] t) {
        OrderSpec spec = new OrderSpec(
                Long.parseLong(t[1]), t[2], t[3],
                Side.valueOf(t[4]), OrderType.valueOf(t[5]),
                StpMode.valueOf(t[9]), Long.parseLong(t[8]));
        long price = Long.parseLong(t[6]);
        long qty = Long.parseLong(t[7]);

        if (requiresRiskCheck(spec.type()) && !state.risk.canAdd(spec.account(), qty * price)) {
            state.log.orderReason("REJECTED", spec.id(), "RISK_LIMIT");
            return;
        }
        if (spec.type() == OrderType.STOP_LIMIT) {
            submitStopLimit(spec, price, qty);
            return;
        }
        if (spec.type() == OrderType.FOK && !fokChecker.canFill(spec, price, qty)) {
            state.log.orderReason("REJECTED", spec.id(), "FOK_UNFILLABLE");
            return;
        }
        state.seq.nextPrio();
        TradeRange range = matcher.execute(new MatchRequest(spec, price, qty, false));
        stopActivator.cascade(spec.symbol(), range);
    }

    private static boolean requiresRiskCheck(OrderType type) {
        return type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT;
    }

    private void submitStopLimit(OrderSpec spec, long price, long qty) {
        Order stop = new Order(spec, price, qty, 0L, state.seq.nextPrio());
        state.addPendingStop(stop);
    }

    /** Handles a CANCEL command. */
    void handleCancel(String[] t) {
        long orderId = Long.parseLong(t[1]);
        if (cancelFromMap(state.restingOrders, orderId, false)
                || cancelFromMap(state.pendingStops, orderId, true)) {
            return;
        }
        state.log.orderReason("ERR", orderId, "NOT_FOUND");
    }

    private boolean cancelFromMap(Map<Long, Order> map, long orderId, boolean isStop) {
        Order order = map.remove(orderId);
        if (order == null) {
            return false;
        }
        SideBook sideBook = state.bookFor(order.spec.symbol()).side(order.spec.side());
        if (isStop) {
            sideBook.removeStop(order);
        } else {
            sideBook.removeResting(order);
        }
        order.active = false;
        state.risk.release(order.spec.account(), order.totalQty() * order.price);
        state.log.orderReason("CANCELLED", order.spec.id(), "USER");
        return true;
    }

    /** Handles a MODIFY command. */
    void handleModify(String[] t) {
        long orderId = Long.parseLong(t[1]);
        long newPrice = Long.parseLong(t[2]);
        long newQty = Long.parseLong(t[3]);
        Order order = state.restingOrders.get(orderId);
        if (order == null || !order.active) {
            state.log.orderReason("ERR", orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldQty = order.totalQty();
        long oldNotional = oldQty * order.price;
        long newNotional = newQty * newPrice;
        if (!state.risk.canReplace(order.spec.account(), oldNotional, newNotional)) {
            state.log.orderReason("REJECTED", orderId, "RISK_LIMIT");
            return;
        }
        state.log.orderEvent("MODIFIED", orderId);
        state.risk.release(order.spec.account(), oldNotional);
        if (newPrice == order.price && newQty <= oldQty) {
            modifyInPlace(order, newQty, newNotional);
        } else {
            modifyWithReset(order, newPrice, newQty);
        }
    }

    private void modifyInPlace(Order order, long newQty, long newNotional) {
        long newVis = order.spec.type() == OrderType.ICEBERG
                ? Math.min(order.visibleQty, newQty)
                : newQty;
        long newHid = newQty - newVis;
        SymbolBook book = state.bookFor(order.spec.symbol());
        PriceLevel level = book.side(order.spec.side()).levels.get(order.price);
        if (level != null) {
            level.adjustVisible(order, newVis);
        } else {
            order.visibleQty = newVis;
        }
        order.hiddenQty = newHid;
        state.risk.add(order.spec.account(), newNotional);
    }

    private void modifyWithReset(Order order, long newPrice, long newQty) {
        SymbolBook book = state.bookFor(order.spec.symbol());
        book.side(order.spec.side()).removeResting(order);
        state.restingOrders.remove(order.spec.id());
        order.active = false;
        state.seq.nextPrio();
        TradeRange range = matcher.execute(new MatchRequest(order.spec, newPrice, newQty, false));
        stopActivator.cascade(order.spec.symbol(), range);
    }
}

/** Handles RISK configuration and read-only BOOK/STATS queries. */
final class QueryCommandHandler {
    private final EngineState state;

    /** Creates a query/risk handler wired to the engine state. */
    QueryCommandHandler(EngineState state) {
        this.state = state;
    }

    /** Handles a RISK command. */
    void handleRisk(String[] t) {
        state.risk.setLimit(t[1], Long.parseLong(t[2]));
    }

    /** Handles a BOOK query command. */
    void handleBook(String[] t) {
        String symbol = t[1];
        int depth = Integer.parseInt(t[2]);
        SymbolBook book = state.books.get(symbol);
        String bids = book == null ? "NONE" : book.bids.formatDepth(depth);
        String asks = book == null ? "NONE" : book.asks.formatDepth(depth);
        state.log.book(symbol, bids, asks);
    }

    /** Handles a STATS query command. */
    void handleStats(String[] t) {
        String symbol = t[1];
        SymbolBook book = state.books.get(symbol);
        SymbolStats stats = book == null ? new SymbolStats() : book.stats;
        int open = book == null ? 0 : book.openCount();
        int stops = book == null ? 0 : book.stopCount();
        state.log.stats(symbol, stats, open, stops);
    }
}

/** Top-level command dispatcher. */
final class CommandProcessor {
    private final OrderCommandHandler orderHandler;
    private final QueryCommandHandler queryHandler;

    /** Creates a command processor wired to the given engine state. */
    CommandProcessor(EngineState state) {
        this.orderHandler = new OrderCommandHandler(state);
        this.queryHandler = new QueryCommandHandler(state);
    }

    /** Parses and executes a single trimmed non-empty command line. */
    void processLine(String line) {
        String[] tokens = line.split("\\s+");
        switch (tokens[0]) {
            case "RISK" -> queryHandler.handleRisk(tokens);
            case "PLACE" -> orderHandler.handlePlace(tokens);
            case "CANCEL" -> orderHandler.handleCancel(tokens);
            case "MODIFY" -> orderHandler.handleModify(tokens);
            case "BOOK" -> queryHandler.handleBook(tokens);
            case "STATS" -> queryHandler.handleStats(tokens);
            default -> throw new IllegalArgumentException("Unknown command: " + tokens[0]);
        }
    }
}
