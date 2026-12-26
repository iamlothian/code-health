import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

/**
 * Entry point for the Aegis Limit Order Book and Continuous Clearing Engine.
 */
public class Solution {
    /**
     * Reads commands from stdin, executes them via {@link MatchingEngine}, and prints output.
     *
     * @param args unused command-line arguments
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
            if (trimmed.equals("END")) {
                break;
            }
            engine.executeLine(trimmed);
        }
        System.out.print(engine.getOutput());
    }
}

/** Order side (buy or sell). */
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

/** Immutable metadata for a submitted order. */
record OrderSpec(
    long orderId,
    String account,
    String symbol,
    Side side,
    OrderType type,
    long displayQty,
    long stopPrice,
    StpMode stp
) {}

/** Parsed PLACE command payload. */
record PlaceCommand(OrderSpec spec, long price, long qty) {}

/** Price range of trades executed during a single matching pass. */
record TradeRange(boolean traded, long minPx, long maxPx) {
    /** Empty range representing zero trades. */
    static final TradeRange NONE = new TradeRange(false, Long.MAX_VALUE, Long.MIN_VALUE);

    /** Returns an updated range incorporating the given execution price. */
    TradeRange include(long price) {
        return new TradeRange(true, Math.min(minPx, price), Math.max(maxPx, price));
    }
}

/** Mutable slice state used during side-effect-free FOK simulation. */
final class SimSlice {
    final String account;
    final long displayQty;
    long visible;
    long hidden;

    /** Creates a simulation slice copied from an active resting order. */
    SimSlice(Order order) {
        this.account = order.spec.account();
        this.displayQty = order.spec.displayQty();
        this.visible = order.visibleQty;
        this.hidden = order.hiddenQty;
    }

    /** Replenishes visible quantity from hidden reserve when depleted. */
    void replenish() {
        long moved = Math.min(displayQty, hidden);
        visible = moved;
        hidden -= moved;
    }
}

/** Mutable runtime state for a single resting or pending order. */
final class Order {
    final OrderSpec spec;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean active;
    boolean resting;

    /** Creates a new order with the given immutable spec and initial quantities. */
    Order(OrderSpec spec, long price, long visibleQty, long hiddenQty, long prio) {
        this.spec = spec;
        this.price = price;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
        this.prio = prio;
        this.active = true;
    }

    /** Returns the total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }

    /** Returns the total open notional for this order. */
    long notional() {
        return totalQty() * price;
    }
}

/** Tracks per-account open-notional limits and current exposure. */
final class RiskLedger {
    private final Map<String, Long> limits = new HashMap<>();
    private final Map<String, Long> open = new HashMap<>();

    /** Sets or updates the open-notional cap for an account. */
    void setLimit(String account, long maxNotional) {
        limits.put(account, maxNotional);
    }

    /** Checks whether adding delta notional stays within the account cap. */
    boolean hasCapacity(String account, long delta) {
        Long cap = limits.get(account);
        if (cap == null) {
            return true;
        }
        return open.getOrDefault(account, 0L) + delta <= cap;
    }

    /** Adds notional exposure to an account. */
    void add(String account, long notional) {
        if (notional > 0) {
            open.put(account, open.getOrDefault(account, 0L) + notional);
        }
    }

    /** Releases notional exposure from an account. */
    void release(String account, long notional) {
        if (notional <= 0) {
            return;
        }
        long updated = open.getOrDefault(account, 0L) - notional;
        if (updated == 0) {
            open.remove(account);
        } else {
            open.put(account, updated);
        }
    }
}

/** FIFO queue of orders sharing a single price level. */
final class PriceLevel {
    final Deque<Order> queue = new ArrayDeque<>();
    long visibleTotal;

    /** Appends an order to the back of the FIFO queue. */
    void add(Order order) {
        queue.addLast(order);
        visibleTotal += order.visibleQty;
    }

    /** Discards inactive orders from the front and returns the best active order. */
    Order peekActive() {
        while (!queue.isEmpty() && !queue.peekFirst().active) {
            queue.removeFirst();
        }
        return queue.peekFirst();
    }

