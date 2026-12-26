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
import java.util.TreeMap;

/** Entry point for the Aegis Limit Order Book and Continuous Clearing Engine. */
public class Solution {
    /** Reads commands from stdin and writes event/query outputs to stdout. */
    public static void main(String[] args) throws IOException {
        OrderBookEngine engine = new OrderBookEngine();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(System.in, StandardCharsets.UTF_8));
             BufferedWriter writer = new BufferedWriter(
                new OutputStreamWriter(System.out, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!CommandParser.dispatch(line, engine)) {
                    break;
                }
            }
            engine.flushEvents(writer);
            writer.flush();
        }
    }
}

/** Order side in the limit order book. */
enum Side {
    BUY,
    SELL;

    /** Checks whether an incoming order price crosses a resting order price. */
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

    /** Returns true if this order type is subject to pre-trade open-notional risk limits. */
    boolean requiresRiskCheck() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }
}

/** Self-trade prevention behavior. */
enum StpMode {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Immutable order identity and configuration shared across lifecycle phases. */
record OrderSpec(
        long orderId,
        String account,
        String symbol,
        Side side,
        OrderType type,
        long displayQty,
        StpMode stp) {

    /** Creates a copy of this spec converted to a standard LIMIT order after stop trigger. */
    OrderSpec asTriggeredLimit() {
        return new OrderSpec(orderId, account, symbol, side, OrderType.LIMIT, 0L, stp);
    }
}

/** Parsed PLACE command payload. */
record PlaceRequest(
        OrderSpec spec,
        long price,
        long qty,
        long stopPrice) {
}

/** Pending untriggered STOP_LIMIT order. */
record StopOrder(
        OrderSpec spec,
        long limitPrice,
        long qty,
        long stopPrice,
        long submissionPrio) {

    /** Returns total notional reserved by this pending stop order. */
    long notional() {
        return qty * limitPrice;
    }
}

/** Active resting LIMIT or ICEBERG order on the book. */
final class RestingOrder {
    final OrderSpec spec;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;

    /** Creates a resting order with explicit visible and hidden quantities. */
    RestingOrder(OrderSpec spec, long price, long visibleQty, long hiddenQty) {
        this.spec = spec;
        this.price = price;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
    }

    /** Returns total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns total open notional for this resting order. */
    long notional() {
        return totalQty() * price;
    }

    /** Replenishes visible slice from hidden reserve if any remains; returns new visible qty. */
    long replenish(long newPrio) {
        long slice = Math.min(spec.displayQty(), hiddenQty);
        visibleQty = slice;
        hiddenQty -= slice;
        prio = newPrio;
        return slice;
    }
}

/** FIFO queue and aggregated visible quantity for a single price level. */
final class PriceLevel {
    final long price;
    final LinkedHashMap<Long, RestingOrder> orders = new LinkedHashMap<>();
    long visibleQty;

    /** Creates an empty price level for the given price. */
    PriceLevel(long price) {
        this.price = price;
    }

    /** Appends a resting order to the back of this level's FIFO queue. */
    void addOrder(RestingOrder order) {
        orders.put(order.spec.orderId(), order);
        visibleQty += order.visibleQty;
    }

    /** Removes a resting order from this level and subtracts its visible quantity. */
    void removeOrder(RestingOrder order) {
        if (orders.remove(order.spec.orderId()) != null) {
            visibleQty -= order.visibleQty;
        }
    }

    /** Returns the highest-priority resting order at this price level, or null if empty. */
    RestingOrder firstOrder() {
        return orders.isEmpty() ? null : orders.firstEntry().getValue();
    }

    /** Adjusts the cached aggregated visible quantity by delta. */
    void adjustVisibleQty(long delta) {
        visibleQty += delta;
    }

    /** Returns true when no resting orders remain at this level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** Tracks per-account open notional limits and active exposure. */
final class RiskLedger {
    private final Map<String, Long> maxNotionalByAccount = new HashMap<>();
    private final Map<String, Long> openNotionalByAccount = new HashMap<>();

