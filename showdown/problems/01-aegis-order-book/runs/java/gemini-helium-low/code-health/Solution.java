import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;

/** CLI entry point for the Aegis Limit Order Book and Continuous Clearing Engine. */
public class Solution {
    /** Reads commands from stdin, runs the matching engine, and writes output to stdout. */
    public static void main(String[] args) throws IOException {
        EngineState state = new EngineState();
        CommandDispatcher dispatcher = new CommandDispatcher(state);
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!dispatcher.executeLine(line)) {
                    break;
                }
            }
        }
        System.out.print(state.output());
    }
}

/** Order side in the limit order book. */
enum Side {
    BUY, SELL
}

/** Supported order types. */
enum OrderType {
    LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT
}

/** Self-trade prevention policies. */
enum StpMode {
    NONE, CANCEL_NEWEST, CANCEL_OLDEST
}

/** Parsed command payload for a PLACE order request. */
record OrderSpec(
        long id,
        String account,
        String symbol,
        Side side,
        OrderType type,
        long price,
        long qty,
        long extra,
        StpMode stp) {
    /** Returns a copy of this specification with updated price and quantity. */
    OrderSpec withPriceQty(long newPrice, long newQty) {
        return new OrderSpec(id, account, symbol, side, type, newPrice, newQty, extra, stp);
    }

    /** Returns a copy of this specification converted to a LIMIT order. */
    OrderSpec asLimit(long newQty) {
        return new OrderSpec(id, account, symbol, side, OrderType.LIMIT, price, newQty, 0L, stp);
    }
}

/** Immutable heap entry enabling O(log N) lazy deletion on priority resets. */
record HeapEntry(long price, long prio, Order order) {
    /** Creates a price-time priority comparator for resting orders on the given side. */
    static Comparator<HeapEntry> comparatorFor(Side side) {
        return (a, b) -> {
            int p = side == Side.BUY
                    ? Long.compare(b.price(), a.price())
                    : Long.compare(a.price(), b.price());
            return p != 0 ? p : Long.compare(a.prio(), b.prio());
        };
    }
}

/** Tracks simulated remaining visible and hidden quantities for an iceberg slice. */
record SliceState(long visible, long hidden) {
}

/** Trade execution price bounds recorded during a single matching step. */
final class MatchOutcome {
    long rem;
    long minPrice = Long.MAX_VALUE;
    long maxPrice = Long.MIN_VALUE;
    int tradeCount;
    boolean cancelledNewest;

    /** Creates a match outcome initialized with the incoming remaining quantity. */
    MatchOutcome(long initialRem) {
        this.rem = initialRem;
    }

    /** Records an executed trade price into the min/max range. */
    void recordPrice(long execPrice) {
        if (execPrice < minPrice) {
            minPrice = execPrice;
        }
        if (execPrice > maxPrice) {
            maxPrice = execPrice;
        }
        tradeCount++;
    }

    /** Returns true if at least one trade occurred in this matching step. */
    boolean hasTrades() {
        return tradeCount > 0;
    }
}

/** Represents a resting order or a pending stop-limit order. */
final class Order {
    final OrderSpec spec;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean active = true;

    /** Constructs an order with explicit visible, hidden, and priority values. */
    Order(OrderSpec spec, long visibleQty, long hiddenQty, long prio) {
        this.spec = spec;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
        this.prio = prio;
    }

    /** Returns total remaining quantity including any hidden iceberg reserve. */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns remaining open notional value for risk accounting. */
    long remainingNotional() {
        return totalQty() * spec.price();
    }
}

/** Tracks per-account open-notional limits and current exposure. */
final class RiskLedger {
    private final Map<String, Long> maxNotional = new HashMap<>();
    private final Map<String, Long> openNotional = new HashMap<>();

    /** Sets or updates the open-notional limit for an account. */
    void setLimit(String account, long limit) {
        maxNotional.put(account, limit);
    }

    /** Returns true if placing an order with the given notional is permitted. */
    boolean canPlace(String account, long notional) {
        Long limit = maxNotional.get(account);
        return limit == null || current(account) + notional <= limit;
    }

    /** Returns true if modifying an order from oldNotional to newNotional is permitted. */
    boolean canModify(String account, long oldNotional, long newNotional) {
        Long limit = maxNotional.get(account);
        return limit == null || current(account) - oldNotional + newNotional <= limit;
    }

