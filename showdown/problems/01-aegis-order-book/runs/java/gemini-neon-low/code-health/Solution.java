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
     * Reads commands from stdin, executes them, and writes output to stdout.
     *
     * @param args unused command-line arguments
     * @throws IOException if an I/O error occurs
     */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(
            new InputStreamReader(System.in, StandardCharsets.UTF_8)
        );
        BufferedWriter writer = new BufferedWriter(
            new OutputStreamWriter(System.out, StandardCharsets.UTF_8)
        );
        StringBuilder output = new StringBuilder();
        CommandDispatcher dispatcher = new CommandDispatcher(new MatchingEngine(output));
        processInput(reader, dispatcher);
        writer.write(output.toString());
        writer.flush();
    }

    /** Processes all non-blank input lines until END or EOF. */
    private static void processInput(BufferedReader reader, CommandDispatcher dispatcher)
            throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("END".equals(trimmed)) {
                break;
            }
            dispatcher.dispatch(trimmed);
        }
    }
}

/** Order side (BUY or SELL). */
enum Side {
    BUY,
    SELL;

    /** Returns the opposite side. */
    Side opposite() {
        return this == BUY ? SELL : BUY;
    }

    /** Returns true if an incoming order at incomingPrice crosses a resting order. */
    boolean crosses(OrderType type, long incomingPrice, long restingPrice) {
        if (type == OrderType.MARKET) {
            return true;
        }
        return this == BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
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

    /** Returns true if this order type is subject to pre-trade open-notional risk checks. */
    boolean requiresRiskCheck() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }
}

/** Self-trade prevention policy. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Immutable specification of an order's identity and parameters. */
record OrderSpec(
    long id,
    String account,
    String symbol,
    Side side,
    OrderType type,
    StpMode stp,
    long displayQty,
    long stopPrice
) {}

/** Parsed PLACE command payload. */
record PlaceRequest(OrderSpec spec, long price, long qty) {}

/** Mutable state of an active resting order or pending stop order. */
final class Order {
    final OrderSpec spec;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean pendingStop;

    /** Creates an order with the given specification, price, and total quantity. */
    Order(OrderSpec spec, long price, long totalQty, long prio) {
        this.spec = spec;
        this.price = price;
        this.visibleQty = totalQty;
        this.hiddenQty = 0L;
        this.prio = prio;
    }

    /** Returns total remaining quantity (visible plus hidden). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns total remaining notional value at the order's limit price. */
    long totalNotional() {
        return totalQty() * price;
    }

    /** Configures visible and hidden slices for resting on the book. */
    void configureRestingSlices(long remainingQty) {
        if (spec.type() == OrderType.ICEBERG) {
            this.visibleQty = Math.min(spec.displayQty(), remainingQty);
            this.hiddenQty = remainingQty - this.visibleQty;
        } else {
            this.visibleQty = remainingQty;
            this.hiddenQty = 0L;
        }
    }

    /** Replenishes visible slice from hidden reserve; returns true if replenished. */
    boolean replenish(long newPrio) {
        if (hiddenQty <= 0L) {
            return false;
        }
        visibleQty = Math.min(spec.displayQty(), hiddenQty);
        hiddenQty -= visibleQty;
        prio = newPrio;
        return true;
    }
}

/** Tracks per-account open notional exposure and configured risk limits. */
final class RiskLedger {
    private final Map<String, Long> maxNotional = new HashMap<>();
    private final Map<String, Long> openNotional = new HashMap<>();

    /** Sets or updates the maximum open-notional cap for an account. */
    void setLimit(String account, long limit) {
        maxNotional.put(account, limit);
    }

    /** Returns true if adding delta notional would exceed the account's configured limit. */
    boolean wouldExceed(String account, long delta) {
        Long cap = maxNotional.get(account);
        if (cap == null) {
            return false;
        }
        long current = openNotional.getOrDefault(account, 0L);
        return current + delta > cap;
    }