    /** Sets or updates the open-notional cap for an account. */
    void setLimit(String account, long maxNotional) {
        maxNotionalByAccount.put(account, maxNotional);
    }

    /** Checks whether adding delta to the account's open notional stays within its limit. */
    boolean allowsDelta(String account, long delta) {
        Long limit = maxNotionalByAccount.get(account);
        if (limit == null) {
            return true;
        }
        return openNotional(account) + delta <= limit;
    }

    /** Adds notional exposure to the account. */
    void addNotional(String account, long amount) {
        if (amount != 0L) {
            openNotionalByAccount.put(account, openNotional(account) + amount);
        }
    }

    /** Releases notional exposure from the account. */
    void releaseNotional(String account, long amount) {
        if (amount != 0L) {
            openNotionalByAccount.put(account, openNotional(account) - amount);
        }
    }

    /** Returns current open notional exposure for an account. */
    private long openNotional(String account) {
        return openNotionalByAccount.getOrDefault(account, 0L);
    }
}

/** Per-symbol trade statistics accumulator. */
final class SymbolStats {
    private long tradeCount;
    private long totalVol;
    private long totalNotional;
    private long lastTradePrice;
    private boolean hasTrade;

    /** Records an executed trade's price and quantity. */
    void recordTrade(long price, long qty) {
        tradeCount++;
        totalVol += qty;
        totalNotional += qty * price;
        lastTradePrice = price;
        hasTrade = true;
    }

    /** Formats the STATS output line for this symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String lastStr = hasTrade ? Long.toString(lastTradePrice) : "NONE";
        return "STATS " + symbol
                + " TRADES " + tradeCount
                + " VOL " + totalVol
                + " NOTIONAL " + totalNotional
                + " LAST " + lastStr
                + " OPEN " + openCount
                + " STOPS " + stopCount;
    }
}

/** Stores and triggers pending STOP_LIMIT orders for a single symbol. */
final class StopBook {
    private final TreeMap<Long, LinkedHashMap<Long, StopOrder>> buyStops = new TreeMap<>();
    private final TreeMap<Long, LinkedHashMap<Long, StopOrder>> sellStops = new TreeMap<>();
    private int count;

    /** Adds a pending stop order to the appropriate side index. */
    void add(StopOrder stop) {
        TreeMap<Long, LinkedHashMap<Long, StopOrder>> map = sideMap(stop.spec().side());
        map.computeIfAbsent(stop.stopPrice(), k -> new LinkedHashMap<>())
                .put(stop.spec().orderId(), stop);
        count++;
    }

    /** Removes a pending stop order if present. */
    void remove(StopOrder stop) {
        TreeMap<Long, LinkedHashMap<Long, StopOrder>> map = sideMap(stop.spec().side());
        LinkedHashMap<Long, StopOrder> bucket = map.get(stop.stopPrice());
        if (bucket != null && bucket.remove(stop.spec().orderId()) != null) {
            count--;
            if (bucket.isEmpty()) {
                map.remove(stop.stopPrice());
            }
        }
    }

    /** Polls all stops triggered by [minPx, maxPx] sorted by ascending submission prio. */
    List<StopOrder> pollTriggered(long minPx, long maxPx) {
        List<StopOrder> triggered = new ArrayList<>();
        pollBuyStops(maxPx, triggered);
        pollSellStops(minPx, triggered);
        if (triggered.size() > 1) {
            triggered.sort(Comparator.comparingLong(StopOrder::submissionPrio));
        }
        return triggered;
    }

    /** Returns the number of pending stop orders on this symbol. */
    int count() {
        return count;
    }

    /** Polls all BUY stops with stopPrice <= maxPx. */
    private void pollBuyStops(long maxPx, List<StopOrder> out) {
        while (!buyStops.isEmpty() && buyStops.firstKey() <= maxPx) {
            LinkedHashMap<Long, StopOrder> bucket = buyStops.pollFirstEntry().getValue();
            count -= bucket.size();
            out.addAll(bucket.values());
        }
    }

