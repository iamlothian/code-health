import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.function.LongPredicate;

/** Entry point for the Aegis limit order book and continuous clearing engine. */
public class Solution {
    /** Reads commands from stdin, executes them, and writes all events to stdout. */
    public static void main(String[] args) throws IOException {
        CommandDispatcher dispatcher = new CommandDispatcher();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank() && !dispatcher.dispatch(line)) {
                    break;
                }
            }
        }
        System.out.print(dispatcher.output());
    }
}

/** Side of an order or book. */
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
    STOP_LIMIT;

    /** True when the order type can reserve notional via resting or pending stop. */
    boolean checksRisk() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }

    /** True when unfilled remainder may rest on the book. */
    boolean canRest() {
        return this == LIMIT || this == ICEBERG;
    }
}

/** Self-trade prevention policy. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Lifecycle phase of an order instance. */
enum OrderPhase {
    INCOMING,
    RESTING,
    PENDING_STOP,
    CLOSED
}

/** Immutable parsed fields for a PLACE command. */
record OrderSpec(
        long orderId,
        String account,
        String symbol,
        Side side,
        OrderType type,
        long price,
        long qty,
        long extra,
        StpMode stp) {

    /** Parses a PLACE command token array into an OrderSpec. */
    static OrderSpec parse(String[] tokens) {
        return new OrderSpec(
                Long.parseLong(tokens[1]),
                tokens[2],
                tokens[3],
                Side.valueOf(tokens[4]),
                OrderType.valueOf(tokens[5]),
                Long.parseLong(tokens[6]),
                Long.parseLong(tokens[7]),
                Long.parseLong(tokens[8]),
                StpMode.valueOf(tokens[9]));
    }

    /** Returns display quantity for iceberg orders, or full quantity otherwise. */
    long displayQty() {
        return type == OrderType.ICEBERG ? extra : qty;
    }

    /** Returns the notional amount reserved by this order at submission. */
    long notional() {
        return qty * price;
    }

    /** Returns a copy of this spec with updated price and quantity. */
    OrderSpec withPriceQty(long newPrice, long newQty) {
        return new OrderSpec(orderId, account, symbol, side, type, newPrice, newQty, extra, stp);
    }

    /** Returns an equivalent LIMIT order spec (used when a STOP_LIMIT triggers). */
    OrderSpec asLimit() {
        return new OrderSpec(orderId, account, symbol, side, OrderType.LIMIT, price, qty, 0L, stp);
    }
}

/** Tracks execution summary for a single matching step. */
final class MatchOutcome {
    private int tradeCount;
    private long minPrice = Long.MAX_VALUE;
    private long maxPrice = Long.MIN_VALUE;
    private boolean cancelledNewest;

    /** Records an executed trade price. */
    void recordTrade(long price) {
        tradeCount++;
        if (price < minPrice) {
            minPrice = price;
        }
        if (price > maxPrice) {
            maxPrice = price;
        }
    }

    /** Marks the incoming order as terminated by CANCEL_NEWEST STP. */
    void markCancelledNewest() {
        cancelledNewest = true;
    }

    /** True if at least one trade executed. */
    boolean hasTrades() {
        return tradeCount > 0;
    }

    /** True if incoming order was cancelled by CANCEL_NEWEST STP. */
    boolean isCancelledNewest() {
        return cancelledNewest;
    }

    /** Minimum executed trade price. */
    long minPrice() {
        return minPrice;
    }

    /** Maximum executed trade price. */
    long maxPrice() {
        return maxPrice;
    }
}

/** Mutable state for an active, pending, or incoming order. */
final class Order {
    final OrderSpec spec;
    long prio;
    long visibleQty;
    long hiddenQty;
    boolean active = true;
    boolean notionalReserved;
    OrderPhase phase = OrderPhase.INCOMING;

    /** Constructs an order from an immutable specification and initial priority. */
    Order(OrderSpec spec, long prio) {
        this.spec = spec;
        this.prio = prio;
        this.visibleQty = spec.qty();
    }

    /** Returns total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns remaining notional value for this order. */
    long remainingNotional() {
        return totalQty() * spec.price();
    }

