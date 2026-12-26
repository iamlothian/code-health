import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.StringTokenizer;
import java.util.TreeMap;

/**
 * Deterministic multi-symbol Limit Order Book and Risk-Checked Matching Engine.
 */
public class Solution {

    /**
     * Entry point: reads commands from stdin and writes event outputs to stdout.
     *
     * @param args command-line arguments (unused)
     * @throws IOException if reading from stdin fails
     */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        EventLog log = new EventLog();
        MatchingEngine engine = new MatchingEngine(log);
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
        System.out.print(log.drain());
    }
}

/** Order side (BUY or SELL). */
enum Side {
    BUY, SELL;

    /**
     * Parses a side token.
     *
     * @param token input string
     * @return parsed Side
     */
    static Side parse(String token) {
        return "BUY".equals(token) ? BUY : SELL;
    }
}

/** Supported order types. */
enum OrderType {
    LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT;

    /**
     * Parses an order type token.
     *
     * @param token input string
     * @return parsed OrderType
     */
    static OrderType parse(String token) {
        return OrderType.valueOf(token);
    }
}

/** Self-trade prevention modes. */
enum StpMode {
    NONE, CANCEL_NEWEST, CANCEL_OLDEST;

    /**
     * Parses an STP mode token.
     *
     * @param token input string
     * @return parsed StpMode
     */
    static StpMode parse(String token) {
        return StpMode.valueOf(token);
    }
}

/** Immutable order metadata shared across lifecycle states. */
record OrderSpec(
        long id,
        String account,
        String symbol,
        Side side,
        long displayQty,
        long stopPrice,
        StpMode stp) {
}

/** Mutable order state tracked on the book or in pending stops. */
final class Order {
    final OrderSpec spec;
    OrderType type;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean isStop;

    /**
     * Creates a new order instance.
     *
     * @param spec immutable order metadata
     * @param type order type
     * @param price limit price (0 for MARKET)
     * @param qty initial total quantity
     */
    Order(OrderSpec spec, OrderType type, long price, long qty) {
        this.spec = spec;
        this.type = type;
        this.price = price;
        this.visibleQty = qty;
    }

    /**
     * Returns total remaining quantity (visible plus hidden).
     *
     * @return total remaining quantity
     */
    long totalQty() {
        return visibleQty + hiddenQty;
    }
}

/** FIFO queue of resting orders at a single price level. */
final class PriceLevel {
    final long price;
    long visibleQty;
    final LinkedHashMap<Long, Order> orders = new LinkedHashMap<>();

    /**
     * Creates a price level.
     *
     * @param price level price
     */
    PriceLevel(long price) {
        this.price = price;
    }

    /**
     * Appends an order to the back of this level's FIFO queue.
     *
     * @param order resting order
     */
    void addOrder(Order order) {
        orders.put(order.spec.id(), order);
        visibleQty += order.visibleQty;
    }

    /**
     * Removes an order from this level.
     *
     * @param order resting order
     */
    void removeOrder(Order order) {
        if (orders.remove(order.spec.id()) != null) {
            visibleQty -= order.visibleQty;
        }
    }

    /**
     * Returns the oldest resting order at this price level.
     *
     * @return first order or null if empty
     */
    Order peekFirst() {
        return orders.isEmpty() ? null : orders.values().iterator().next();
    }
}

/** Per-symbol trade statistics. */
final class SymbolStats {
    long tradeCount;
    long totalVol;
    long totalNotional;
    Long lastTradePrice;

    /**
     * Records an executed trade.
     *
     * @param price execution price
     * @param qty executed quantity
     */
    void recordTrade(long price, long qty) {
        tradeCount++;
        totalVol += qty;
        totalNotional += qty * price;
        lastTradePrice = price;
    }
}

/** Per-symbol order book, pending stops, and trade statistics. */
final class SymbolBook {
    final String symbol;
    final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    final Map<Long, Order> pendingStops = new LinkedHashMap<>();
    final SymbolStats stats = new SymbolStats();
    int openOrderCount;