    /** Adds notional exposure for an account. */
    void addExposure(String account, long amount) {
        if (amount != 0L) {
            openNotional.merge(account, amount, Long::sum);
        }
    }

    /** Releases notional exposure for an account. */
    void releaseExposure(String account, long amount) {
        if (amount != 0L) {
            openNotional.merge(account, -amount, Long::sum);
        }
    }
}

/** FIFO queue of resting orders at a single price level. */
final class PriceLevel {
    private final LinkedHashMap<Long, Order> orders = new LinkedHashMap<>();
    private long totalVisibleQty;

    /** Appends an order to the back of this price level. */
    void add(Order order) {
        orders.put(order.spec.id(), order);
        totalVisibleQty += order.visibleQty;
    }

    /** Removes an order from this price level. */
    void remove(Order order) {
        if (orders.remove(order.spec.id()) != null) {
            totalVisibleQty -= order.visibleQty;
        }
    }

    /** Adjusts aggregate visible quantity by delta. */
    void adjustVisibleQty(long delta) {
        totalVisibleQty += delta;
    }

    /** Returns the front (highest priority) order at this price level. */
    Order first() {
        return orders.firstEntry().getValue();
    }

    /** Returns all orders in FIFO order for read-only inspection. */
    Iterable<Order> orders() {
        return orders.values();
    }

    /** Returns total visible quantity at this price level. */
    long totalVisibleQty() {
        return totalVisibleQty;
    }

    /** Returns true if no orders remain at this price level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** One side (BIDS or ASKS) of a symbol's limit order book. */
final class BookSide {
    private final TreeMap<Long, PriceLevel> levels;
    private int openOrderCount;

    /** Creates a book side with the given price comparator. */
    BookSide(Comparator<Long> comparator) {
        this.levels = new TreeMap<>(comparator);
    }

    /** Adds a resting order to this side. */
    void add(Order order) {
        levels.computeIfAbsent(order.price, k -> new PriceLevel()).add(order);
        openOrderCount++;
    }

    /** Removes a resting order from this side. */
    void remove(Order order) {
        PriceLevel level = levels.get(order.price);
        if (level == null) {
            return;
        }
        level.remove(order);
        openOrderCount--;
        if (level.isEmpty()) {
            levels.remove(order.price);
        }
    }

    /** Returns the best price level, or null if empty. */
    PriceLevel bestLevel() {
        Map.Entry<Long, PriceLevel> entry = levels.firstEntry();
        return entry == null ? null : entry.getValue();
    }

    /** Returns the price level for a specific price, or null if absent. */
    PriceLevel levelAt(long price) {
        return levels.get(price);
    }

    /** Returns all price levels in priority order. */
    NavigableMap<Long, PriceLevel> levels() {
        return levels;
    }

    /** Returns the number of active resting orders on this side. */
    int openOrderCount() {
        return openOrderCount;
    }

    /** Formats up to depth visible price levels for BOOK output. */
    String formatDepth(int depth) {
        if (depth <= 0 || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<Long, PriceLevel> entry : levels.entrySet()) {
            if (count > 0) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append(':').append(entry.getValue().totalVisibleQty());
            if (++count == depth) {
                break;
            }
        }
        return sb.toString();
    }
}

/** Pending STOP_LIMIT orders for a single symbol. */
final class StopBook {
    private final TreeMap<Long, LinkedHashMap<Long, Order>> buyStops = new TreeMap<>();
    private final TreeMap<Long, LinkedHashMap<Long, Order>> sellStops = new TreeMap<>();
    private int pendingCount;

    /** Registers a pending STOP_LIMIT order. */
    void add(Order order) {
        TreeMap<Long, LinkedHashMap<Long, Order>> map = mapFor(order.spec.side());
        map.computeIfAbsent(order.spec.stopPrice(), k -> new LinkedHashMap<>())
            .put(order.spec.id(), order);
        pendingCount++;
    }