    /** Converts remaining quantity into resting visible and hidden slices. */
    void prepareToRest() {
        long rem = visibleQty;
        if (spec.type() == OrderType.ICEBERG) {
            visibleQty = Math.min(spec.displayQty(), rem);
            hiddenQty = rem - visibleQty;
        } else {
            visibleQty = rem;
            hiddenQty = 0;
        }
        phase = OrderPhase.RESTING;
    }

    /** Replenishes visible slice from hidden reserve, returning true if replenished. */
    boolean replenish(long newPrio) {
        if (hiddenQty <= 0) {
            return false;
        }
        long ref = Math.min(spec.displayQty(), hiddenQty);
        visibleQty = ref;
        hiddenQty -= ref;
        prio = newPrio;
        return true;
    }

    /** Applies a priority-preserving quantity reduction on a resting order. */
    long shrinkInPlace(long newQty) {
        long oldVisible = visibleQty;
        if (spec.type() == OrderType.ICEBERG) {
            visibleQty = Math.min(oldVisible, newQty);
            hiddenQty = newQty - visibleQty;
        } else {
            visibleQty = newQty;
            hiddenQty = 0;
        }
        return oldVisible - visibleQty;
    }
}

/** FIFO queue of resting orders sharing a single price level. */
final class PriceLevel {
    final long price;
    final Deque<Order> queue = new ArrayDeque<>();
    long visibleTotal;

    /** Creates an empty price level. */
    PriceLevel(long price) {
        this.price = price;
    }

    /** Appends an active resting order to the back of this level. */
    void addBack(Order order) {
        queue.addLast(order);
        visibleTotal += order.visibleQty;
    }

    /** Peeks the front active order, discarding inactive entries first. */
    Order peekLive() {
        while (!queue.isEmpty() && !queue.peekFirst().active) {
            queue.pollFirst();
        }
        return queue.peekFirst();
    }

    /** Pops the front active order from the queue. */
    Order pollLive() {
        peekLive();
        return queue.pollFirst();
    }

    /** Adjusts the cached visible quantity at this level. */
    void adjustVisible(long delta) {
        visibleTotal += delta;
    }

    /** True when no visible liquidity remains at this level. */
    boolean isEmpty() {
        return visibleTotal <= 0;
    }
}

/** Sorted collection of price levels for one side of a symbol's book. */
final class BookSide {
    private final Side side;
    private final TreeMap<Long, PriceLevel> levels;

    /** Creates a book side sorted in price-priority order. */
    BookSide(Side side) {
        this.side = side;
        this.levels = side == Side.BUY
                ? new TreeMap<>(Comparator.reverseOrder())
                : new TreeMap<>();
    }

    /** Adds a resting order to its price level. */
    void add(Order order) {
        levels.computeIfAbsent(order.spec.price(), PriceLevel::new).addBack(order);
    }

    /** Removes a resting order lazily and prunes its level if empty. */
    void deactivate(Order order) {
        order.active = false;
        order.phase = OrderPhase.CLOSED;
        PriceLevel level = levels.get(order.spec.price());
        if (level == null) {
            return;
        }
        level.adjustVisible(-order.visibleQty);
        pruneIfEmpty(level);
    }

    /** Adjusts visible total for a resting order whose quantity shrank in place. */
    void adjustVisible(long price, long delta) {
        PriceLevel level = levels.get(price);
        if (level != null) {
            level.adjustVisible(delta);
        }
    }

    /** Removes a level from the map if it has no remaining visible liquidity. */
    void pruneIfEmpty(PriceLevel level) {
        if (level.isEmpty()) {
            levels.remove(level.price);
        }
    }

    /** Returns the best price level, or null if the side is empty. */
    PriceLevel bestLevel() {
        while (!levels.isEmpty()) {
            PriceLevel level = levels.firstEntry().getValue();
            if (!level.isEmpty() && level.peekLive() != null) {
                return level;
            }
            levels.pollFirstEntry();
        }
        return null;
    }

    /** True when an incoming order crosses a resting level at {@code levelPrice}. */
    boolean crosses(OrderSpec incoming, long levelPrice) {
        if (incoming.type() == OrderType.MARKET) {
            return true;
        }
        return side == Side.SELL
                ? levelPrice <= incoming.price()
                : levelPrice >= incoming.price();
    }