    /** Removes the front active order from the queue. */
    void pollFront() {
        Order front = queue.removeFirst();
        visibleTotal -= front.visibleQty;
    }

    /** Moves an active replenished iceberg order to the back of the queue. */
    void rotateReplenished(Order order, long newPrio) {
        queue.removeFirst();
        long moved = Math.min(order.spec.displayQty(), order.hiddenQty);
        order.visibleQty = moved;
        order.hiddenQty -= moved;
        order.prio = newPrio;
        visibleTotal += moved;
        queue.addLast(order);
    }

    /** Returns true when no visible volume remains on this level. */
    boolean isEmpty() {
        return visibleTotal <= 0 || peekActive() == null;
    }
}

/** Price-ordered side of a symbol's limit order book. */
final class BookSide {
    private final TreeMap<Long, PriceLevel> levels;
    private final boolean isBuy;

    /** Creates a buy (descending) or sell (ascending) book side. */
    BookSide(boolean isBuy) {
        this.isBuy = isBuy;
        this.levels = isBuy ? new TreeMap<>(Comparator.reverseOrder()) : new TreeMap<>();
    }

    /** Inserts a resting order at its limit price level. */
    void add(Order order) {
        PriceLevel level = levels.computeIfAbsent(order.price, k -> new PriceLevel());
        level.add(order);
    }

    /** Marks a resting order inactive and deducts its visible volume from its level. */
    void remove(Order order) {
        order.active = false;
        PriceLevel level = levels.get(order.price);
        if (level != null) {
            level.visibleTotal -= order.visibleQty;
            pruneIfEmpty(order.price, level);
        }
    }

    /** Returns the best active order on this side, or null if empty. */
    Order peekBest() {
        while (!levels.isEmpty()) {
            Map.Entry<Long, PriceLevel> entry = levels.firstEntry();
            Order best = entry.getValue().peekActive();
            if (best != null && entry.getValue().visibleTotal > 0) {
                return best;
            }
            levels.remove(entry.getKey());
        }
        return null;
    }

    /** Returns the price level object for the given price, if present. */
    PriceLevel levelAt(long price) {
        return levels.get(price);
    }

    /** Removes the price level if it has no remaining active orders. */
    void pruneLevel(long price) {
        PriceLevel level = levels.get(price);
        if (level != null) {
            pruneIfEmpty(price, level);
        }
    }

    private void pruneIfEmpty(long price, PriceLevel level) {
        if (level.isEmpty()) {
            levels.remove(price);
        }
    }

    /** Checks whether an incoming price crosses a resting price on this side. */
    boolean crosses(OrderType type, long incomingPrice, long restingPrice) {
        if (type == OrderType.MARKET) {
            return true;
        }
        return isBuy ? restingPrice >= incomingPrice : restingPrice <= incomingPrice;
    }

    /** Exposes ordered levels for read-only simulation and L2 snapshots. */
    Iterable<Map.Entry<Long, PriceLevel>> entries() {
        return levels.entrySet();
    }

    /** Formats up to depth visible price levels for the BOOK command. */
    String formatDepth(int depth) {
        if (depth <= 0) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<Long, PriceLevel> entry : levels.entrySet()) {
            long vol = entry.getValue().visibleTotal;
            if (vol <= 0) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(entry.getKey()).append(':').append(vol);
            count++;
            if (count >= depth) {
                break;
            }
        }
        return count == 0 ? "NONE" : sb.toString();
    }
}

/** Per-symbol trade execution statistics. */
final class SymbolStats {
    long trades;
    long totalVol;
    long totalNotional;
    long lastPrice;
    boolean hasTrade;

    /** Records an executed trade. */
    void record(long price, long qty) {
        trades++;
        totalVol += qty;
        totalNotional += qty * price;
        lastPrice = price;
        hasTrade = true;
    }