    /** Polls all SELL stops with stopPrice >= minPx. */
    private void pollSellStops(long minPx, List<StopOrder> out) {
        while (!sellStops.isEmpty() && sellStops.lastKey() >= minPx) {
            LinkedHashMap<Long, StopOrder> bucket = sellStops.pollLastEntry().getValue();
            count -= bucket.size();
            out.addAll(bucket.values());
        }
    }

    /** Returns the stop index map for the given side. */
    private TreeMap<Long, LinkedHashMap<Long, StopOrder>> sideMap(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }
}

/** Order book, stop book, and trade statistics for a single symbol. */
final class SymbolBook {
    private final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
    private final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    final SymbolStats stats = new SymbolStats();
    final StopBook stops = new StopBook();
    private int openCount;

    /** Returns the resting book map for the given side. */
    TreeMap<Long, PriceLevel> sideMap(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite-side resting book map for an incoming order side. */
    TreeMap<Long, PriceLevel> oppositeMap(Side incomingSide) {
        return incomingSide == Side.BUY ? asks : bids;
    }

    /** Adds a resting order to its price level and increments open order count. */
    void addResting(RestingOrder order) {
        TreeMap<Long, PriceLevel> map = sideMap(order.spec.side());
        map.computeIfAbsent(order.price, PriceLevel::new).addOrder(order);
        openCount++;
    }

    /** Removes a resting order from its price level and prunes empty levels. */
    void removeResting(RestingOrder order) {
        TreeMap<Long, PriceLevel> map = sideMap(order.spec.side());
        PriceLevel level = map.get(order.price);
        if (level == null) {
            return;
        }
        level.removeOrder(order);
        openCount--;
        if (level.isEmpty()) {
            map.remove(order.price);
        }
    }

    /** Returns the best opposite PriceLevel for an incoming order, or null if empty. */
    PriceLevel bestOppositeLevel(Side incomingSide) {
        TreeMap<Long, PriceLevel> opp = oppositeMap(incomingSide);
        return opp.isEmpty() ? null : opp.firstEntry().getValue();
    }

    /** Formats the aggregated visible L2 book up to the requested depth. */
    String formatBook(String symbol, int depth) {
        return "BOOK " + symbol
                + " BIDS " + formatLevels(bids, depth)
                + " ASKS " + formatLevels(asks, depth);
    }

    /** Formats the STATS line for this symbol. */
    String formatStats(String symbol) {
        return stats.format(symbol, openCount, stops.count());
    }

    /** Formats up to depth price levels as comma-separated price:qty pairs. */
    private static String formatLevels(TreeMap<Long, PriceLevel> levels, int depth) {
        if (depth <= 0 || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (PriceLevel level : levels.values()) {
            if (count > 0) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.visibleQty);
            count++;
            if (count == depth) {
                break;
            }
        }
        return sb.toString();
    }
}

/** Read-only Fill-or-Kill atomicity simulator. */
final class FokSimulator {
    private FokSimulator() {
    }

    /** Returns true iff an incoming FOK order can be completely filled without mutating state. */
    static boolean canFill(SymbolBook book, OrderSpec spec, long price, long qty) {
        long rem = qty;
        for (PriceLevel level : book.oppositeMap(spec.side()).values()) {
            if (!spec.side().crosses(OrderType.FOK, price, level.price)) {
                break;
            }
            long nextRem = scanLevel(level, spec, rem);
            if (nextRem <= 0L) {
                return nextRem == 0L;
            }
            rem = nextRem;
        }
        return false;
    }