    /** Returns all price levels in priority order for read-only iteration. */
    Iterable<PriceLevel> orderedLevels() {
        return levels.values();
    }

    /** Formats up to {@code depth} visible price levels as {@code price:qty,...}. */
    String formatDepth(int depth) {
        if (depth <= 0 || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (PriceLevel level : levels.values()) {
            if (level.isEmpty()) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.visibleTotal);
            if (++count == depth) {
                break;
            }
        }
        return count == 0 ? "NONE" : sb.toString();
    }
}

/** Manages pending STOP_LIMIT orders for a single symbol. */
final class StopBook {
    private final PriorityQueue<Order> buyStops = new PriorityQueue<>(
            Comparator.comparingLong(o -> o.spec.extra()));
    private final PriorityQueue<Order> sellStops = new PriorityQueue<>(
            (a, b) -> Long.compare(b.spec.extra(), a.spec.extra()));
    private int pendingCount;

    /** Registers a new pending STOP_LIMIT order. */
    void add(Order order) {
        order.phase = OrderPhase.PENDING_STOP;
        (order.spec.side() == Side.BUY ? buyStops : sellStops).add(order);
        pendingCount++;
    }

    /** Lazily cancels a pending stop order. */
    void cancel(Order order) {
        order.active = false;
        order.phase = OrderPhase.CLOSED;
        pendingCount--;
    }

    /** Returns the number of active pending stop orders. */
    int pendingCount() {
        return pendingCount;
    }

    /** Collects newly triggered stops for {@code [minPx, maxPx]}, sorted by submission prio. */
    List<Order> collectTriggered(long minPx, long maxPx) {
        List<Order> triggered = new ArrayList<>();
        drainQueue(buyStops, stopPrice -> stopPrice <= maxPx, triggered);
        drainQueue(sellStops, stopPrice -> stopPrice >= minPx, triggered);
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        return triggered;
    }

    /** Pops active stops matching {@code shouldTrigger} from a monotonic priority queue. */
    private void drainQueue(PriorityQueue<Order> queue, LongPredicate shouldTrigger, List<Order> out) {
        while (!queue.isEmpty()) {
            Order top = queue.peek();
            if (!top.active) {
                queue.poll();
                continue;
            }
            if (!shouldTrigger.test(top.spec.extra())) {
                break;
            }
            queue.poll();
            top.active = false;
            pendingCount--;
            out.add(top);
        }
    }
}

/** Accumulated trade statistics for a single symbol. */
final class SymbolStats {
    private long tradeCount;
    private long totalVol;
    private long totalNotional;
    private long lastPrice;
    private boolean hasLastPrice;

    /** Records an executed trade. */
    void record(long price, long qty) {
        tradeCount++;
        totalVol += qty;
        totalNotional += qty * price;
        lastPrice = price;
        hasLastPrice = true;
    }

    /** Formats the STATS output line for a symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String last = hasLastPrice ? Long.toString(lastPrice) : "NONE";
        return "STATS " + symbol + " TRADES " + tradeCount + " VOL " + totalVol
                + " NOTIONAL " + totalNotional + " LAST " + last
                + " OPEN " + openCount + " STOPS " + stopCount;
    }
}

/** Holds both book sides, pending stops, and statistics for one symbol. */
final class SymbolBook {
    final String symbol;
    final BookSide bids = new BookSide(Side.BUY);
    final BookSide asks = new BookSide(Side.SELL);
    final StopBook stops = new StopBook();
    final SymbolStats stats = new SymbolStats();
    private int openOrderCount;

    /** Creates an empty symbol book. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the book side matching {@code side}. */
    BookSide side(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Increments active resting order count. */
    void incrementOpen() {
        openOrderCount++;
    }

    /** Decrements active resting order count. */
    void decrementOpen() {
        openOrderCount--;
    }

    /** Formats the BOOK query output line. */
    String formatBook(int depth) {
        return "BOOK " + symbol + " BIDS " + bids.formatDepth(depth) + " ASKS " + asks.formatDepth(depth);
    }

    /** Formats the STATS query output line. */
    String formatStats() {
        return stats.format(symbol, openOrderCount, stops.pendingCount());
    }
}

/** Tracks per-account open notional and optional exposure caps. */
final class RiskLedger {
    private final Map<String, Long> openNotional = new HashMap<>();
    private final Map<String, Long> maxNotional = new HashMap<>();