    /**
     * Creates a book for a symbol.
     *
     * @param symbol symbol name
     */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /**
     * Returns the book side map for the given side.
     *
     * @param side BUY or SELL
     * @return bids or asks map
     */
    TreeMap<Long, PriceLevel> sideMap(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /**
     * Adds a resting order to the book.
     *
     * @param order resting order
     */
    void addResting(Order order) {
        TreeMap<Long, PriceLevel> map = sideMap(order.spec.side());
        PriceLevel level = map.computeIfAbsent(order.price, PriceLevel::new);
        level.addOrder(order);
        openOrderCount++;
    }

    /**
     * Removes a resting order from the book.
     *
     * @param order resting order
     */
    void removeResting(Order order) {
        TreeMap<Long, PriceLevel> map = sideMap(order.spec.side());
        PriceLevel level = map.get(order.price);
        if (level != null) {
            level.removeOrder(order);
            if (level.orders.isEmpty()) {
                map.remove(order.price);
            }
        }
        openOrderCount--;
    }
}

/** Tracks per-account open notional exposure and enforces risk caps. */
final class RiskManager {
    private final Map<String, Long> maxNotional = new HashMap<>();
    private final Map<String, Long> openNotional = new HashMap<>();

    /**
     * Sets or updates the open-notional cap for an account.
     *
     * @param account account identifier
     * @param cap maximum allowed open notional
     */
    void setLimit(String account, long cap) {
        maxNotional.put(account, cap);
    }

    /**
     * Checks whether adding delta notional would exceed the account cap.
     *
     * @param account account identifier
     * @param deltaNotional additional notional (may be negative)
     * @return true if allowed, false if risk limit exceeded
     */
    boolean canAccept(String account, long deltaNotional) {
        Long cap = maxNotional.get(account);
        if (cap == null) {
            return true;
        }
        long current = openNotional.getOrDefault(account, 0L);
        return current + deltaNotional <= cap;
    }

    /**
     * Adjusts an account's open notional by delta.
     *
     * @param account account identifier
     * @param delta notional change
     */
    void adjust(String account, long delta) {
        if (delta == 0L) {
            return;
        }
        openNotional.put(account, openNotional.getOrDefault(account, 0L) + delta);
    }
}

/** Tracks min/max execution prices within a single matching step. */
final class TradeRange {
    boolean hasTrades;
    long minPrice = Long.MAX_VALUE;
    long maxPrice = Long.MIN_VALUE;

    /**
     * Updates the min/max trade price range.
     *
     * @param price executed trade price
     */
    void record(long price) {
        hasTrades = true;
        if (price < minPrice) {
            minPrice = price;
        }
        if (price > maxPrice) {
            maxPrice = price;
        }
    }
}

/** Formats and buffers all engine output events. */
final class EventLog {
    private final StringBuilder out = new StringBuilder();

    /**
     * Appends a raw formatted line.
     *
     * @param line formatted event line without trailing newline
     */
    void emit(String line) {
        out.append(line).append('\n');
    }

    /**
     * Emits a TRADE event.
     *
     * @param seq global trade sequence
     * @param symbol trading symbol
     * @param buyId buy order id
     * @param sellId sell order id
     * @param price execution price
     * @param qty executed quantity
     */
    void trade(long seq, String symbol, long buyId, long sellId, long price, long qty) {
        emit(String.format("TRADE %d %s %d %d %d %d", seq, symbol, buyId, sellId, price, qty));
    }

    /**
     * Emits a simple two-token status event (TRIGGERED, MODIFIED).
     *
     * @param tag event tag
     * @param orderId order identifier
     */
    void orderEvent(String tag, long orderId) {
        emit(tag + " " + orderId);
    }

    /**
     * Emits a three-token order event with a reason (REJECTED, CANCELLED, ERR).
     *
     * @param tag event tag
     * @param orderId order identifier
     * @param reason reason code
     */
    void orderReason(String tag, long orderId, String reason) {
        emit(tag + " " + orderId + " " + reason);
    }