    /** Adds exposure to an account's open notional. */
    void addExposure(String account, long delta) {
        if (delta != 0L) {
            openNotional.put(account, current(account) + delta);
        }
    }

    /** Releases exposure from an account's open notional. */
    void releaseExposure(String account, long delta) {
        if (delta != 0L) {
            openNotional.put(account, current(account) - delta);
        }
    }

    private long current(String account) {
        return openNotional.getOrDefault(account, 0L);
    }
}

/** Maintains one side (bids or asks) of a symbol's limit order book. */
final class BookSide {
    private final Side side;
    final PriorityQueue<HeapEntry> heap;
    private final TreeMap<Long, Long> visibleDepth;

    /** Creates a book side with price-time priority ordering. */
    BookSide(Side side) {
        this.side = side;
        this.heap = new PriorityQueue<>(HeapEntry.comparatorFor(side));
        this.visibleDepth = side == Side.BUY
                ? new TreeMap<>(Comparator.reverseOrder())
                : new TreeMap<>();
    }

    /** Inserts an active resting order into the heap and updates visible L2 depth. */
    void add(Order order) {
        heap.add(new HeapEntry(order.spec.price(), order.prio, order));
        addDepth(order.spec.price(), order.visibleQty);
    }

    /** Updates aggregated visible depth at a price level by a signed delta. */
    void addDepth(long price, long delta) {
        if (delta == 0L) {
            return;
        }
        long next = visibleDepth.getOrDefault(price, 0L) + delta;
        if (next <= 0L) {
            visibleDepth.remove(price);
        } else {
            visibleDepth.put(price, next);
        }
    }

    /** Pops and returns the next valid best entry, skipping lazily deleted ones. */
    HeapEntry pollValid() {
        while (!heap.isEmpty()) {
            HeapEntry top = heap.poll();
            if (isValid(top)) {
                return top;
            }
        }
        return null;
    }

    /** Returns true if the entry matches the current active state of its order. */
    boolean isValid(HeapEntry entry) {
        Order o = entry.order();
        return o.active && o.prio == entry.prio() && o.spec.price() == entry.price();
    }

    /** Returns true if the incoming price crosses the resting best price. */
    boolean crosses(OrderType incomingType, long incomingPrice, long restingPrice) {
        if (incomingType == OrderType.MARKET) {
            return true;
        }
        return side == Side.SELL ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }

    /** Formats up to depth visible price levels for the BOOK query. */
    String formatDepth(int depth) {
        if (depth <= 0 || visibleDepth.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<Long, Long> e : visibleDepth.entrySet()) {
            if (count > 0) {
                sb.append(',');
            }
            sb.append(e.getKey()).append(':').append(e.getValue());
            count++;
            if (count >= depth) {
                break;
            }
        }
        return sb.toString();
    }
}

/** Tracks trade statistics for a single symbol. */
final class SymbolStats {
    long tradeCount;
    long totalVol;
    long totalNotional;
    long lastTradePrice;
    boolean hasTrade;

    /** Records an executed trade in the symbol's cumulative statistics. */
    void recordTrade(long execPrice, long qty) {
        tradeCount++;
        totalVol += qty;
        totalNotional += qty * execPrice;
        lastTradePrice = execPrice;
        hasTrade = true;
    }

    /** Formats the last trade price or NONE when no trades have executed. */
    String lastPriceText() {
        return hasTrade ? Long.toString(lastTradePrice) : "NONE";
    }
}

/** Holds both book sides, pending stops, and statistics for a single symbol. */
final class SymbolBook {
    final String symbol;
    final BookSide bids = new BookSide(Side.BUY);
    final BookSide asks = new BookSide(Side.SELL);
    final Map<Long, Order> pendingStops = new HashMap<>();
    final SymbolStats stats = new SymbolStats();
    int openOrderCount;

    /** Creates an empty order book for the specified symbol. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the book side matching the given side. */
    BookSide side(Side s) {
        return s == Side.BUY ? bids : asks;
    }

    /** Returns the opposite book side for matching an incoming order. */
    BookSide opposite(Side s) {
        return s == Side.BUY ? asks : bids;
    }
}

/** Temporary state used to simulate FOK fillability without mutating the book. */
final class FokSimulator {
    private final BookSide opp;
    private final OrderSpec spec;
    private final List<HeapEntry> touched = new ArrayList<>();
    private final Set<Long> cancelledIds = new HashSet<>();
    private final Map<Long, SliceState> slices = new HashMap<>();
    private final PriorityQueue<HeapEntry> replenished;
    private long simPrio = 1L;