    /** Sets or updates the maximum open notional for an account. */
    void setLimit(String account, long limit) {
        maxNotional.put(account, limit);
    }

    /** Adds notional exposure for an account. */
    void add(String account, long delta) {
        if (delta != 0) {
            openNotional.merge(account, delta, Long::sum);
        }
    }

    /** Releases notional exposure for an account. */
    void release(String account, long delta) {
        if (delta != 0) {
            openNotional.merge(account, -delta, Long::sum);
        }
    }

    /** True if adding {@code delta} exceeds the account's configured cap. */
    boolean wouldExceed(String account, long delta) {
        return wouldExceedReplace(account, 0L, delta);
    }

    /** True if replacing {@code oldNotional} with {@code newNotional} exceeds the cap. */
    boolean wouldExceedReplace(String account, long oldNotional, long newNotional) {
        Long cap = maxNotional.get(account);
        if (cap == null) {
            return false;
        }
        long adjusted = openNotional.getOrDefault(account, 0L) - oldNotional;
        return newNotional > cap || adjusted > cap - newNotional;
    }
}

/** Simulated slice entry used during side-effect-free FOK checks. */
final class SimSlice {
    final String account;
    final long displayQty;
    long visibleQty;
    long hiddenQty;

    /** Copies active liquidity state from a resting order. */
    SimSlice(Order order) {
        this.account = order.spec.account();
        this.displayQty = order.spec.displayQty();
        this.visibleQty = order.visibleQty;
        this.hiddenQty = order.hiddenQty;
    }

    /** Replenishes visible quantity in simulation without mutating real orders. */
    boolean replenish() {
        if (hiddenQty <= 0) {
            return false;
        }
        long ref = Math.min(displayQty, hiddenQty);
        visibleQty = ref;
        hiddenQty -= ref;
        return true;
    }
}

/** Side-effect-free simulator for Fill-Or-Kill atomicity checks. */
final class FokSimulator {
    private FokSimulator() {
    }

    /** Returns true if {@code incoming} can be completely filled against {@code opposite}. */
    static boolean canFill(OrderSpec incoming, BookSide opposite) {
        long rem = incoming.qty();
        for (PriceLevel level : opposite.orderedLevels()) {
            if (!opposite.crosses(incoming, level.price) || rem <= 0) {
                break;
            }
            if (level.isEmpty()) {
                continue;
            }
            rem = simulateLevel(incoming, level, rem);
            if (rem < 0) {
                return false;
            }
        }
        return rem == 0;
    }

    /** Simulates filling against one price level, returning remaining qty or -1 on STP stop. */
    private static long simulateLevel(OrderSpec incoming, PriceLevel level, long rem) {
        Deque<SimSlice> simQueue = seedQueue(level);
        while (rem > 0 && !simQueue.isEmpty()) {
            SimSlice slice = simQueue.pollFirst();
            if (slice.account.equals(incoming.account())) {
                if (incoming.stp() == StpMode.CANCEL_NEWEST) {
                    return -1;
                }
                if (incoming.stp() == StpMode.CANCEL_OLDEST) {
                    continue;
                }
            }
            long fill = Math.min(rem, slice.visibleQty);
            rem -= fill;
            slice.visibleQty -= fill;
            if (slice.visibleQty == 0 && slice.replenish()) {
                simQueue.addLast(slice);
            }
        }
        return rem;
    }

    /** Seeds a local FIFO queue from active resting orders in {@code level}. */
    private static Deque<SimSlice> seedQueue(PriceLevel level) {
        Deque<SimSlice> simQueue = new ArrayDeque<>();
        for (Order order : level.queue) {
            if (order.active) {
                simQueue.addLast(new SimSlice(order));
            }
        }
        return simQueue;
    }
}

/** Holds per-iteration context for a single matching step. */
record MatchStep(
        SymbolBook book,
        BookSide opposite,
        PriceLevel level,
        Order incoming,
        Order resting,
        MatchOutcome outcome) {
}

/** Formats engine event lines into a shared output buffer. */
final class EventSink {
    private final StringBuilder out = new StringBuilder();
    private long nextTradeSeq = 1;