    /** Removes a pending STOP_LIMIT order. */
    void remove(Order order) {
        TreeMap<Long, LinkedHashMap<Long, Order>> map = mapFor(order.spec.side());
        LinkedHashMap<Long, Order> bucket = map.get(order.spec.stopPrice());
        if (bucket != null && bucket.remove(order.spec.id()) != null) {
            pendingCount--;
            if (bucket.isEmpty()) {
                map.remove(order.spec.stopPrice());
            }
        }
    }

    /** Removes and returns all stops triggered by [minPx, maxPx], sorted by submission prio. */
    List<Order> popTriggered(long minPx, long maxPx) {
        List<Order> triggered = new ArrayList<>();
        collectRange(buyStops.headMap(maxPx, true), triggered);
        collectRange(sellStops.tailMap(minPx, true), triggered);
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        return triggered;
    }

    /** Returns the number of pending stop orders. */
    int count() {
        return pendingCount;
    }

    /** Selects the buy or sell stop map. */
    private TreeMap<Long, LinkedHashMap<Long, Order>> mapFor(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }

    /** Drains all orders from a triggered sub-map into the target list. */
    private void collectRange(
            NavigableMap<Long, LinkedHashMap<Long, Order>> subMap, List<Order> out) {
        if (subMap.isEmpty()) {
            return;
        }
        for (LinkedHashMap<Long, Order> bucket : subMap.values()) {
            out.addAll(bucket.values());
            pendingCount -= bucket.size();
        }
        subMap.clear();
    }
}

/** Per-symbol trade execution statistics. */
final class SymbolStats {
    private long tradeCount;
    private long totalVol;
    private long totalNotional;
    private long lastTradePrice;
    private boolean hasTrades;

    /** Records a single executed trade. */
    void recordTrade(long price, long qty) {
        tradeCount++;
        totalVol += qty;
        totalNotional += price * qty;
        lastTradePrice = price;
        hasTrades = true;
    }

    /** Formats the STATS output line for a symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String last = hasTrades ? Long.toString(lastTradePrice) : "NONE";
        return "STATS " + symbol
            + " TRADES " + tradeCount
            + " VOL " + totalVol
            + " NOTIONAL " + totalNotional
            + " LAST " + last
            + " OPEN " + openCount
            + " STOPS " + stopCount;
    }
}

/** Aggregates bids, asks, pending stops, and trade stats for one symbol. */
final class SymbolBook {
    final BookSide bids = new BookSide(Comparator.reverseOrder());
    final BookSide asks = new BookSide(Comparator.naturalOrder());
    final StopBook stops = new StopBook();
    final SymbolStats stats = new SymbolStats();