    /** Creates a simulator for an incoming FOK order against the opposite side. */
    FokSimulator(BookSide opp, OrderSpec spec) {
        this.opp = opp;
        this.spec = spec;
        Side restingSide = spec.side() == Side.BUY ? Side.SELL : Side.BUY;
        this.replenished = new PriorityQueue<>(HeapEntry.comparatorFor(restingSide));
    }

    /** Returns true if the entire FOK quantity can be filled atomically. */
    boolean canFillAll() {
        long rem = spec.qty();
        try {
            while (rem > 0L) {
                HeapEntry best = nextCandidate();
                if (best == null || !opp.crosses(spec.type(), spec.price(), best.price())) {
                    return false;
                }
                Order resting = best.order();
                if (isStpConflict(resting)) {
                    if (spec.stp() == StpMode.CANCEL_NEWEST) {
                        return false;
                    }
                    cancelledIds.add(resting.spec.id());
                    continue;
                }
                SliceState st = slices.getOrDefault(resting.spec.id(), new SliceState(resting.visibleQty, resting.hiddenQty));
                long fill = Math.min(rem, st.visible());
                rem -= fill;
                applySimulatedFill(resting, st.visible() - fill, st.hidden());
            }
            return true;
        } finally {
            opp.heap.addAll(touched);
        }
    }

    private boolean isStpConflict(Order resting) {
        return spec.account().equals(resting.spec.account()) && spec.stp() != StpMode.NONE;
    }

    private void applySimulatedFill(Order resting, long vis, long hid) {
        long id = resting.spec.id();
        if (vis > 0L) {
            slices.put(id, new SliceState(vis, hid));
            return;
        }
        if (hid <= 0L) {
            cancelledIds.add(id);
            return;
        }
        long nextVis = Math.min(resting.spec.extra(), hid);
        slices.put(id, new SliceState(nextVis, hid - nextVis));
        replenished.add(new HeapEntry(resting.spec.price(), simPrio++, resting));
    }

    private HeapEntry nextCandidate() {
        while (true) {
            HeapEntry realTop = peekValidReal();
            HeapEntry repTop = replenished.peek();
            if (realTop == null && repTop == null) {
                return null;
            }
            if (repTop != null && (realTop == null || preferReplenished(repTop, realTop))) {
                replenished.poll();
                if (!cancelledIds.contains(repTop.order().spec.id())) {
                    return repTop;
                }
                continue;
            }
            HeapEntry popped = opp.heap.poll();
            touched.add(popped);
            if (!cancelledIds.contains(popped.order().spec.id())) {
                return popped;
            }
        }
    }

    private boolean preferReplenished(HeapEntry rep, HeapEntry real) {
        if (rep.price() == real.price()) {
            return false;
        }
        return spec.side() == Side.BUY ? rep.price() < real.price() : rep.price() > real.price();
    }

    private HeapEntry peekValidReal() {
        while (!opp.heap.isEmpty()) {
            HeapEntry top = opp.heap.peek();
            if (opp.isValid(top) && !cancelledIds.contains(top.order().spec.id())) {
                return top;
            }
            touched.add(opp.heap.poll());
        }
        return null;
    }
}

/** Shared mutable engine state spanning books, orders, risk, sequences, and output. */
final class EngineState {
    final Map<String, SymbolBook> books = new HashMap<>();
    final Map<Long, Order> ordersById = new HashMap<>();
    final RiskLedger risk = new RiskLedger();
    private final StringBuilder out = new StringBuilder();
    private long tradeSeq;
    private long prioSeq;

    /** Allocates the next 1-based global trade sequence number. */
    long nextTradeSeq() {
        return ++tradeSeq;
    }

    /** Allocates the next 1-based global time-priority sequence number. */
    long nextPrio() {
        return ++prioSeq;
    }

    /** Returns or creates the order book for the specified symbol. */
    SymbolBook book(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    /** Appends one output line to the engine buffer. */
    void emit(String line) {
        out.append(line).append('\n');
    }

    /** Returns the accumulated output buffer. */
    String output() {
        return out.toString();
    }
}

/** Executes price-time priority matching, STP, fills, and remainder handling. */
final class OrderMatcher {
    private final EngineState state;

    /** Creates a matcher operating on the shared engine state. */
    OrderMatcher(EngineState state) {
        this.state = state;
    }