    /** Returns the accumulated output text. */
    String output() {
        return out.toString();
    }

    /** Appends a single trade execution event and updates symbol statistics. */
    void trade(SymbolBook book, long buyId, long sellId, long price, long qty) {
        book.stats.record(price, qty);
        out.append("TRADE ").append(nextTradeSeq++).append(' ').append(book.symbol)
                .append(' ').append(buyId).append(' ').append(sellId)
                .append(' ').append(price).append(' ').append(qty).append('\n');
    }

    /** Appends a status event with an order id and reason token. */
    void status(String kind, long orderId, String reason) {
        out.append(kind).append(' ').append(orderId).append(' ').append(reason).append('\n');
    }

    /** Appends a single-id event line (e.g. TRIGGERED or MODIFIED). */
    void event(String kind, long orderId) {
        out.append(kind).append(' ').append(orderId).append('\n');
    }

    /** Appends a pre-formatted query line. */
    void line(String text) {
        out.append(text).append('\n');
    }
}

/** Coordinates matching, STP, replenishment, and BFS stop trigger cascades. */
final class MatchEngine {
    private final Map<Long, Order> orderIndex;
    private final RiskLedger risk;
    private final EventSink sink;
    private long nextPrio = 1;

    /** Creates a matching engine sharing the global order index, risk ledger, and sink. */
    MatchEngine(Map<Long, Order> orderIndex, RiskLedger risk, EventSink sink) {
        this.orderIndex = orderIndex;
        this.risk = risk;
        this.sink = sink;
    }

    /** Allocates the next global time-priority token. */
    long allocatePrio() {
        return nextPrio++;
    }

    /** Matches an incoming order against the book and triggers any stop cascade. */
    void executeWithCascade(SymbolBook book, Order incoming) {
        MatchOutcome outcome = matchAndSettle(book, incoming);
        if (outcome.hasTrades()) {
            runStopCascade(book, outcome.minPrice(), outcome.maxPrice());
        }
    }

    /** Removes a resting order from book, index, open count, and risk ledger. */
    void removeRestingOrder(SymbolBook book, BookSide side, Order order) {
        long remainingNotional = order.remainingNotional();
        side.deactivate(order);
        orderIndex.remove(order.spec.orderId());
        book.decrementOpen();
        risk.release(order.spec.account(), remainingNotional);
    }

    /** Runs matching and post-match remainder handling for one order. */
    private MatchOutcome matchAndSettle(SymbolBook book, Order incoming) {
        MatchOutcome outcome = new MatchOutcome();
        BookSide opposite = book.side(incoming.spec.side().opposite());
        while (incoming.visibleQty > 0) {
            PriceLevel level = opposite.bestLevel();
            if (level == null || !opposite.crosses(incoming.spec, level.price)) {
                break;
            }
            MatchStep step = new MatchStep(book, opposite, level, incoming, level.peekLive(), outcome);
            if (!handleStp(step)) {
                executeFill(step);
            } else if (outcome.isCancelledNewest()) {
                break;
            }
        }
        settleRemainder(book, incoming, outcome);
        return outcome;
    }

    /** Handles self-trade prevention, returning true if matching intercepted the resting order. */
    private boolean handleStp(MatchStep step) {
        Order incoming = step.incoming();
        Order resting = step.resting();
        if (!incoming.spec.account().equals(resting.spec.account())) {
            return false;
        }
        return switch (incoming.spec.stp()) {
            case CANCEL_NEWEST -> cancelIncomingStp(incoming, step.outcome());
            case CANCEL_OLDEST -> cancelRestingStp(step);
            case NONE -> false;
        };
    }

    /** Terminates the incoming order due to CANCEL_NEWEST STP. */
    private boolean cancelIncomingStp(Order incoming, MatchOutcome outcome) {
        sink.status("CANCELLED", incoming.spec.orderId(), "STP");
        if (incoming.notionalReserved) {
            risk.release(incoming.spec.account(), incoming.visibleQty * incoming.spec.price());
        }
        incoming.visibleQty = 0;
        outcome.markCancelledNewest();
        return true;
    }