    /**
     * Simulates matching at a single price level.
     * Returns 0 if filled, -1 if blocked by CANCEL_NEWEST, or remaining qty (> 0) to continue.
     */
    private static long scanLevel(PriceLevel level, OrderSpec spec, long rem) {
        long visibleBeforeSelf = 0L;
        long totalAvail = 0L;
        for (RestingOrder resting : level.orders.values()) {
            boolean sameAccount = resting.spec.account().equals(spec.account());
            if (sameAccount && spec.stp() == StpMode.CANCEL_NEWEST) {
                return -1L;
            }
            if (sameAccount && spec.stp() == StpMode.CANCEL_OLDEST) {
                continue;
            }
            visibleBeforeSelf += resting.visibleQty;
            totalAvail += resting.totalQty();
            if (visibleBeforeSelf >= rem || (spec.stp() != StpMode.CANCEL_NEWEST && totalAvail >= rem)) {
                return 0L;
            }
        }
        return totalAvail >= rem ? 0L : rem - totalAvail;
    }
}

/** Tracks trade price bounds and remaining quantity during a single matching pass. */
final class MatchPass {
    long rem;
    long minPrice = Long.MAX_VALUE;
    long maxPrice = Long.MIN_VALUE;
    boolean traded;
    boolean cancelledNewest;

    /** Creates a match pass initialized with incoming order quantity. */
    MatchPass(long initialQty) {
        this.rem = initialQty;
    }

    /** Records an executed trade price and reduces remaining quantity. */
    void recordFill(long execPrice, long fillQty) {
        rem -= fillQty;
        traded = true;
        if (execPrice < minPrice) {
            minPrice = execPrice;
        }
        if (execPrice > maxPrice) {
            maxPrice = execPrice;
        }
    }
}

/** Executes price-time matching, iceberg replenishment, remainder resting, and stop cascades. */
final class OrderMatcher {
    private final RiskLedger risk;
    private final Map<Long, RestingOrder> activeOrders;
    private final Map<Long, StopOrder> pendingStops;
    private final List<String> events;
    private long tradeSeq;
    private long prioSeq;

    /** Creates a matcher backed by shared engine state and event output buffer. */
    OrderMatcher(
            RiskLedger risk,
            Map<Long, RestingOrder> activeOrders,
            Map<Long, StopOrder> pendingStops,
            List<String> events) {
        this.risk = risk;
        this.activeOrders = activeOrders;
        this.pendingStops = pendingStops;
        this.events = events;
    }

    /** Allocates the next global monotonic priority sequence number. */
    long nextPrio() {
        return ++prioSeq;
    }

    /** Runs Step D (matching), Step E (remainder handling), and Step F (stop cascade). */
    void matchAndCascade(SymbolBook book, OrderSpec spec, long price, long qty) {
        MatchPass pass = executeMatch(book, spec, price, qty);
        if (pass.traded) {
            cascadeStops(book, pass.minPrice, pass.maxPrice);
        }
    }

    /** Runs Step D and Step E for a single incoming order and returns its match pass summary. */
    private MatchPass executeMatch(SymbolBook book, OrderSpec spec, long price, long qty) {
        long incomingPrio = nextPrio();
        MatchPass pass = new MatchPass(qty);
        while (pass.rem > 0L) {
            PriceLevel level = book.bestOppositeLevel(spec.side());
            if (level == null || !spec.side().crosses(spec.type(), price, level.price)) {
                break;
            }
            handleTopOrder(book, level, spec, pass);
            if (pass.cancelledNewest) {
                break;
            }
        }
        if (pass.rem > 0L && !pass.cancelledNewest) {
            handleRemainder(book, spec, price, pass.rem, incomingPrio);
        }
        return pass;
    }

    /** Processes the best resting order at the top price level against the incoming order. */
    private void handleTopOrder(
            SymbolBook book, PriceLevel level, OrderSpec incoming, MatchPass pass) {
        RestingOrder resting = level.firstOrder();
        if (resting.spec.account().equals(incoming.account()) && incoming.stp() != StpMode.NONE) {
            applyStp(book, incoming, resting, pass);
            return;
        }
        executeFill(book, level, incoming, resting, pass);
    }