    /** Runs aggressive matching for an incoming order against the opposite book side. */
    MatchOutcome matchIncoming(SymbolBook sb, OrderSpec spec) {
        BookSide opp = sb.opposite(spec.side());
        MatchOutcome outcome = new MatchOutcome(spec.qty());
        while (outcome.rem > 0L) {
            HeapEntry best = opp.pollValid();
            if (best == null || !opp.crosses(spec.type(), spec.price(), best.price())) {
                if (best != null) {
                    opp.heap.add(best);
                }
                break;
            }
            Order resting = best.order();
            if (spec.account().equals(resting.spec.account()) && spec.stp() != StpMode.NONE) {
                if (handleStp(sb, opp, spec, best, outcome)) {
                    break;
                }
                continue;
            }
            executeFill(sb, opp, spec, resting, outcome);
        }
        return outcome;
    }

    /** Handles remaining unmatched quantity after matching completes. */
    void handleRemainder(SymbolBook sb, OrderSpec spec, long prio, MatchOutcome outcome, boolean addExposure) {
        if (outcome.cancelledNewest || outcome.rem <= 0L) {
            return;
        }
        if (spec.type() == OrderType.LIMIT || spec.type() == OrderType.ICEBERG) {
            long vis = spec.type() == OrderType.ICEBERG ? Math.min(spec.extra(), outcome.rem) : outcome.rem;
            Order resting = new Order(spec, vis, outcome.rem - vis, prio);
            sb.side(spec.side()).add(resting);
            sb.openOrderCount++;
            state.ordersById.put(spec.id(), resting);
            if (addExposure) {
                state.risk.addExposure(spec.account(), outcome.rem * spec.price());
            }
        } else if (spec.type() == OrderType.IOC) {
            state.emit("CANCELLED " + spec.id() + " IOC");
        } else if (spec.type() == OrderType.MARKET) {
            state.emit("CANCELLED " + spec.id() + " MARKET_UNFILLED");
        }
    }

    private boolean handleStp(SymbolBook sb, BookSide opp, OrderSpec spec, HeapEntry best, MatchOutcome outcome) {
        if (spec.stp() == StpMode.CANCEL_NEWEST) {
            opp.heap.add(best);
            outcome.cancelledNewest = true;
            state.emit("CANCELLED " + spec.id() + " STP");
            return true;
        }
        Order resting = best.order();
        resting.active = false;
        opp.addDepth(resting.spec.price(), -resting.visibleQty);
        state.risk.releaseExposure(resting.spec.account(), resting.remainingNotional());
        sb.openOrderCount--;
        state.ordersById.remove(resting.spec.id());
        state.emit("CANCELLED " + resting.spec.id() + " STP");
        return false;
    }

    private void executeFill(SymbolBook sb, BookSide opp, OrderSpec spec, Order resting, MatchOutcome outcome) {
        long fillQty = Math.min(outcome.rem, resting.visibleQty);
        long execPrice = resting.spec.price();
        long buyId = spec.side() == Side.BUY ? spec.id() : resting.spec.id();
        long sellId = spec.side() == Side.SELL ? spec.id() : resting.spec.id();
        state.emit("TRADE " + state.nextTradeSeq() + " " + sb.symbol + " " + buyId + " " + sellId + " " + execPrice + " " + fillQty);
        sb.stats.recordTrade(execPrice, fillQty);
        outcome.recordPrice(execPrice);
        outcome.rem -= fillQty;
        resting.visibleQty -= fillQty;
        opp.addDepth(execPrice, -fillQty);
        state.risk.releaseExposure(resting.spec.account(), fillQty * execPrice);
        completeOrReplenish(sb, opp, resting);
    }

    private void completeOrReplenish(SymbolBook sb, BookSide opp, Order resting) {
        if (resting.visibleQty > 0L) {
            opp.heap.add(new HeapEntry(resting.spec.price(), resting.prio, resting));
            return;
        }
        if (resting.hiddenQty > 0L) {
            long nextVis = Math.min(resting.spec.extra(), resting.hiddenQty);
            resting.visibleQty = nextVis;
            resting.hiddenQty -= nextVis;
            resting.prio = state.nextPrio();
            opp.add(resting);
            return;
        }
        resting.active = false;
        sb.openOrderCount--;
        state.ordersById.remove(resting.spec.id());
    }
}

/** Manages pending STOP_LIMIT submissions and breadth-first trigger cascades. */
final class StopCoordinator {
    private final EngineState state;
    private final OrderMatcher matcher;