    /** Cancels the resting order due to CANCEL_OLDEST STP. */
    private boolean cancelRestingStp(MatchStep step) {
        step.level().pollLive();
        removeRestingOrder(step.book(), step.opposite(), step.resting());
        sink.status("CANCELLED", step.resting().spec.orderId(), "STP");
        return true;
    }

    /** Executes a single fill between incoming and front resting order. */
    private void executeFill(MatchStep step) {
        Order in = step.incoming();
        Order rest = step.resting();
        long qty = Math.min(in.visibleQty, rest.visibleQty);
        long px = rest.spec.price();
        long buyId = in.spec.side() == Side.BUY ? in.spec.orderId() : rest.spec.orderId();
        long sellId = in.spec.side() == Side.SELL ? in.spec.orderId() : rest.spec.orderId();
        sink.trade(step.book(), buyId, sellId, px, qty);
        step.outcome().recordTrade(px);
        in.visibleQty -= qty;
        if (in.notionalReserved) {
            risk.release(in.spec.account(), qty * in.spec.price());
        }
        applyRestingFill(step, qty);
    }

    /** Reduces resting order after fill, replenishing iceberg or removing completed order. */
    private void applyRestingFill(MatchStep step, long fillQty) {
        Order rest = step.resting();
        PriceLevel level = step.level();
        rest.visibleQty -= fillQty;
        level.adjustVisible(-fillQty);
        risk.release(rest.spec.account(), fillQty * rest.spec.price());
        if (rest.visibleQty > 0) {
            return;
        }
        level.pollLive();
        if (rest.replenish(allocatePrio())) {
            level.addBack(rest);
            return;
        }
        rest.active = false;
        rest.phase = OrderPhase.CLOSED;
        orderIndex.remove(rest.spec.orderId());
        step.book().decrementOpen();
        step.opposite().pruneIfEmpty(level);
    }

    /** Handles any remaining incoming quantity after the matching loop finishes. */
    private void settleRemainder(SymbolBook book, Order incoming, MatchOutcome outcome) {
        if (incoming.visibleQty <= 0 || outcome.isCancelledNewest()) {
            return;
        }
        if (incoming.spec.type().canRest()) {
            incoming.prepareToRest();
            if (!incoming.notionalReserved) {
                risk.add(incoming.spec.account(), incoming.remainingNotional());
                incoming.notionalReserved = true;
            }
            book.side(incoming.spec.side()).add(incoming);
            orderIndex.put(incoming.spec.orderId(), incoming);
            book.incrementOpen();
            return;
        }
        sink.status("CANCELLED", incoming.spec.orderId(),
                incoming.spec.type() == OrderType.IOC ? "IOC" : "MARKET_UNFILLED");
    }

    /** Executes triggered STOP_LIMIT orders in breadth-first order. */
    private void runStopCascade(SymbolBook book, long initialMin, long initialMax) {
        Deque<Order> queue = new ArrayDeque<>(book.stops.collectTriggered(initialMin, initialMax));
        while (!queue.isEmpty()) {
            Order stop = queue.pollFirst();
            orderIndex.remove(stop.spec.orderId());
            sink.event("TRIGGERED", stop.spec.orderId());
            Order triggered = new Order(stop.spec.asLimit(), allocatePrio());
            triggered.notionalReserved = true;
            MatchOutcome outcome = matchAndSettle(book, triggered);
            if (outcome.hasTrades()) {
                queue.addAll(book.stops.collectTriggered(outcome.minPrice(), outcome.maxPrice()));
            }
        }
    }
}

/** Parses and dispatches engine commands against books, index, and risk state. */
final class CommandDispatcher {
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, Order> orderIndex = new HashMap<>();
    private final RiskLedger risk = new RiskLedger();
    private final EventSink sink = new EventSink();
    private final MatchEngine engine = new MatchEngine(orderIndex, risk, sink);

    /** Returns the accumulated output buffer contents. */
    String output() {
        return sink.output();
    }

    /** Processes one non-blank input command line; returns false on END. */
    boolean dispatch(String line) {
        String[] tokens = line.trim().split("\\s+");
        return switch (tokens[0]) {
            case "END" -> false;
            case "RISK" -> handleRisk(tokens);
            case "PLACE" -> handlePlace(tokens);
            case "CANCEL" -> handleCancel(tokens);
            case "MODIFY" -> handleModify(tokens);
            case "BOOK" -> handleQuery(tokens, true);
            case "STATS" -> handleQuery(tokens, false);
            default -> throw new IllegalArgumentException("Unknown command: " + tokens[0]);
        };
    }