    /** Returns the book side for the given order side. */
    BookSide side(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite book side for matching against. */
    BookSide oppositeSide(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Returns total active resting order count across both sides. */
    int openOrderCount() {
        return bids.openOrderCount() + asks.openOrderCount();
    }
}

/** Tracks the min and max trade prices executed during a single matching step. */
final class TradeRange {
    long minPrice = Long.MAX_VALUE;
    long maxPrice = Long.MIN_VALUE;
    boolean traded;

    /** Records an execution price. */
    void record(long price) {
        if (price < minPrice) {
            minPrice = price;
        }
        if (price > maxPrice) {
            maxPrice = price;
        }
        traded = true;
    }
}

/** Read-only simulator for FOK (Fill-Or-Kill) atomicity checks. */
final class FokSimulator {

    /** Returns true if the FOK request can be completely filled without mutating state. */
    static boolean canFillCompletely(PlaceRequest req, BookSide opposite) {
        long remaining = req.qty();
        for (Map.Entry<Long, PriceLevel> entry : opposite.levels().entrySet()) {
            if (!req.spec().side().crosses(OrderType.FOK, req.price(), entry.getKey())) {
                break;
            }
            remaining = simulateLevel(req.spec(), entry.getValue(), remaining);
            if (remaining <= 0L) {
                return remaining == 0L;
            }
        }
        return false;
    }

    /** Simulates filling against one price level; returns -1 on CANCEL_NEWEST abort. */
    private static long simulateLevel(OrderSpec incoming, PriceLevel level, long remaining) {
        if (incoming.stp() == StpMode.CANCEL_NEWEST) {
            return simulateCancelNewestLevel(incoming.account(), level, remaining);
        }
        for (Order resting : level.orders()) {
            boolean skip = incoming.stp() == StpMode.CANCEL_OLDEST
                && resting.spec.account().equals(incoming.account());
            if (skip) {
                continue;
            }
            remaining -= Math.min(remaining, resting.totalQty());
            if (remaining == 0L) {
                return 0L;
            }
        }
        return remaining;
    }

    /** Simulates exact FIFO + iceberg replenishment for CANCEL_NEWEST at one price level. */
    private static long simulateCancelNewestLevel(
            String account, PriceLevel level, long remaining) {
        Deque<long[]> queue = new ArrayDeque<>();
        for (Order o : level.orders()) {
            long sameAcct = o.spec.account().equals(account) ? 1L : 0L;
            queue.addLast(new long[] {sameAcct, o.visibleQty, o.hiddenQty, o.spec.displayQty()});
        }
        while (!queue.isEmpty() && remaining > 0L) {
            long[] slot = queue.pollFirst();
            if (slot[0] == 1L) {
                return -1L;
            }
            long fill = Math.min(remaining, slot[1]);
            remaining -= fill;
            slot[1] -= fill;
            if (slot[1] == 0L && slot[2] > 0L) {
                long nextVis = Math.min(slot[3], slot[2]);
                slot[1] = nextVis;
                slot[2] -= nextVis;
                queue.addLast(slot);
            }
        }
        return remaining;
    }
}

/** Executes price-time matching, iceberg replenishment, STP, and stop cascades. */
final class OrderMatcher {
    private final Map<Long, Order> activeOrders;
    private final RiskLedger risk;
    private final StringBuilder out;
    private long tradeSeq;
    private long prioSeq;

    /** Creates an OrderMatcher sharing active order index, risk ledger, and output buffer. */
    OrderMatcher(Map<Long, Order> activeOrders, RiskLedger risk, StringBuilder out) {
        this.activeOrders = activeOrders;
        this.risk = risk;
        this.out = out;
    }

    /** Allocates the next global time-priority sequence number. */
    long nextPrio() {
        return ++prioSeq;
    }

    /** Runs matching, remainder handling, and any triggered STOP_LIMIT cascade. */
    void executeAndCascade(Order incoming, SymbolBook book) {
        TradeRange range = executeMatch(incoming, book);
        if (range.traded) {
            cascadeStops(book, range);
        }
    }

    /** Runs Step D (matching) and Step E (remainder handling) for an incoming order. */
    private TradeRange executeMatch(Order incoming, SymbolBook book) {
        TradeRange range = new TradeRange();
        boolean cancelledNewest = matchAgainstBook(incoming, book, range);
        if (incoming.visibleQty > 0L && !cancelledNewest) {
            handleRemainder(incoming, book);
        }
        return range;
    }

    /** Matches an incoming order against the opposite book side; returns true if CANCEL_NEWEST. */
    private boolean matchAgainstBook(Order incoming, SymbolBook book, TradeRange range) {
        BookSide opposite = book.oppositeSide(incoming.spec.side());
        while (incoming.visibleQty > 0L) {
            PriceLevel best = opposite.bestLevel();
            if (best == null) {
                return false;
            }
            Order resting = best.first();
            if (!incoming.spec.side().crosses(incoming.spec.type(), incoming.price, resting.price)) {
                return false;
            }
            if (incoming.spec.stp() != StpMode.NONE
                    && incoming.spec.account().equals(resting.spec.account())) {
                if (incoming.spec.stp() == StpMode.CANCEL_NEWEST) {
                    emit("CANCELLED " + incoming.spec.id() + " STP");
                    incoming.visibleQty = 0L;
                    return true;
                }
                cancelRestingStp(resting, opposite);
                continue;
            }
            executeFill(incoming, resting, book, range);
        }
        return false;
    }

    /** Cancels a resting order due to CANCEL_OLDEST self-trade prevention. */
    private void cancelRestingStp(Order resting, BookSide opposite) {
        opposite.remove(resting);
        activeOrders.remove(resting.spec.id());
        risk.releaseExposure(resting.spec.account(), resting.totalNotional());
        emit("CANCELLED " + resting.spec.id() + " STP");
    }

    /** Executes a single fill between incoming and resting orders and handles replenishment. */
    private void executeFill(Order incoming, Order resting, SymbolBook book, TradeRange range) {
        BookSide opposite = book.oppositeSide(incoming.spec.side());
        long fillQty = Math.min(incoming.visibleQty, resting.visibleQty);
        long execPrice = resting.price;
        long buyId = incoming.spec.side() == Side.BUY ? incoming.spec.id() : resting.spec.id();
        long sellId = incoming.spec.side() == Side.SELL ? incoming.spec.id() : resting.spec.id();
        emit("TRADE " + (++tradeSeq) + " " + incoming.spec.symbol()
            + " " + buyId + " " + sellId + " " + execPrice + " " + fillQty);
        book.stats.recordTrade(execPrice, fillQty);
        range.record(execPrice);
        incoming.visibleQty -= fillQty;
        resting.visibleQty -= fillQty;
        opposite.levelAt(execPrice).adjustVisibleQty(-fillQty);
        risk.releaseExposure(resting.spec.account(), fillQty * resting.price);
        if (resting.visibleQty == 0L) {
            finalizeDepletedResting(resting, opposite);
        }
    }

    /** Replenishes a depleted iceberg order or removes a fully filled resting order. */
    private void finalizeDepletedResting(Order resting, BookSide opposite) {
        opposite.remove(resting);
        if (resting.replenish(++prioSeq)) {
            opposite.add(resting);
        } else {
            activeOrders.remove(resting.spec.id());
        }
    }

    /** Handles unmatched remainder after matching completes (Step E). */
    private void handleRemainder(Order incoming, SymbolBook book) {
        OrderType type = incoming.spec.type();
        if (type == OrderType.LIMIT || type == OrderType.ICEBERG) {
            incoming.configureRestingSlices(incoming.visibleQty);
            book.side(incoming.spec.side()).add(incoming);
            activeOrders.put(incoming.spec.id(), incoming);
            risk.addExposure(incoming.spec.account(), incoming.totalNotional());
        } else if (type == OrderType.IOC) {
            emit("CANCELLED " + incoming.spec.id() + " IOC");
        } else if (type == OrderType.MARKET) {
            emit("CANCELLED " + incoming.spec.id() + " MARKET_UNFILLED");
        }
    }

    /** Executes BFS cascade of triggered STOP_LIMIT orders (Step F). */
    private void cascadeStops(SymbolBook book, TradeRange initialRange) {
        Deque<Order> queue = new ArrayDeque<>(
            book.stops.popTriggered(initialRange.minPrice, initialRange.maxPrice)
        );
        while (!queue.isEmpty()) {
            Order stop = queue.pollFirst();
            activeOrders.remove(stop.spec.id());
            risk.releaseExposure(stop.spec.account(), stop.totalNotional());
            emit("TRIGGERED " + stop.spec.id());
            OrderSpec old = stop.spec;
            OrderSpec limitSpec = new OrderSpec(
                old.id(), old.account(), old.symbol(), old.side(),
                OrderType.LIMIT, old.stp(), 0L, 0L
            );
            TradeRange nextRange = executeMatch(
                new Order(limitSpec, stop.price, stop.totalQty(), ++prioSeq), book
            );
            if (nextRange.traded) {
                queue.addAll(book.stops.popTriggered(nextRange.minPrice, nextRange.maxPrice));
            }
        }
    }

    /** Appends a single output line. */
    private void emit(String line) {
        out.append(line).append('\n');
    }
}

/** Core matching engine coordinating risk, books, stops, and command lifecycle. */
final class MatchingEngine {
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, Order> activeOrders = new HashMap<>();
    private final RiskLedger risk = new RiskLedger();
    private final OrderMatcher matcher;
    private final StringBuilder out;

    /** Creates a matching engine writing events to the provided output buffer. */
    MatchingEngine(StringBuilder out) {
        this.out = out;
        this.matcher = new OrderMatcher(activeOrders, risk, out);
    }

    /** Configures an account's open-notional risk cap. */
    void setRisk(String account, long maxNotional) {
        risk.setLimit(account, maxNotional);
    }

    /** Processes a PLACE command. */
    void place(PlaceRequest req) {
        OrderSpec spec = req.spec();
        if (spec.type().requiresRiskCheck()
                && risk.wouldExceed(spec.account(), req.qty() * req.price())) {
            out.append("REJECTED ").append(spec.id()).append(" RISK_LIMIT\n");
            return;
        }
        if (spec.type() == OrderType.STOP_LIMIT) {
            registerStop(req);
            return;
        }
        SymbolBook book = bookFor(spec.symbol());
        if (spec.type() == OrderType.FOK
                && !FokSimulator.canFillCompletely(req, book.oppositeSide(spec.side()))) {
            out.append("REJECTED ").append(spec.id()).append(" FOK_UNFILLABLE\n");
            return;
        }
        matcher.executeAndCascade(new Order(spec, req.price(), req.qty(), matcher.nextPrio()), book);
    }

    /** Cancels an active resting or pending stop order by ID. */
    void cancel(long orderId) {
        Order order = activeOrders.remove(orderId);
        if (order == null) {
            out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
            return;
        }
        SymbolBook book = bookFor(order.spec.symbol());
        if (order.pendingStop) {
            book.stops.remove(order);
        } else {
            book.side(order.spec.side()).remove(order);
        }
        risk.releaseExposure(order.spec.account(), order.totalNotional());
        out.append("CANCELLED ").append(orderId).append(" USER\n");
    }

    /** Modifies an active resting LIMIT or ICEBERG order's price and quantity. */
    void modify(long orderId, long newPrice, long newQty) {
        Order order = activeOrders.get(orderId);
        if (order == null || order.pendingStop) {
            out.append("ERR ").append(orderId).append(" NOT_MODIFIABLE\n");
            return;
        }
        long oldNotional = order.totalNotional();
        long newNotional = newQty * newPrice;
        if (risk.wouldExceed(order.spec.account(), newNotional - oldNotional)) {
            out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
            return;
        }
        out.append("MODIFIED ").append(orderId).append('\n');
        risk.releaseExposure(order.spec.account(), oldNotional);
        SymbolBook book = bookFor(order.spec.symbol());
        if (newPrice == order.price && newQty <= order.totalQty()) {
            applyInPlaceModify(order, book, newQty, newNotional);
        } else {
            applyResetModify(order, book, newPrice, newQty);
        }
    }

    /** Emits the L2 visible order book snapshot for a symbol. */
    void emitBook(String symbol, int depth) {
        SymbolBook book = bookFor(symbol);
        out.append("BOOK ").append(symbol)
            .append(" BIDS ").append(book.bids.formatDepth(depth))
            .append(" ASKS ").append(book.asks.formatDepth(depth)).append('\n');
    }

    /** Emits execution and order count statistics for a symbol. */
    void emitStats(String symbol) {
        SymbolBook book = bookFor(symbol);
        out.append(book.stats.format(symbol, book.openOrderCount(), book.stops.count())).append('\n');
    }

    /** Registers a pending STOP_LIMIT order and reserves its notional. */
    private void registerStop(PlaceRequest req) {
        Order order = new Order(req.spec(), req.price(), req.qty(), matcher.nextPrio());
        order.pendingStop = true;
        bookFor(req.spec().symbol()).stops.add(order);
        activeOrders.put(order.spec.id(), order);
        risk.addExposure(order.spec.account(), order.totalNotional());
    }

    /** Shrinks an order in place while preserving its time priority. */
    private void applyInPlaceModify(
            Order order, SymbolBook book, long newQty, long newNotional) {
        long oldVisible = order.visibleQty;
        if (order.spec.type() == OrderType.ICEBERG) {
            order.visibleQty = Math.min(oldVisible, newQty);
            order.hiddenQty = newQty - order.visibleQty;
        } else {
            order.visibleQty = newQty;
            order.hiddenQty = 0L;
        }
        book.side(order.spec.side()).levelAt(order.price)
            .adjustVisibleQty(order.visibleQty - oldVisible);
        risk.addExposure(order.spec.account(), newNotional);
    }

    /** Removes a modified order, resets priority, and re-matches it aggressively. */
    private void applyResetModify(Order order, SymbolBook book, long newPrice, long newQty) {
        book.side(order.spec.side()).remove(order);
        activeOrders.remove(order.spec.id());
        order.price = newPrice;
        order.visibleQty = newQty;
        order.hiddenQty = 0L;
        order.prio = matcher.nextPrio();
        matcher.executeAndCascade(order, book);
    }

    /** Returns or creates the SymbolBook for the given symbol. */
    private SymbolBook bookFor(String symbol) {
        return books.computeIfAbsent(symbol, k -> new SymbolBook());
    }
}

/** Parses whitespace-delimited command lines and dispatches to MatchingEngine. */
final class CommandDispatcher {
    private final MatchingEngine engine;

    /** Creates a dispatcher bound to the given engine. */
    CommandDispatcher(MatchingEngine engine) {
        this.engine = engine;
    }

    /** Parses and executes a single trimmed command line. */
    void dispatch(String line) {
        String[] tokens = line.split("\\s+");
        switch (tokens[0]) {
            case "RISK" -> engine.setRisk(tokens[1], Long.parseLong(tokens[2]));
            case "PLACE" -> engine.place(parsePlace(tokens));
            case "CANCEL" -> engine.cancel(Long.parseLong(tokens[1]));
            case "MODIFY" -> engine.modify(
                Long.parseLong(tokens[1]),
                Long.parseLong(tokens[2]),
                Long.parseLong(tokens[3])
            );
            case "BOOK" -> engine.emitBook(tokens[1], Integer.parseInt(tokens[2]));
            case "STATS" -> engine.emitStats(tokens[1]);
            default -> throw new IllegalArgumentException("Unknown command: " + tokens[0]);
        }
    }

    /** Parses a PLACE command token array into a PlaceRequest. */
    private PlaceRequest parsePlace(String[] t) {
        OrderType type = OrderType.valueOf(t[5]);
        long extra = Long.parseLong(t[8]);
        long displayQty = type == OrderType.ICEBERG ? extra : 0L;
        long stopPrice = type == OrderType.STOP_LIMIT ? extra : 0L;
        OrderSpec spec = new OrderSpec(
            Long.parseLong(t[1]),
            t[2],
            t[3],
            Side.valueOf(t[4]),
            type,
            StpMode.valueOf(t[9]),
            displayQty,
            stopPrice
        );
        return new PlaceRequest(spec, Long.parseLong(t[6]), Long.parseLong(t[7]));
    }
}