    /** Applies self-trade prevention between incoming and resting orders. */
    private void applyStp(
            SymbolBook book, OrderSpec incoming, RestingOrder resting, MatchPass pass) {
        if (incoming.stp() == StpMode.CANCEL_NEWEST) {
            events.add("CANCELLED " + incoming.orderId() + " STP");
            pass.rem = 0L;
            pass.cancelledNewest = true;
            return;
        }
        book.removeResting(resting);
        activeOrders.remove(resting.spec.orderId());
        risk.releaseNotional(resting.spec.account(), resting.notional());
        events.add("CANCELLED " + resting.spec.orderId() + " STP");
    }

    /** Executes a single trade fill and updates or replenishes the resting order. */
    private void executeFill(
            SymbolBook book,
            PriceLevel level,
            OrderSpec incoming,
            RestingOrder resting,
            MatchPass pass) {
        long fillQty = Math.min(pass.rem, resting.visibleQty);
        long execPrice = resting.price;
        emitTrade(incoming, resting, execPrice, fillQty);
        book.stats.recordTrade(execPrice, fillQty);
        pass.recordFill(execPrice, fillQty);
        resting.visibleQty -= fillQty;
        level.adjustVisibleQty(-fillQty);
        risk.releaseNotional(resting.spec.account(), fillQty * resting.price);
        if (resting.visibleQty == 0L) {
            finishOrReplenish(book, level, resting);
        }
    }

    /** Formats and appends a TRADE event with buyer ID first and seller ID second. */
    private void emitTrade(OrderSpec incoming, RestingOrder resting, long price, long qty) {
        long buyId = incoming.side() == Side.BUY ? incoming.orderId() : resting.spec.orderId();
        long sellId = incoming.side() == Side.SELL ? incoming.orderId() : resting.spec.orderId();
        events.add("TRADE " + (++tradeSeq) + " " + incoming.symbol()
                + " " + buyId + " " + sellId + " " + price + " " + qty);
    }

    /** Replenishes a depleted resting iceberg or removes a fully filled resting order. */
    private void finishOrReplenish(SymbolBook book, PriceLevel level, RestingOrder resting) {
        if (resting.hiddenQty > 0L) {
            level.removeOrder(resting);
            resting.replenish(nextPrio());
            level.addOrder(resting);
            return;
        }
        book.removeResting(resting);
        activeOrders.remove(resting.spec.orderId());
    }

    /** Handles unfilled remainder after matching: rests LIMIT/ICEBERG or cancels IOC/MARKET. */
    private void handleRemainder(
            SymbolBook book, OrderSpec spec, long price, long rem, long prio) {
        if (spec.type() == OrderType.IOC) {
            events.add("CANCELLED " + spec.orderId() + " IOC");
            return;
        }
        if (spec.type() == OrderType.MARKET) {
            events.add("CANCELLED " + spec.orderId() + " MARKET_UNFILLED");
            return;
        }
        long vis = spec.type() == OrderType.ICEBERG ? Math.min(spec.displayQty(), rem) : rem;
        RestingOrder resting = new RestingOrder(spec, price, vis, rem - vis);
        resting.prio = prio;
        book.addResting(resting);
        activeOrders.put(spec.orderId(), resting);
        risk.addNotional(spec.account(), rem * price);
    }

    /** Runs breadth-first STOP_LIMIT trigger cascade starting from an initial trade range. */
    private void cascadeStops(SymbolBook book, long minPx, long maxPx) {
        Deque<StopOrder> queue = new ArrayDeque<>();
        enqueueTriggered(book, minPx, maxPx, queue);
        while (!queue.isEmpty()) {
            StopOrder stop = queue.pollFirst();
            events.add("TRIGGERED " + stop.spec().orderId());
            risk.releaseNotional(stop.spec().account(), stop.notional());
            MatchPass pass = executeMatch(
                    book, stop.spec().asTriggeredLimit(), stop.limitPrice(), stop.qty());
            if (pass.traded) {
                enqueueTriggered(book, pass.minPrice, pass.maxPrice, queue);
            }
        }
    }