    /** Handles RISK command. */
    private boolean handleRisk(String[] tokens) {
        risk.setLimit(tokens[1], Long.parseLong(tokens[2]));
        return true;
    }

    /** Handles PLACE command. */
    private boolean handlePlace(String[] tokens) {
        OrderSpec spec = OrderSpec.parse(tokens);
        if (spec.type().checksRisk() && risk.wouldExceed(spec.account(), spec.notional())) {
            sink.status("REJECTED", spec.orderId(), "RISK_LIMIT");
            return true;
        }
        SymbolBook book = bookFor(spec.symbol());
        if (spec.type() == OrderType.STOP_LIMIT) {
            Order stop = new Order(spec, engine.allocatePrio());
            stop.notionalReserved = true;
            book.stops.add(stop);
            orderIndex.put(spec.orderId(), stop);
            risk.add(spec.account(), spec.notional());
            return true;
        }
        if (spec.type() == OrderType.FOK && !FokSimulator.canFill(spec, book.side(spec.side().opposite()))) {
            sink.status("REJECTED", spec.orderId(), "FOK_UNFILLABLE");
            return true;
        }
        engine.executeWithCascade(book, new Order(spec, engine.allocatePrio()));
        return true;
    }

    /** Handles CANCEL command. */
    private boolean handleCancel(String[] tokens) {
        long orderId = Long.parseLong(tokens[1]);
        Order order = orderIndex.get(orderId);
        if (order == null || !order.active) {
            sink.status("ERR", orderId, "NOT_FOUND");
            return true;
        }
        SymbolBook book = bookFor(order.spec.symbol());
        if (order.phase == OrderPhase.PENDING_STOP) {
            book.stops.cancel(order);
            orderIndex.remove(orderId);
            risk.release(order.spec.account(), order.remainingNotional());
        } else {
            engine.removeRestingOrder(book, book.side(order.spec.side()), order);
        }
        sink.status("CANCELLED", orderId, "USER");
        return true;
    }

    /** Handles MODIFY command for active resting LIMIT and ICEBERG orders. */
    private boolean handleModify(String[] tokens) {
        long orderId = Long.parseLong(tokens[1]);
        long newPrice = Long.parseLong(tokens[2]);
        long newQty = Long.parseLong(tokens[3]);
        Order order = orderIndex.get(orderId);
        if (order == null || !order.active || order.phase != OrderPhase.RESTING) {
            sink.status("ERR", orderId, "NOT_MODIFIABLE");
            return true;
        }
        if (risk.wouldExceedReplace(order.spec.account(), order.remainingNotional(), newQty * newPrice)) {
            sink.status("REJECTED", orderId, "RISK_LIMIT");
            return true;
        }
        applyModify(order, newPrice, newQty);
        return true;
    }

    /** Applies either priority-preserving shrink or priority-resetting re-match. */
    private void applyModify(Order order, long newPrice, long newQty) {
        sink.event("MODIFIED", order.spec.orderId());
        SymbolBook book = bookFor(order.spec.symbol());
        if (newPrice == order.spec.price() && newQty <= order.totalQty()) {
            risk.release(order.spec.account(), order.remainingNotional());
            book.side(order.spec.side()).adjustVisible(order.spec.price(), -order.shrinkInPlace(newQty));
            risk.add(order.spec.account(), newQty * newPrice);
            return;
        }
        engine.removeRestingOrder(book, book.side(order.spec.side()), order);
        Order replacement = new Order(order.spec.withPriceQty(newPrice, newQty), engine.allocatePrio());
        engine.executeWithCascade(book, replacement);
    }

    /** Handles BOOK and STATS query commands. */
    private boolean handleQuery(String[] tokens, boolean isBook) {
        SymbolBook book = bookFor(tokens[1]);
        sink.line(isBook ? book.formatBook(Integer.parseInt(tokens[2])) : book.formatStats());
        return true;
    }

    /** Returns the existing symbol book or creates a new one. */
    private SymbolBook bookFor(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }
}