    /** Creates a stop coordinator backed by the shared state and matcher. */
    StopCoordinator(EngineState state, OrderMatcher matcher) {
        this.state = state;
        this.matcher = matcher;
    }

    /** Stores a new pending STOP_LIMIT order and reserves its open notional. */
    void submitStopLimit(SymbolBook sb, OrderSpec spec) {
        Order stop = new Order(spec, spec.qty(), 0L, state.nextPrio());
        sb.pendingStops.put(spec.id(), stop);
        state.ordersById.put(spec.id(), stop);
        state.risk.addExposure(spec.account(), stop.remainingNotional());
    }

    /** Executes matching and triggers any cascading stop-limit orders in BFS order. */
    void matchAndCascade(SymbolBook sb, OrderSpec spec, long prio) {
        MatchOutcome outcome = matcher.matchIncoming(sb, spec);
        matcher.handleRemainder(sb, spec, prio, outcome, true);
        if (outcome.hasTrades()) {
            triggerCascade(sb, outcome.minPrice, outcome.maxPrice);
        }
    }

    private void triggerCascade(SymbolBook sb, long initMin, long initMax) {
        Deque<Order> queue = new ArrayDeque<>();
        enqueueTriggered(sb, initMin, initMax, queue);
        while (!queue.isEmpty()) {
            Order stop = queue.poll();
            state.emit("TRIGGERED " + stop.spec.id());
            long prio = state.nextPrio();
            OrderSpec limitSpec = stop.spec.asLimit(stop.totalQty());
            MatchOutcome outcome = matcher.matchIncoming(sb, limitSpec);
            long filled = limitSpec.qty() - outcome.rem;
            state.risk.releaseExposure(stop.spec.account(), filled * stop.spec.price());
            if (outcome.cancelledNewest) {
                state.risk.releaseExposure(stop.spec.account(), outcome.rem * stop.spec.price());
            } else {
                matcher.handleRemainder(sb, limitSpec, prio, outcome, false);
            }
            if (outcome.hasTrades()) {
                enqueueTriggered(sb, outcome.minPrice, outcome.maxPrice, queue);
            }
        }
    }

    private void enqueueTriggered(SymbolBook sb, long minPx, long maxPx, Deque<Order> queue) {
        List<Order> triggered = new ArrayList<>();
        for (Order stop : sb.pendingStops.values()) {
            boolean fire = stop.spec.side() == Side.BUY ? stop.spec.extra() <= maxPx : stop.spec.extra() >= minPx;
            if (fire) {
                triggered.add(stop);
            }
        }
        if (triggered.isEmpty()) {
            return;
        }
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        for (Order stop : triggered) {
            sb.pendingStops.remove(stop.spec.id());
            state.ordersById.remove(stop.spec.id());
            stop.active = false;
            queue.addLast(stop);
        }
    }
}

/** Parses and dispatches input commands to the order book engine. */
final class CommandDispatcher {
    private final EngineState state;
    private final StopCoordinator stops;

    /** Creates a dispatcher bound to the given engine state. */
    CommandDispatcher(EngineState state) {
        this.state = state;
        this.stops = new StopCoordinator(state, new OrderMatcher(state));
    }

    /** Parses and executes a single command line. Returns false on END. */
    boolean executeLine(String line) {
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        String[] tok = trimmed.split("\\s+");
        if ("END".equals(tok[0])) {
            return false;
        }
        dispatch(tok[0], tok);
        return true;
    }

    private void dispatch(String cmd, String[] tok) {
        switch (cmd) {
            case "RISK" -> state.risk.setLimit(tok[1], Long.parseLong(tok[2]));
            case "PLACE" -> handlePlace(parseOrderSpec(tok));
            case "CANCEL" -> handleCancel(Long.parseLong(tok[1]));
            case "MODIFY" -> handleModify(Long.parseLong(tok[1]), Long.parseLong(tok[2]), Long.parseLong(tok[3]));
            case "BOOK" -> handleBook(tok[1], Integer.parseInt(tok[2]));
            case "STATS" -> handleStats(tok[1]);
            default -> {
            }
        }
    }

