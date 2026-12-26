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
