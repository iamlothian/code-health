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