    private OrderSpec parseOrderSpec(String[] tok) {
        return new OrderSpec(
                Long.parseLong(tok[1]),
                tok[2],
                tok[3],
                Side.valueOf(tok[4]),
                OrderType.valueOf(tok[5]),
                Long.parseLong(tok[6]),
                Long.parseLong(tok[7]),
                Long.parseLong(tok[8]),
                StpMode.valueOf(tok[9]));
    }

    private void handlePlace(OrderSpec spec) {
        boolean needsRisk = spec.type() == OrderType.LIMIT
                || spec.type() == OrderType.ICEBERG
                || spec.type() == OrderType.STOP_LIMIT;
        if (needsRisk && !state.risk.canPlace(spec.account(), spec.qty() * spec.price())) {
            state.emit("REJECTED " + spec.id() + " RISK_LIMIT");
            return;
        }
        SymbolBook sb = state.book(spec.symbol());
        if (spec.type() == OrderType.STOP_LIMIT) {
            stops.submitStopLimit(sb, spec);
            return;
        }
        if (spec.type() == OrderType.FOK && !new FokSimulator(sb.opposite(spec.side()), spec).canFillAll()) {
            state.emit("REJECTED " + spec.id() + " FOK_UNFILLABLE");
            return;
        }
        stops.matchAndCascade(sb, spec, state.nextPrio());
    }

    private void handleCancel(long orderId) {
        Order order = state.ordersById.remove(orderId);
        if (order == null || !order.active) {
            state.emit("ERR " + orderId + " NOT_FOUND");
            return;
        }
        order.active = false;
        SymbolBook sb = state.book(order.spec.symbol());
        state.risk.releaseExposure(order.spec.account(), order.remainingNotional());
        if (order.spec.type() == OrderType.STOP_LIMIT) {
            sb.pendingStops.remove(orderId);
        } else {
            sb.side(order.spec.side()).addDepth(order.spec.price(), -order.visibleQty);
            sb.openOrderCount--;
        }
        state.emit("CANCELLED " + orderId + " USER");
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        Order order = state.ordersById.get(orderId);
        if (order == null || !order.active || order.spec.type() == OrderType.STOP_LIMIT) {
            state.emit("ERR " + orderId + " NOT_MODIFIABLE");
            return;
        }
        long oldNotional = order.remainingNotional();
        long newNotional = newQty * newPrice;
        if (!state.risk.canModify(order.spec.account(), oldNotional, newNotional)) {
            state.emit("REJECTED " + orderId + " RISK_LIMIT");
            return;
        }
        state.emit("MODIFIED " + orderId);
        SymbolBook sb = state.book(order.spec.symbol());
        state.risk.releaseExposure(order.spec.account(), oldNotional);
        if (newPrice == order.spec.price() && newQty <= order.totalQty()) {
            modifyInPlace(sb, order, newQty, newNotional);
        } else {
            order.active = false;
            sb.side(order.spec.side()).addDepth(order.spec.price(), -order.visibleQty);
            sb.openOrderCount--;
            state.ordersById.remove(orderId);
            stops.matchAndCascade(sb, order.spec.withPriceQty(newPrice, newQty), state.nextPrio());
        }
    }

    private void modifyInPlace(SymbolBook sb, Order order, long newQty, long newNotional) {
        long oldVis = order.visibleQty;
        long newVis = order.spec.type() == OrderType.ICEBERG ? Math.min(oldVis, newQty) : newQty;
        order.visibleQty = newVis;
        order.hiddenQty = order.spec.type() == OrderType.ICEBERG ? newQty - newVis : 0L;
        sb.side(order.spec.side()).addDepth(order.spec.price(), newVis - oldVis);
        state.risk.addExposure(order.spec.account(), newNotional);
    }

    private void handleBook(String symbol, int depth) {
        SymbolBook sb = state.books.get(symbol);
        String bids = sb == null ? "NONE" : sb.bids.formatDepth(depth);
        String asks = sb == null ? "NONE" : sb.asks.formatDepth(depth);
        state.emit("BOOK " + symbol + " BIDS " + bids + " ASKS " + asks);
    }

    private void handleStats(String symbol) {
        SymbolBook sb = state.books.get(symbol);
        if (sb == null) {
            state.emit("STATS " + symbol + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        SymbolStats st = sb.stats;
        state.emit("STATS " + symbol + " TRADES " + st.tradeCount + " VOL " + st.totalVol
                + " NOTIONAL " + st.totalNotional + " LAST " + st.lastPriceText()
                + " OPEN " + sb.openOrderCount + " STOPS " + sb.pendingStops.size());
    }
}