    /** Polls triggered stops from the symbol book, unregisters them, and appends to BFS queue. */
    private void enqueueTriggered(
            SymbolBook book, long minPx, long maxPx, Deque<StopOrder> queue) {
        for (StopOrder stop : book.stops.pollTriggered(minPx, maxPx)) {
            pendingStops.remove(stop.spec().orderId());
            queue.addLast(stop);
        }
    }
}

/** Coordinates commands across symbol books, risk accounting, and order matching. */
final class OrderBookEngine {
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, RestingOrder> activeOrders = new HashMap<>();
    private final Map<Long, StopOrder> pendingStops = new HashMap<>();
    private final RiskLedger risk = new RiskLedger();
    private final List<String> events = new ArrayList<>();
    private final OrderMatcher matcher =
            new OrderMatcher(risk, activeOrders, pendingStops, events);

    /** Sets or updates the open-notional risk cap for an account. */
    void handleRisk(String account, long maxNotional) {
        risk.setLimit(account, maxNotional);
    }

    /** Processes a PLACE command through risk check, stop storage, FOK check, and matching. */
    void handlePlace(PlaceRequest req) {
        OrderSpec spec = req.spec();
        if (spec.type().requiresRiskCheck()
                && !risk.allowsDelta(spec.account(), req.qty() * req.price())) {
            events.add("REJECTED " + spec.orderId() + " RISK_LIMIT");
            return;
        }
        SymbolBook book = books.computeIfAbsent(spec.symbol(), k -> new SymbolBook());
        if (spec.type() == OrderType.STOP_LIMIT) {
            storeStopOrder(book, req);
            return;
        }
        if (spec.type() == OrderType.FOK
                && !FokSimulator.canFill(book, spec, req.price(), req.qty())) {
            events.add("REJECTED " + spec.orderId() + " FOK_UNFILLABLE");
            return;
        }
        matcher.matchAndCascade(book, spec, req.price(), req.qty());
    }

    /** Cancels an active resting order or pending stop order if present. */
    void handleCancel(long orderId) {
        RestingOrder resting = activeOrders.remove(orderId);
        if (resting != null) {
            books.get(resting.spec.symbol()).removeResting(resting);
            risk.releaseNotional(resting.spec.account(), resting.notional());
            events.add("CANCELLED " + orderId + " USER");
            return;
        }
        StopOrder stop = pendingStops.remove(orderId);
        if (stop != null) {
            books.get(stop.spec().symbol()).stops.remove(stop);
            risk.releaseNotional(stop.spec().account(), stop.notional());
            events.add("CANCELLED " + orderId + " USER");
            return;
        }
        events.add("ERR " + orderId + " NOT_FOUND");
    }

    /** Modifies price and quantity of an active resting LIMIT or ICEBERG order. */
    void handleModify(long orderId, long newPrice, long newQty) {
        RestingOrder order = activeOrders.get(orderId);
        if (order == null) {
            events.add("ERR " + orderId + " NOT_MODIFIABLE");
            return;
        }
        long oldNotional = order.notional();
        long newNotional = newQty * newPrice;
        if (!risk.allowsDelta(order.spec.account(), newNotional - oldNotional)) {
            events.add("REJECTED " + orderId + " RISK_LIMIT");
            return;
        }
        events.add("MODIFIED " + orderId);
        risk.releaseNotional(order.spec.account(), oldNotional);
        applyModify(order, newPrice, newQty, newNotional);
    }

    /** Emits aggregated visible L2 book snapshot for a symbol without mutating state. */
    void handleBook(String symbol, int depth) {
        SymbolBook book = books.get(symbol);
        if (book == null) {
            events.add("BOOK " + symbol + " BIDS NONE ASKS NONE");
            return;
        }
        events.add(book.formatBook(symbol, depth));
    }

