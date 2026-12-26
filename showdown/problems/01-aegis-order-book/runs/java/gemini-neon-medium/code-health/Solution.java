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
