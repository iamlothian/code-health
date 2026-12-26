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