    /**
     * Returns all buffered output.
     *
     * @return output string
     */
    String drain() {
        return out.toString();
    }
}

/** Shared sequence counters and active order registry. */
final class EngineState {
    final Map<String, SymbolBook> books = new HashMap<>();
    final Map<Long, Order> activeOrders = new HashMap<>();
    final RiskManager risk = new RiskManager();
    final EventLog log;
    long tradeSeq;
    long prioSeq;

    /**
     * Creates engine state with an output log.
     *
     * @param log event logger
     */
    EngineState(EventLog log) {
        this.log = log;
    }

    /**
     * Returns or creates the order book for a symbol.
     *
     * @param symbol symbol name
     * @return symbol book
     */
    SymbolBook book(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    /**
     * Allocates the next global priority sequence number.
     *
     * @return next prio
     */
    long nextPrio() {
        return ++prioSeq;
    }
}

/** Executes price-time matching, FOK simulation, iceberg replenishment, and remainder handling. */
final class BookMatcher {
    private final EngineState state;

    /**
     * Creates a matcher backed by shared engine state.
     *
     * @param state shared engine state
     */
    BookMatcher(EngineState state) {
        this.state = state;
    }

    /**
     * Simulates an FOK order without mutating state.
     *
     * @param book symbol book
     * @param incoming incoming FOK order
     * @return true if the full quantity can be filled
     */
    boolean canFillFok(SymbolBook book, Order incoming) {
        Side oppSide = oppositeSide(incoming.spec.side());
        long needed = incoming.visibleQty;
        for (PriceLevel level : book.sideMap(oppSide).values()) {
            if (!pricesCross(incoming, level.price)) {
                break;
            }
            for (Order resting : level.orders.values()) {
                if (isSelfTrade(incoming, resting)) {
                    if (incoming.spec.stp() == StpMode.CANCEL_NEWEST) {
                        return false;
                    }
                    continue;
                }
                needed -= resting.totalQty();
                if (needed <= 0L) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Matches an incoming order against the opposite side and rests any remainder.
     *
     * @param book symbol book
     * @param incoming incoming order
     * @return executed trade price range
     */
    TradeRange matchAndRest(SymbolBook book, Order incoming) {
        TradeRange range = new TradeRange();
        TreeMap<Long, PriceLevel> oppMap = book.sideMap(oppositeSide(incoming.spec.side()));
        boolean cancelledNewest = false;

        while (incoming.visibleQty > 0L && !oppMap.isEmpty()) {
            PriceLevel bestLevel = oppMap.firstEntry().getValue();
            if (!pricesCross(incoming, bestLevel.price)) {
                break;
            }
            Order resting = bestLevel.peekFirst();
            if (isSelfTrade(incoming, resting)) {
                if (incoming.spec.stp() == StpMode.CANCEL_NEWEST) {
                    state.log.orderReason("CANCELLED", incoming.spec.id(), "STP");
                    cancelledNewest = true;
                    break;
                }
                cancelResting(book, resting, "STP");
                continue;
            }
            executeFill(book, incoming, resting, bestLevel, range);
        }

        if (incoming.visibleQty > 0L && !cancelledNewest) {
            handleRemainder(book, incoming);
        }
        return range;
    }

    /**
     * Cancels a resting order and releases its open notional.
     *
     * @param book symbol book
     * @param resting resting order
     * @param reason cancellation reason
     */
    void cancelResting(SymbolBook book, Order resting, String reason) {
        book.removeResting(resting);
        state.activeOrders.remove(resting.spec.id());
        state.risk.adjust(resting.spec.account(), -(resting.totalQty() * resting.price));
        state.log.orderReason("CANCELLED", resting.spec.id(), reason);
    }

    private void executeFill(SymbolBook book, Order incoming, Order resting,
                             PriceLevel level, TradeRange range) {
        long fillQty = Math.min(incoming.visibleQty, resting.visibleQty);
        long execPrice = resting.price;
        long buyId = (incoming.spec.side() == Side.BUY) ? incoming.spec.id() : resting.spec.id();
        long sellId = (incoming.spec.side() == Side.SELL) ? incoming.spec.id() : resting.spec.id();

        state.tradeSeq++;
        state.log.trade(state.tradeSeq, book.symbol, buyId, sellId, execPrice, fillQty);
        book.stats.recordTrade(execPrice, fillQty);
        range.record(execPrice);

        incoming.visibleQty -= fillQty;
        resting.visibleQty -= fillQty;
        level.visibleQty -= fillQty;
        state.risk.adjust(resting.spec.account(), -(fillQty * resting.price));

        if (resting.visibleQty == 0L) {
            replenishOrRemove(book, resting);
        }
    }

    private void replenishOrRemove(SymbolBook book, Order resting) {
        book.removeResting(resting);
        if (resting.hiddenQty > 0L) {
            long slice = Math.min(resting.spec.displayQty(), resting.hiddenQty);
            resting.visibleQty = slice;
            resting.hiddenQty -= slice;
            resting.prio = state.nextPrio();
            book.addResting(resting);
        } else {
            state.activeOrders.remove(resting.spec.id());
        }
    }

    private void handleRemainder(SymbolBook book, Order incoming) {
        if (incoming.type == OrderType.LIMIT) {
            restOrder(book, incoming, incoming.visibleQty, 0L);
        } else if (incoming.type == OrderType.ICEBERG) {
            long total = incoming.visibleQty;
            long vis = Math.min(incoming.spec.displayQty(), total);
            restOrder(book, incoming, vis, total - vis);
        } else if (incoming.type == OrderType.IOC) {
            state.log.orderReason("CANCELLED", incoming.spec.id(), "IOC");
        } else if (incoming.type == OrderType.MARKET) {
            state.log.orderReason("CANCELLED", incoming.spec.id(), "MARKET_UNFILLED");
        }
    }

    private void restOrder(SymbolBook book, Order order, long vis, long hidden) {
        order.visibleQty = vis;
        order.hiddenQty = hidden;
        book.addResting(order);
        state.activeOrders.put(order.spec.id(), order);
        state.risk.adjust(order.spec.account(), (vis + hidden) * order.price);
    }

    private boolean isSelfTrade(Order incoming, Order resting) {
        return incoming.spec.stp() != StpMode.NONE
                && incoming.spec.account().equals(resting.spec.account());
    }

    private boolean pricesCross(Order incoming, long restingPrice) {
        if (incoming.type == OrderType.MARKET) {
            return true;
        }
        return incoming.spec.side() == Side.BUY
                ? restingPrice <= incoming.price
                : restingPrice >= incoming.price;
    }

    private Side oppositeSide(Side side) {
        return side == Side.BUY ? Side.SELL : Side.BUY;
    }
}

/** Manages pending STOP_LIMIT orders and BFS trigger cascades. */
final class StopCascadeRunner {
    private final EngineState state;
    private final BookMatcher matcher;

    /**
     * Creates a stop cascade runner.
     *
     * @param state shared engine state
     * @param matcher book matcher
     */
    StopCascadeRunner(EngineState state, BookMatcher matcher) {
        this.state = state;
        this.matcher = matcher;
    }

    /**
     * Submits a new pending STOP_LIMIT order.
     *
     * @param book symbol book
     * @param stop stop order
     */
    void submit(SymbolBook book, Order stop) {
        stop.prio = state.nextPrio();
        stop.isStop = true;
        book.pendingStops.put(stop.spec.id(), stop);
        state.activeOrders.put(stop.spec.id(), stop);
        state.risk.adjust(stop.spec.account(), stop.visibleQty * stop.price);
    }

    /**
     * Runs breadth-first stop-limit trigger cascade after trades occur.
     *
     * @param book symbol book
     * @param initialRange trade price range from the triggering match
     */
    void runCascade(SymbolBook book, TradeRange initialRange) {
        Queue<Order> queue = new ArrayDeque<>();
        enqueueTriggered(book, initialRange, queue);
        while (!queue.isEmpty()) {
            Order stop = queue.poll();
            state.log.orderEvent("TRIGGERED", stop.spec.id());
            state.risk.adjust(stop.spec.account(), -(stop.visibleQty * stop.price));
            stop.isStop = false;
            stop.type = OrderType.LIMIT;
            stop.prio = state.nextPrio();
            TradeRange nextRange = matcher.matchAndRest(book, stop);
            if (nextRange.hasTrades) {
                enqueueTriggered(book, nextRange, queue);
            }
        }
    }

    private void enqueueTriggered(SymbolBook book, TradeRange range, Queue<Order> queue) {
        if (book.pendingStops.isEmpty()) {
            return;
        }
        List<Order> triggered = new ArrayList<>();
        for (Order stop : book.pendingStops.values()) {
            boolean fire = (stop.spec.side() == Side.BUY)
                    ? stop.spec.stopPrice() <= range.maxPrice
                    : stop.spec.stopPrice() >= range.minPrice;
            if (fire) {
                triggered.add(stop);
            }
        }
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        for (Order stop : triggered) {
            book.pendingStops.remove(stop.spec.id());
            state.activeOrders.remove(stop.spec.id());
            queue.add(stop);
        }
    }
}

/** Formats BOOK and STATS query outputs. */
final class BookReporter {
    private final EngineState state;

    /**
     * Creates a book reporter.
     *
     * @param state shared engine state
     */
    BookReporter(EngineState state) {
        this.state = state;
    }

    /**
     * Emits BOOK L2 snapshot for a symbol.
     *
     * @param symbol symbol name
     * @param depth maximum price levels per side
     */
    void reportBook(String symbol, int depth) {
        SymbolBook book = state.books.get(symbol);
        String bidsStr = formatSide(book == null ? null : book.bids, depth);
        String asksStr = formatSide(book == null ? null : book.asks, depth);
        state.log.emit("BOOK " + symbol + " BIDS " + bidsStr + " ASKS " + asksStr);
    }

    /**
     * Emits STATS summary for a symbol.
     *
     * @param symbol symbol name
     */
    void reportStats(String symbol) {
        SymbolBook book = state.books.get(symbol);
        if (book == null) {
            state.log.emit("STATS " + symbol + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        SymbolStats s = book.stats;
        String lastStr = (s.lastTradePrice == null) ? "NONE" : Long.toString(s.lastTradePrice);
        state.log.emit(String.format("STATS %s TRADES %d VOL %d NOTIONAL %d LAST %s OPEN %d STOPS %d",
                symbol, s.tradeCount, s.totalVol, s.totalNotional,
                lastStr, book.openOrderCount, book.pendingStops.size()));
    }

    private String formatSide(TreeMap<Long, PriceLevel> sideMap, int depth) {
        if (sideMap == null || sideMap.isEmpty() || depth <= 0) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (PriceLevel level : sideMap.values()) {
            if (level.visibleQty <= 0L) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.visibleQty);
            count++;
            if (count >= depth) {
                break;
            }
        }
        return count == 0 ? "NONE" : sb.toString();
    }
}

/** Dispatches parsed commands to the matching, risk, stop, and reporting subsystems. */
final class MatchingEngine {
    private final EngineState state;
    private final BookMatcher matcher;
    private final StopCascadeRunner stops;
    private final BookReporter reporter;

    /**
     * Creates a matching engine writing events to the given log.
     *
     * @param log event logger
     */
    MatchingEngine(EventLog log) {
        this.state = new EngineState(log);
        this.matcher = new BookMatcher(state);
        this.stops = new StopCascadeRunner(state, matcher);
        this.reporter = new BookReporter(state);
    }

    /**
     * Parses and executes a single command line.
     *
     * @param line trimmed non-empty command line
     */
    void executeLine(String line) {
        StringTokenizer st = new StringTokenizer(line);
        String cmd = st.nextToken();
        switch (cmd) {
            case "RISK" -> state.risk.setLimit(st.nextToken(), Long.parseLong(st.nextToken()));
            case "PLACE" -> handlePlace(st);
            case "CANCEL" -> handleCancel(Long.parseLong(st.nextToken()));
            case "MODIFY" -> handleModify(st);
            case "BOOK" -> reporter.reportBook(st.nextToken(), Integer.parseInt(st.nextToken()));
            case "STATS" -> reporter.reportStats(st.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }

    private void handlePlace(StringTokenizer st) {
        long id = Long.parseLong(st.nextToken());
        String account = st.nextToken();
        String symbol = st.nextToken();
        Side side = Side.parse(st.nextToken());
        OrderType type = OrderType.parse(st.nextToken());
        long price = Long.parseLong(st.nextToken());
        long qty = Long.parseLong(st.nextToken());
        long extra = Long.parseLong(st.nextToken());
        StpMode stp = StpMode.parse(st.nextToken());

        if (requiresRiskCheck(type) && !state.risk.canAccept(account, qty * price)) {
            state.log.orderReason("REJECTED", id, "RISK_LIMIT");
            return;
        }
        long disp = (type == OrderType.ICEBERG) ? extra : 0L;
        long stopPx = (type == OrderType.STOP_LIMIT) ? extra : 0L;
        Order order = new Order(new OrderSpec(id, account, symbol, side, disp, stopPx, stp), type, price, qty);
        executePlace(state.book(symbol), order);
    }

    private void executePlace(SymbolBook book, Order order) {
        if (order.type == OrderType.STOP_LIMIT) {
            stops.submit(book, order);
            return;
        }
        if (order.type == OrderType.FOK && !matcher.canFillFok(book, order)) {
            state.log.orderReason("REJECTED", order.spec.id(), "FOK_UNFILLABLE");
            return;
        }
        order.prio = state.nextPrio();
        TradeRange range = matcher.matchAndRest(book, order);
        if (range.hasTrades) {
            stops.runCascade(book, range);
        }
    }

    private boolean requiresRiskCheck(OrderType type) {
        return type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT;
    }

    private void handleCancel(long orderId) {
        Order order = state.activeOrders.get(orderId);
        if (order == null) {
            state.log.orderReason("ERR", orderId, "NOT_FOUND");
            return;
        }
        SymbolBook book = state.book(order.spec.symbol());
        if (order.isStop) {
            book.pendingStops.remove(orderId);
            state.activeOrders.remove(orderId);
            state.risk.adjust(order.spec.account(), -(order.totalQty() * order.price));
            state.log.orderReason("CANCELLED", orderId, "USER");
        } else {
            matcher.cancelResting(book, order, "USER");
        }
    }

    private void handleModify(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        long newPrice = Long.parseLong(st.nextToken());
        long newQty = Long.parseLong(st.nextToken());

        Order order = state.activeOrders.get(orderId);
        if (order == null || order.isStop) {
            state.log.orderReason("ERR", orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldNotional = order.totalQty() * order.price;
        long newNotional = newQty * newPrice;
        if (!state.risk.canAccept(order.spec.account(), newNotional - oldNotional)) {
            state.log.orderReason("REJECTED", orderId, "RISK_LIMIT");
            return;
        }

        state.log.orderEvent("MODIFIED", orderId);
        state.risk.adjust(order.spec.account(), -oldNotional);
        SymbolBook book = state.book(order.spec.symbol());

        if (newPrice == order.price && newQty <= order.totalQty()) {
            modifyInPlace(book, order, newQty);
            state.risk.adjust(order.spec.account(), newNotional);
            return;
        }
        repriceAndMatch(book, order, newPrice, newQty);
    }

    private void modifyInPlace(SymbolBook book, Order order, long newQty) {
        PriceLevel level = book.sideMap(order.spec.side()).get(order.price);
        long oldVis = order.visibleQty;
        if (order.type == OrderType.LIMIT) {
            order.visibleQty = newQty;
        } else {
            long newVis = Math.min(oldVis, newQty);
            order.visibleQty = newVis;
            order.hiddenQty = newQty - newVis;
        }
        level.visibleQty += (order.visibleQty - oldVis);
    }

    private void repriceAndMatch(SymbolBook book, Order order, long newPrice, long newQty) {
        book.removeResting(order);
        state.activeOrders.remove(order.spec.id());
        order.price = newPrice;
        order.visibleQty = newQty;
        order.hiddenQty = 0L;
        order.prio = state.nextPrio();
        TradeRange range = matcher.matchAndRest(book, order);
        if (range.hasTrades) {
            stops.runCascade(book, range);
        }
    }
}