    /** Formats the STATS output line for a symbol. */
    String format(String symbol, int openCount, int stopCount) {
        String lastStr = hasTrade ? Long.toString(lastPrice) : "NONE";
        return "STATS " + symbol
            + " TRADES " + trades
            + " VOL " + totalVol
            + " NOTIONAL " + totalNotional
            + " LAST " + lastStr
            + " OPEN " + openCount
            + " STOPS " + stopCount;
    }
}

/** Holds both book sides, pending stop orders, and stats for a single symbol. */
final class SymbolBook {
    final String symbol;
    final BookSide bids = new BookSide(true);
    final BookSide asks = new BookSide(false);
    final List<Order> pendingStops = new ArrayList<>();
    final SymbolStats stats = new SymbolStats();
    int openCount;

    /** Creates an empty order book for the given symbol. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the resting side matching the given order side. */
    BookSide sideFor(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite resting side for matching. */
    BookSide oppositeOf(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Adds a resting order to this symbol's book. */
    void addResting(Order order) {
        order.resting = true;
        order.active = true;
        sideFor(order.spec.side()).add(order);
        openCount++;
    }

    /** Removes a resting order from this symbol's book. */
    void removeResting(Order order) {
        order.resting = false;
        sideFor(order.spec.side()).remove(order);
        openCount--;
    }

    /** Extracts and sorts pending stops triggered by the given trade range. */
    List<Order> popTriggeredStops(TradeRange range) {
        List<Order> triggered = new ArrayList<>();
        if (!range.traded() || pendingStops.isEmpty()) {
            return triggered;
        }
        List<Order> remaining = new ArrayList<>();
        for (Order stop : pendingStops) {
            if (isStopTriggered(stop, range)) {
                triggered.add(stop);
            } else {
                remaining.add(stop);
            }
        }
        pendingStops.clear();
        pendingStops.addAll(remaining);
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        return triggered;
    }

    private boolean isStopTriggered(Order stop, TradeRange range) {
        long trigger = stop.spec.stopPrice();
        return stop.spec.side() == Side.BUY
            ? trigger <= range.maxPx()
            : trigger >= range.minPx();
    }
}

/** Formats and buffers all engine output events. */
final class OutputLog {
    private final StringBuilder out = new StringBuilder();
    private long tradeSeq;

    /** Emits a TRADE event line. */
    void trade(String symbol, long buyId, long sellId, long price, long qty) {
        tradeSeq++;
        out.append("TRADE ").append(tradeSeq).append(' ')
            .append(symbol).append(' ')
            .append(buyId).append(' ')
            .append(sellId).append(' ')
            .append(price).append(' ')
            .append(qty).append('\n');
    }

    /** Emits a single-argument event line such as TRIGGERED or MODIFIED. */
    void event(String kind, long orderId) {
        out.append(kind).append(' ').append(orderId).append('\n');
    }

    /** Emits an event line with an order id and reason code. */
    void status(String kind, long orderId, String reason) {
        out.append(kind).append(' ').append(orderId).append(' ').append(reason).append('\n');
    }

    /** Emits a BOOK snapshot line. */
    void book(String symbol, String bids, String asks) {
        out.append("BOOK ").append(symbol)
            .append(" BIDS ").append(bids)
            .append(" ASKS ").append(asks).append('\n');
    }

    /** Emits a pre-formatted line. */
    void raw(String line) {
        out.append(line).append('\n');
    }

    /** Returns the accumulated output text. */
    String content() {
        return out.toString();
    }
}

/** Performs side-effect-free fill-or-kill liquidity simulation. */
final class FokSimulator {
    private FokSimulator() {}

    /** Returns true if the opposite side can completely fill the incoming FOK command. */
    static boolean canFill(SymbolBook book, PlaceCommand cmd) {
        BookSide opp = book.oppositeOf(cmd.spec().side());
        long rem = cmd.qty();
        for (Map.Entry<Long, PriceLevel> entry : opp.entries()) {
            if (!opp.crosses(OrderType.FOK, cmd.price(), entry.getKey())) {
                break;
            }
            long result = simulateLevel(entry.getValue(), cmd.spec(), rem);
            if (result < 0) {
                return false;
            }
            rem = result;
            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    private static long simulateLevel(PriceLevel level, OrderSpec spec, long rem) {
        Deque<SimSlice> simQueue = new ArrayDeque<>();
        for (Order order : level.queue) {
            if (order.active) {
                simQueue.addLast(new SimSlice(order));
            }
        }
        while (rem > 0 && !simQueue.isEmpty()) {
            SimSlice slice = simQueue.removeFirst();
            if (slice.account.equals(spec.account()) && spec.stp() != StpMode.NONE) {
                if (spec.stp() == StpMode.CANCEL_NEWEST) {
                    return -1;
                }
                continue;
            }
            long fill = Math.min(rem, slice.visible);
            rem -= fill;
            slice.visible -= fill;
            if (slice.visible == 0 && slice.hidden > 0) {
                slice.replenish();
                simQueue.addLast(slice);
            }
        }
        return rem;
    }
}

/** Executes price-time matching, fills, remainder resting, and stop cascades. */
final class OrderMatcher {
    private final Map<Long, Order> ordersById;
    private final RiskLedger risk;
    private final OutputLog out;
    private long prioSeq;

    /** Creates a matcher sharing the engine's order index, risk ledger, and output log. */
    OrderMatcher(Map<Long, Order> ordersById, RiskLedger risk, OutputLog out) {
        this.ordersById = ordersById;
        this.risk = risk;
        this.out = out;
    }

    /** Allocates the next monotonic time-priority sequence value. */
    long nextPrio() {
        return ++prioSeq;
    }

    /** Matches an incoming order and runs any triggered stop-limit cascade. */
    void matchAndCascade(SymbolBook book, Order incoming) {
        TradeRange range = executeMatch(book, incoming);
        if (range.traded()) {
            runStopCascade(book, range);
        }
    }

    /** Removes a resting order, releases its risk exposure, and emits CANCELLED. */
    void cancelResting(SymbolBook book, Order order, String reason) {
        book.removeResting(order);
        ordersById.remove(order.spec.orderId());
        risk.release(order.spec.account(), order.notional());
        out.status("CANCELLED", order.spec.orderId(), reason);
    }

    private TradeRange executeMatch(SymbolBook book, Order incoming) {
        BookSide opp = book.oppositeOf(incoming.spec.side());
        TradeRange range = TradeRange.NONE;
        boolean cancelledNewest = false;
        while (incoming.visibleQty > 0) {
            Order best = opp.peekBest();
            if (best == null || !opp.crosses(incoming.spec.type(), incoming.price, best.price)) {
                break;
            }
            if (isSelfTrade(incoming, best)) {
                if (incoming.spec.stp() == StpMode.CANCEL_NEWEST) {
                    out.status("CANCELLED", incoming.spec.orderId(), "STP");
                    cancelledNewest = true;
                    break;
                }
                cancelResting(book, best, "STP");
                continue;
            }
            range = range.include(executeFill(book, incoming, best));
        }
        if (!cancelledNewest && incoming.visibleQty > 0) {
            handleRemainder(book, incoming);
        }
        return range;
    }

    private boolean isSelfTrade(Order incoming, Order resting) {
        return incoming.spec.stp() != StpMode.NONE
            && incoming.spec.account().equals(resting.spec.account());
    }

    private long executeFill(SymbolBook book, Order incoming, Order resting) {
        long fillQty = Math.min(incoming.visibleQty, resting.visibleQty);
        long execPrice = resting.price;
        emitTradeForFill(book.symbol, incoming, resting, execPrice, fillQty);
        book.stats.record(execPrice, fillQty);
        incoming.visibleQty -= fillQty;
        resting.visibleQty -= fillQty;
        risk.release(resting.spec.account(), fillQty * resting.price);
        BookSide opp = book.oppositeOf(incoming.spec.side());
        PriceLevel level = opp.levelAt(execPrice);
        level.visibleTotal -= fillQty;
        if (resting.visibleQty == 0) {
            settleDepleted(book, opp, level, resting);
        }
        return execPrice;
    }

    private void emitTradeForFill(String symbol, Order incoming, Order resting, long price, long qty) {
        boolean incomingBuys = incoming.spec.side() == Side.BUY;
        long buyId = incomingBuys ? incoming.spec.orderId() : resting.spec.orderId();
        long sellId = incomingBuys ? resting.spec.orderId() : incoming.spec.orderId();
        out.trade(symbol, buyId, sellId, price, qty);
    }

    private void settleDepleted(SymbolBook book, BookSide opp, PriceLevel level, Order resting) {
        if (resting.hiddenQty > 0) {
            level.rotateReplenished(resting, nextPrio());
            return;
        }
        level.pollFront();
        opp.pruneLevel(resting.price);
        resting.active = false;
        resting.resting = false;
        book.openCount--;
        ordersById.remove(resting.spec.orderId());
    }

    private void handleRemainder(SymbolBook book, Order incoming) {
        OrderType type = incoming.spec.type();
        if (type == OrderType.LIMIT || type == OrderType.STOP_LIMIT) {
            restOrder(book, incoming, incoming.visibleQty, 0L);
        } else if (type == OrderType.ICEBERG) {
            long vis = Math.min(incoming.spec.displayQty(), incoming.visibleQty);
            restOrder(book, incoming, vis, incoming.visibleQty - vis);
        } else if (type == OrderType.IOC) {
            out.status("CANCELLED", incoming.spec.orderId(), "IOC");
        } else if (type == OrderType.MARKET) {
            out.status("CANCELLED", incoming.spec.orderId(), "MARKET_UNFILLED");
        }
    }

    private void restOrder(SymbolBook book, Order order, long visible, long hidden) {
        order.visibleQty = visible;
        order.hiddenQty = hidden;
        book.addResting(order);
        ordersById.put(order.spec.orderId(), order);
        risk.add(order.spec.account(), order.notional());
    }

    private void runStopCascade(SymbolBook book, TradeRange initialRange) {
        Deque<Order> queue = new ArrayDeque<>(book.popTriggeredStops(initialRange));
        while (!queue.isEmpty()) {
            Order stop = queue.removeFirst();
            if (!stop.active) {
                continue;
            }
            out.event("TRIGGERED", stop.spec.orderId());
            risk.release(stop.spec.account(), stop.notional());
            ordersById.remove(stop.spec.orderId());
            stop.prio = nextPrio();
            TradeRange nextRange = executeMatch(book, stop);
            if (nextRange.traded()) {
                queue.addAll(book.popTriggeredStops(nextRange));
            }
        }
    }
}

/** Coordinates command parsing, validation, lifecycle operations, and queries. */
final class MatchingEngine {
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private final RiskLedger risk = new RiskLedger();
    private final OutputLog out = new OutputLog();
    private final OrderMatcher matcher = new OrderMatcher(ordersById, risk, out);

    /** Parses and executes a single command line. */
    void executeLine(String line) {
        StringTokenizer tok = new StringTokenizer(line);
        String cmd = tok.nextToken();
        switch (cmd) {
            case "RISK" -> risk.setLimit(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "PLACE" -> handlePlace(parsePlace(tok));
            case "CANCEL" -> handleCancel(Long.parseLong(tok.nextToken()));
            case "MODIFY" -> handleModify(
                Long.parseLong(tok.nextToken()),
                Long.parseLong(tok.nextToken()),
                Long.parseLong(tok.nextToken())
            );
            case "BOOK" -> handleBook(tok.nextToken(), Integer.parseInt(tok.nextToken()));
            case "STATS" -> handleStats(tok.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }

    /** Returns the accumulated output text. */
    String getOutput() {
        return out.content();
    }

    private PlaceCommand parsePlace(StringTokenizer tok) {
        long orderId = Long.parseLong(tok.nextToken());
        String account = tok.nextToken();
        String symbol = tok.nextToken();
        Side side = Side.valueOf(tok.nextToken());
        OrderType type = OrderType.valueOf(tok.nextToken());
        long price = Long.parseLong(tok.nextToken());
        long qty = Long.parseLong(tok.nextToken());
        long extra = Long.parseLong(tok.nextToken());
        StpMode stp = StpMode.valueOf(tok.nextToken());
        long display = type == OrderType.ICEBERG ? extra : qty;
        long stopPx = type == OrderType.STOP_LIMIT ? extra : 0L;
        OrderSpec spec = new OrderSpec(orderId, account, symbol, side, type, display, stopPx, stp);
        return new PlaceCommand(spec, price, qty);
    }

    private void handlePlace(PlaceCommand cmd) {
        OrderSpec spec = cmd.spec();
        if (needsRiskCheck(spec.type()) && !risk.hasCapacity(spec.account(), cmd.qty() * cmd.price())) {
            out.status("REJECTED", spec.orderId(), "RISK_LIMIT");
            return;
        }
        SymbolBook book = books.computeIfAbsent(spec.symbol(), SymbolBook::new);
        if (spec.type() == OrderType.STOP_LIMIT) {
            Order stop = new Order(spec, cmd.price(), cmd.qty(), 0L, matcher.nextPrio());
            book.pendingStops.add(stop);
            ordersById.put(spec.orderId(), stop);
            risk.add(spec.account(), cmd.qty() * cmd.price());
            return;
        }
        if (spec.type() == OrderType.FOK && !FokSimulator.canFill(book, cmd)) {
            out.status("REJECTED", spec.orderId(), "FOK_UNFILLABLE");
            return;
        }
        Order incoming = new Order(spec, cmd.price(), cmd.qty(), 0L, matcher.nextPrio());
        matcher.matchAndCascade(book, incoming);
    }

    private boolean needsRiskCheck(OrderType type) {
        return type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT;
    }

    private void handleCancel(long orderId) {
        Order order = ordersById.get(orderId);
        if (order == null || !order.active) {
            out.status("ERR", orderId, "NOT_FOUND");
            return;
        }
        SymbolBook book = books.get(order.spec.symbol());
        if (order.resting) {
            matcher.cancelResting(book, order, "USER");
            return;
        }
        order.active = false;
        book.pendingStops.remove(order);
        ordersById.remove(orderId);
        risk.release(order.spec.account(), order.notional());
        out.status("CANCELLED", orderId, "USER");
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        Order order = ordersById.get(orderId);
        if (order == null || !order.active || !order.resting) {
            out.status("ERR", orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldNotional = order.notional();
        long newNotional = newQty * newPrice;
        if (!risk.hasCapacity(order.spec.account(), newNotional - oldNotional)) {
            out.status("REJECTED", orderId, "RISK_LIMIT");
            return;
        }
        out.event("MODIFIED", orderId);
        risk.release(order.spec.account(), oldNotional);
        SymbolBook book = books.get(order.spec.symbol());
        if (newPrice == order.price && newQty <= order.totalQty()) {
            modifyInPlace(book, order, newQty);
            risk.add(order.spec.account(), newNotional);
            return;
        }
        book.removeResting(order);
        ordersById.remove(orderId);
        Order replacement = new Order(order.spec, newPrice, newQty, 0L, matcher.nextPrio());
        matcher.matchAndCascade(book, replacement);
    }

    private void modifyInPlace(SymbolBook book, Order order, long newQty) {
        long oldVis = order.visibleQty;
        long newVis = order.spec.type() == OrderType.ICEBERG ? Math.min(oldVis, newQty) : newQty;
        order.visibleQty = newVis;
        order.hiddenQty = newQty - newVis;
        PriceLevel level = book.sideFor(order.spec.side()).levelAt(order.price);
        level.visibleTotal -= (oldVis - newVis);
    }

    private void handleBook(String symbol, int depth) {
        SymbolBook book = books.get(symbol);
        String bids = book == null ? "NONE" : book.bids.formatDepth(depth);
        String asks = book == null ? "NONE" : book.asks.formatDepth(depth);
        out.book(symbol, bids, asks);
    }

    private void handleStats(String symbol) {
        SymbolBook book = books.get(symbol);
        if (book == null) {
            out.raw("STATS " + symbol + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        out.raw(book.stats.format(symbol, book.openCount, book.pendingStops.size()));
    }
}