    /** Emits trade and order count statistics for a symbol without mutating state. */
    void handleStats(String symbol) {
        SymbolBook book = books.get(symbol);
        if (book == null) {
            events.add("STATS " + symbol + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        events.add(book.formatStats(symbol));
    }

    /** Flushes all buffered output lines to the writer and clears the buffer. */
    void flushEvents(BufferedWriter writer) throws IOException {
        for (String line : events) {
            writer.write(line);
            writer.newLine();
        }
        events.clear();
    }

    /** Stores a validated STOP_LIMIT order into the symbol's pending stops. */
    private void storeStopOrder(SymbolBook book, PlaceRequest req) {
        StopOrder stop = new StopOrder(
                req.spec(), req.price(), req.qty(), req.stopPrice(), matcher.nextPrio());
        book.stops.add(stop);
        pendingStops.put(req.spec().orderId(), stop);
        risk.addNotional(req.spec().account(), stop.notional());
    }

    /** Applies either priority-preserving in-place shrink or priority-resetting re-match. */
    private void applyModify(RestingOrder order, long newPrice, long newQty, long newNotional) {
        SymbolBook book = books.get(order.spec.symbol());
        if (newPrice == order.price && newQty <= order.totalQty()) {
            shrinkInPlace(book, order, newQty);
            risk.addNotional(order.spec.account(), newNotional);
            return;
        }
        book.removeResting(order);
        activeOrders.remove(order.spec.orderId());
        matcher.matchAndCascade(book, order.spec, newPrice, newQty);
    }

    /** Shrinks an order's quantity in place while preserving time priority. */
    private void shrinkInPlace(SymbolBook book, RestingOrder order, long newQty) {
        long oldVis = order.visibleQty;
        long newVis = order.spec.type() == OrderType.ICEBERG
                ? Math.min(oldVis, newQty)
                : newQty;
        order.visibleQty = newVis;
        order.hiddenQty = newQty - newVis;
        PriceLevel level = book.sideMap(order.spec.side()).get(order.price);
        if (level != null) {
            level.adjustVisibleQty(newVis - oldVis);
        }
    }
}

/** Parses whitespace-delimited command lines and dispatches them to the engine. */
final class CommandParser {
    private CommandParser() {
    }

    /** Parses and executes a single non-empty command line; returns false on END. */
    static boolean dispatch(String line, OrderBookEngine engine) {
        String[] t = line.trim().split("\\s+");
        if (t.length == 0 || t[0].isEmpty()) {
            return true;
        }
        switch (t[0]) {
            case "END" -> {
                return false;
            }
            case "RISK" -> engine.handleRisk(t[1], Long.parseLong(t[2]));
            case "PLACE" -> engine.handlePlace(parsePlace(t));
            case "CANCEL" -> engine.handleCancel(Long.parseLong(t[1]));
            case "MODIFY" -> engine.handleModify(
                    Long.parseLong(t[1]), Long.parseLong(t[2]), Long.parseLong(t[3]));
            case "BOOK" -> engine.handleBook(t[1], Integer.parseInt(t[2]));
            case "STATS" -> engine.handleStats(t[1]);
            default -> throw new IllegalArgumentException("Unknown command: " + t[0]);
        }
        return true;
    }

    /** Parses a PLACE command token array into a PlaceRequest. */
    private static PlaceRequest parsePlace(String[] t) {
        long orderId = Long.parseLong(t[1]);
        OrderType type = OrderType.valueOf(t[5]);
        long extra = Long.parseLong(t[8]);
        long displayQty = type == OrderType.ICEBERG ? extra : 0L;
        long stopPrice = type == OrderType.STOP_LIMIT ? extra : 0L;
        OrderSpec spec = new OrderSpec(
                orderId, t[2], t[3], Side.valueOf(t[4]), type, displayQty, StpMode.valueOf(t[9]));
        return new PlaceRequest(spec, Long.parseLong(t[6]), Long.parseLong(t[7]), stopPrice);
    }
}
