import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.StringTokenizer;
import java.util.TreeMap;

/** Entrypoint for the Aegis Limit Order Book and Continuous Clearing Engine. */
public class Solution {
    private Solution() {
    }

    /** Reads protocol commands from stdin and writes execution events to stdout. */
    public static void main(String[] args) {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        PrintWriter writer = new PrintWriter(System.out, false);
        MatchingEngine engine = new MatchingEngine(new EventSink(writer));
        CommandDispatcher dispatcher = new CommandDispatcher(engine);
        try {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!dispatcher.dispatchLine(line)) {
                    break;
                }
            }
            writer.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading stdin", e);
        }
    }
}

/** Order direction on a book side. */
enum Side {
    BUY,
    SELL;

    Side opposite() {
        return this == BUY ? SELL : BUY;
    }

    boolean crosses(OrderType incomingType, long incomingPrice, long restingPrice) {
        if (incomingType == OrderType.MARKET) {
            return true;
        }
        return this == BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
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

    boolean requiresRiskCheck() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }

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

/** Lifecycle state of an order in the engine. */
enum OrderState {
    PENDING_STOP,
    RESTING,
    DONE
}

/** Parsed PLACE command arguments. */
record PlaceSpec(
        long orderId,
        String account,
        String symbol,
        Side side,
        OrderType type,
        long price,
        long qty,
        long extra,
        StpMode stp) {

    static PlaceSpec parse(StringTokenizer tok) {
        long orderId = Long.parseLong(tok.nextToken());
        String account = tok.nextToken();
        String symbol = tok.nextToken();
        Side side = Side.valueOf(tok.nextToken());
        OrderType type = OrderType.valueOf(tok.nextToken());
        long price = Long.parseLong(tok.nextToken());
        long qty = Long.parseLong(tok.nextToken());
        long extra = Long.parseLong(tok.nextToken());
        StpMode stp = StpMode.valueOf(tok.nextToken());
        return new PlaceSpec(orderId, account, symbol, side, type, price, qty, extra, stp);
    }

    long notional() {
        return qty * price;
    }

    boolean violatesRisk(RiskLedger risk) {
        return type.requiresRiskCheck() && !risk.allowsDelta(account, 0L, notional());
    }
}

/** Immutable metadata of an order fixed at submission time. */
record OrderMeta(
        long id,
        String account,
        String symbol,
        Side side,
        long extra,
        StpMode stp) {
}

/** Executed trade details formatted for output emission. */
record TradeEvent(long seq, String symbol, long buyId, long sellId, long price, long qty) {
    static TradeEvent of(long seq, String symbol, Order aggressor, Order resting, long fillQty) {
        boolean aggressorBuys = aggressor.meta.side() == Side.BUY;
        long buyId = aggressorBuys ? aggressor.meta.id() : resting.meta.id();
        long sellId = aggressorBuys ? resting.meta.id() : aggressor.meta.id();
        return new TradeEvent(seq, symbol, buyId, sellId, resting.price, fillQty);
    }
}

/** Price range summary produced by one aggressive matching pass. */
record StepOutcome(boolean traded, long minPx, long maxPx) {
}

/** Monotonic global sequence generator for trade numbers and priority timestamps. */
final class SequenceClock {
    private long nextTradeSeq = 0;
    private long nextPrio = 0;

    long nextTrade() {
        return ++nextTradeSeq;
    }

    long nextPriority() {
        return ++nextPrio;
    }
}

/** Tracks open notional exposure and risk caps per account. */
final class RiskLedger {
    private final Map<String, Long> limits = new HashMap<>();
    private final Map<String, Long> openNotionals = new HashMap<>();

    void setLimit(String account, long maxNotional) {
        limits.put(account, maxNotional);
    }

    boolean allowsDelta(String account, long removedNotional, long addedNotional) {
        Long cap = limits.get(account);
        if (cap == null) {
            return true;
        }
        long current = openNotionals.getOrDefault(account, 0L);
        return current - removedNotional + addedNotional <= cap;
    }

    void reserve(String account, long notional) {
        adjust(account, notional);
    }

    void release(String account, long notional) {
        adjust(account, -notional);
    }

    private void adjust(String account, long delta) {
        if (delta != 0L) {
            openNotionals.merge(account, delta, Long::sum);
        }
    }
}

/** Formats protocol event lines to an output writer. */
final class EventSink {
    private final PrintWriter out;

    EventSink(PrintWriter out) {
        this.out = out;
    }

    void rejected(long orderId, String reason) {
        out.println("REJECTED " + orderId + " " + reason);
    }

    void cancelled(long orderId, String reason) {
        out.println("CANCELLED " + orderId + " " + reason);
    }

    void error(long orderId, String reason) {
        out.println("ERR " + orderId + " " + reason);
    }

    void triggered(long orderId) {
        out.println("TRIGGERED " + orderId);
    }

    void modified(long orderId) {
        out.println("MODIFIED " + orderId);
    }

    void trade(TradeEvent ev) {
        out.println("TRADE " + ev.seq() + " " + ev.symbol() + " " + ev.buyId() + " " + ev.sellId()
                + " " + ev.price() + " " + ev.qty());
    }

    void book(String symbol, String bids, String asks) {
        out.println("BOOK " + symbol + " BIDS " + bids + " ASKS " + asks);
    }

    void stats(String symbol, SymbolStats stats, int openCount, int stopCount) {
        String lastStr = stats.hasTrades() ? Long.toString(stats.lastPrice()) : "NONE";
        out.println("STATS " + symbol
                + " TRADES " + stats.tradeCount()
                + " VOL " + stats.totalVolume()
                + " NOTIONAL " + stats.totalNotional()
                + " LAST " + lastStr
                + " OPEN " + openCount
                + " STOPS " + stopCount);
    }
}

/** Manages visible and hidden iceberg reserve quantities for an order. */
final class OrderSlice {
    private final long displayCap;
    private long visible;
    private long hidden;

    OrderSlice(long initialQty, long displayCap) {
        this.displayCap = displayCap;
        this.visible = initialQty;
        this.hidden = 0L;
    }

    long visible() {
        return visible;
    }

    long hidden() {
        return hidden;
    }

    long total() {
        return visible + hidden;
    }

    void resetRaw(long qty) {
        this.visible = qty;
        this.hidden = 0L;
    }

    void configureForRest(OrderType type, long remainingQty) {
        assignSlices(type, displayCap, remainingQty);
    }

    long shrinkInPlace(OrderType type, long newQty) {
        long prevVisible = this.visible;
        assignSlices(type, prevVisible, newQty);
        return prevVisible - this.visible;
    }

    private void assignSlices(OrderType type, long visibleCap, long totalQty) {
        this.visible = type == OrderType.ICEBERG ? Math.min(visibleCap, totalQty) : totalQty;
        this.hidden = totalQty - this.visible;
    }

    void consumeVisible(long fillQty) {
        this.visible -= fillQty;
    }

    void replenishFromHidden() {
        long nextSlice = Math.min(displayCap, this.hidden);
        this.visible = nextSlice;
        this.hidden -= nextSlice;
    }
}

/** Intrusive doubly-linked queue cursor connecting an order to its price level. */
final class LevelLink {
    final Order order;
    PriceLevel level;
    LevelLink prev;
    LevelLink next;

    LevelLink(Order order) {
        this.order = order;
    }
}

/** Mutable resting or pending order entity. */
final class Order {
    final OrderMeta meta;
    final OrderSlice slice;
    final LevelLink link;
    OrderType activeType;
    OrderState state;
    long price;
    long prio;

    Order(PlaceSpec spec, long prio, OrderState initialState) {
        this.meta = new OrderMeta(
                spec.orderId(), spec.account(), spec.symbol(),
                spec.side(), spec.extra(), spec.stp());
        this.slice = new OrderSlice(spec.qty(), spec.extra());
        this.link = new LevelLink(this);
        this.activeType = spec.type();
        this.state = initialState;
        this.price = spec.price();
        this.prio = prio;
    }

    long totalQty() {
        return slice.total();
    }

    long openNotional() {
        return slice.total() * price;
    }

    void prepareReentry(OrderType nextType, long nextPrice, long nextQty, long nextPrio) {
        this.activeType = nextType;
        this.state = OrderState.DONE;
        this.price = nextPrice;
        this.prio = nextPrio;
        this.slice.resetRaw(nextQty);
    }
}

/** Intrusive doubly-linked FIFO queue of resting orders at a single price. */
final class PriceLevel {
    final long price;
    private LevelLink head;
    private LevelLink tail;
    private long totalVisibleQty;

    PriceLevel(long price) {
        this.price = price;
    }

    LevelLink headLink() {
        return head;
    }

    Order headOrder() {
        return head == null ? null : head.order;
    }

    boolean isEmpty() {
        return head == null;
    }

    long totalVisibleQty() {
        return totalVisibleQty;
    }

    void adjustVisible(long delta) {
        totalVisibleQty += delta;
    }

    void append(Order order) {
        LevelLink node = order.link;
        node.level = this;
        node.prev = tail;
        node.next = null;
        if (tail == null) {
            head = node;
        } else {
            tail.next = node;
        }
        tail = node;
        totalVisibleQty += order.slice.visible();
    }

    void unlink(Order order) {
        LevelLink node = order.link;
        totalVisibleQty -= order.slice.visible();
        if (node.prev == null) {
            head = node.next;
        } else {
            node.prev.next = node.next;
        }
        if (node.next == null) {
            tail = node.prev;
        } else {
            node.next.prev = node.prev;
        }
        node.prev = null;
        node.next = null;
        node.level = null;
    }
}

/** Ordered half-book (either BIDS descending or ASKS ascending). */
final class BookSide {
    private final NavigableMap<Long, PriceLevel> levels;
    private int orderCount = 0;

    BookSide(Side side) {
        Comparator<Long> cmp = side == Side.BUY ? Comparator.reverseOrder() : Comparator.naturalOrder();
        this.levels = new TreeMap<>(cmp);
    }

    int orderCount() {
        return orderCount;
    }

    PriceLevel bestLevel() {
        Map.Entry<Long, PriceLevel> first = levels.firstEntry();
        return first == null ? null : first.getValue();
    }

    void addOrder(Order order) {
        PriceLevel level = levels.computeIfAbsent(order.price, PriceLevel::new);
        level.append(order);
        orderCount++;
    }

    void removeOrder(Order order) {
        PriceLevel level = order.link.level;
        if (level == null) {
            return;
        }
        level.unlink(order);
        orderCount--;
        if (level.isEmpty()) {
            levels.remove(level.price);
        }
    }

    void replenishIceberg(Order order, long nextPrio) {
        PriceLevel level = order.link.level;
        level.unlink(order);
        order.slice.replenishFromHidden();
        order.prio = nextPrio;
        level.append(order);
    }

    String formatDepth(long depth) {
        if (depth <= 0L || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        long count = 0L;
        for (PriceLevel level : levels.values()) {
            if (count >= depth) {
                break;
            }
            if (count > 0L) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.totalVisibleQty());
            count++;
        }
        return count == 0L ? "NONE" : sb.toString();
    }

    Iterable<PriceLevel> orderedLevels() {
        return levels.values();
    }
}

/** Pending untriggered STOP_LIMIT orders indexed by trigger price per side. */
final class StopBook {
    private final NavigableMap<Long, List<Order>> buyStops = new TreeMap<>();
    private final NavigableMap<Long, List<Order>> sellStops = new TreeMap<>();
    private int count = 0;

    int count() {
        return count;
    }

    void add(Order stop) {
        NavigableMap<Long, List<Order>> tree = mapFor(stop.meta.side());
        tree.computeIfAbsent(stop.meta.extra(), k -> new ArrayList<>()).add(stop);
        count++;
    }

    void remove(Order stop) {
        NavigableMap<Long, List<Order>> tree = mapFor(stop.meta.side());
        long stopPx = stop.meta.extra();
        List<Order> bucket = tree.get(stopPx);
        if (bucket != null && bucket.remove(stop)) {
            count--;
            if (bucket.isEmpty()) {
                tree.remove(stopPx);
            }
        }
    }

    List<Order> harvestTriggered(long minPx, long maxPx) {
        List<Order> triggered = new ArrayList<>();
        collectRange(buyStops.headMap(maxPx, true), triggered);
        collectRange(sellStops.tailMap(minPx, true), triggered);
        if (triggered.size() > 1) {
            triggered.sort(Comparator.comparingLong(n -> n.prio));
        }
        return triggered;
    }

    private NavigableMap<Long, List<Order>> mapFor(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }

    private void collectRange(NavigableMap<Long, List<Order>> view, List<Order> out) {
        if (view.isEmpty()) {
            return;
        }
        for (List<Order> bucket : view.values()) {
            count -= bucket.size();
            out.addAll(bucket);
        }
        view.clear();
    }
}

/** Accumulated trade execution statistics for a single symbol. */
final class SymbolStats {
    private long tradeCount = 0;
    private long totalVolume = 0;
    private long totalNotional = 0;
    private long lastPrice = 0;
    private boolean traded = false;

    void recordTrade(long price, long qty) {
        tradeCount++;
        totalVolume += qty;
        totalNotional += price * qty;
        lastPrice = price;
        traded = true;
    }

    long tradeCount() {
        return tradeCount;
    }

    long totalVolume() {
        return totalVolume;
    }

    long totalNotional() {
        return totalNotional;
    }

    long lastPrice() {
        return lastPrice;
    }

    boolean hasTrades() {
        return traded;
    }
}

/** Per-symbol limit order book, stop book, and statistics container. */
final class SymbolMarket {
    final String symbol;
    final BookSide bids = new BookSide(Side.BUY);
    final BookSide asks = new BookSide(Side.SELL);
    final StopBook stops = new StopBook();
    final SymbolStats stats = new SymbolStats();

    SymbolMarket(String symbol) {
        this.symbol = symbol;
    }

    BookSide side(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    int openOrderCount() {
        return bids.orderCount() + asks.orderCount();
    }
}

/** Non-mutating simulator verifying whether an incoming FOK order can fill completely. */
final class FokSimulator {
    private FokSimulator() {
    }

    static boolean canFill(PlaceSpec spec, BookSide oppositeSide) {
        long needed = spec.qty();
        for (PriceLevel level : oppositeSide.orderedLevels()) {
            if (!spec.side().crosses(OrderType.FOK, spec.price(), level.price)) {
                return false;
            }
            needed = simulateLevel(spec, level, needed);
            if (needed <= 0L) {
                return needed == 0L;
            }
        }
        return false;
    }

    private static long simulateLevel(PlaceSpec spec, PriceLevel level, long needed) {
        if (spec.stp() == StpMode.CANCEL_NEWEST && hasSelfOrder(spec.account(), level)) {
            return simulateBeforeBarrier(spec.account(), level, needed);
        }
        long rem = needed;
        for (LevelLink cur = level.headLink(); cur != null; cur = cur.next) {
            Order node = cur.order;
            boolean cancelOldest = spec.stp() == StpMode.CANCEL_OLDEST
                    && node.meta.account().equals(spec.account());
            if (!cancelOldest) {
                rem -= Math.min(rem, node.totalQty());
                if (rem == 0L) {
                    return 0L;
                }
            }
        }
        return rem;
    }

    private static boolean hasSelfOrder(String account, PriceLevel level) {
        for (LevelLink cur = level.headLink(); cur != null; cur = cur.next) {
            if (cur.order.meta.account().equals(account)) {
                return true;
            }
        }
        return false;
    }

    private static long simulateBeforeBarrier(String account, PriceLevel level, long needed) {
        long rem = needed;
        for (LevelLink cur = level.headLink(); cur != null; cur = cur.next) {
            Order node = cur.order;
            if (node.meta.account().equals(account)) {
                return -1L;
            }
            rem -= Math.min(rem, node.slice.visible());
            if (rem == 0L) {
                return 0L;
            }
        }
        return rem;
    }
}

/** Mutable state for a single aggressive matching step. */
final class MatchSession {
    final Order aggressor;
    final boolean preReserved;
    long rem;
    boolean cancelledNewest = false;
    private boolean traded = false;
    private long minPx = Long.MAX_VALUE;
    private long maxPx = Long.MIN_VALUE;

    MatchSession(Order aggressor, long initialQty, boolean preReserved) {
        this.aggressor = aggressor;
        this.rem = initialQty;
        this.preReserved = preReserved;
    }

    void recordFill(long fillQty, long execPrice) {
        this.rem -= fillQty;
        this.traded = true;
        this.minPx = Math.min(this.minPx, execPrice);
        this.maxPx = Math.max(this.maxPx, execPrice);
    }

    StepOutcome toOutcome() {
        return new StepOutcome(traded, minPx, maxPx);
    }
}

/** Executes price-time matching, STP resolution, remainder resting, and BFS stop cascades. */
final class OrderMatcher {
    private final SequenceClock clock;
    private final RiskLedger risk;
    private final Map<Long, Order> activeOrders;
    private final EventSink sink;

    OrderMatcher(
            SequenceClock clock,
            RiskLedger risk,
            Map<Long, Order> activeOrders,
            EventSink sink) {
        this.clock = clock;
        this.risk = risk;
        this.activeOrders = activeOrders;
        this.sink = sink;
    }

    void enterFresh(SymbolMarket market, Order incoming, long qty) {
        StepOutcome outcome = executeSinglePass(market, new MatchSession(incoming, qty, false));
        if (outcome.traded()) {
            runStopCascade(market, outcome);
        }
    }

    private void runStopCascade(SymbolMarket market, StepOutcome initial) {
        Deque<Order> queue = new ArrayDeque<>(
                market.stops.harvestTriggered(initial.minPx(), initial.maxPx()));
        while (!queue.isEmpty()) {
            StepOutcome next = activateStop(market, queue.pollFirst());
            if (next.traded()) {
                queue.addAll(market.stops.harvestTriggered(next.minPx(), next.maxPx()));
            }
        }
    }

    private StepOutcome activateStop(SymbolMarket market, Order stop) {
        activeOrders.remove(stop.meta.id());
        sink.triggered(stop.meta.id());
        long qty = stop.totalQty();
        stop.prepareReentry(OrderType.LIMIT, stop.price, qty, clock.nextPriority());
        return executeSinglePass(market, new MatchSession(stop, qty, true));
    }

    private StepOutcome executeSinglePass(SymbolMarket market, MatchSession session) {
        Order inc = session.aggressor;
        long startQty = session.rem;
        BookSide oppSide = market.side(inc.meta.side().opposite());
        while (session.rem > 0L) {
            PriceLevel best = oppSide.bestLevel();
            if (best == null || !inc.meta.side().crosses(inc.activeType, inc.price, best.price)) {
                break;
            }
            Order resting = best.headOrder();
            if (resolveStp(oppSide, session, resting)) {
                if (session.cancelledNewest) {
                    break;
                }
                continue;
            }
            applyFill(market, oppSide, session, resting);
        }
        settleTaker(market, session, startQty - session.rem);
        return session.toOutcome();
    }

    private boolean resolveStp(BookSide oppSide, MatchSession session, Order resting) {
        Order inc = session.aggressor;
        if (inc.meta.stp() == StpMode.NONE || !inc.meta.account().equals(resting.meta.account())) {
            return false;
        }
        if (inc.meta.stp() == StpMode.CANCEL_NEWEST) {
            sink.cancelled(inc.meta.id(), "STP");
            session.cancelledNewest = true;
            return true;
        }
        oppSide.removeOrder(resting);
        activeOrders.remove(resting.meta.id());
        risk.release(resting.meta.account(), resting.openNotional());
        resting.state = OrderState.DONE;
        sink.cancelled(resting.meta.id(), "STP");
        return true;
    }

    private void applyFill(
            SymbolMarket market, BookSide oppSide, MatchSession session, Order resting) {
        Order inc = session.aggressor;
        long fillQty = Math.min(session.rem, resting.slice.visible());
        long execPx = resting.price;
        sink.trade(TradeEvent.of(clock.nextTrade(), market.symbol, inc, resting, fillQty));
        market.stats.recordTrade(execPx, fillQty);
        session.recordFill(fillQty, execPx);

        resting.slice.consumeVisible(fillQty);
        resting.link.level.adjustVisible(-fillQty);
        risk.release(resting.meta.account(), fillQty * execPx);
        settleMaker(oppSide, resting);
    }

    private void settleMaker(BookSide oppSide, Order resting) {
        if (resting.slice.visible() > 0L) {
            return;
        }
        if (resting.slice.hidden() > 0L) {
            oppSide.replenishIceberg(resting, clock.nextPriority());
            return;
        }
        oppSide.removeOrder(resting);
        activeOrders.remove(resting.meta.id());
        resting.state = OrderState.DONE;
    }

    private void settleTaker(SymbolMarket market, MatchSession session, long filledQty) {
        Order inc = session.aggressor;
        if (session.preReserved && filledQty > 0L) {
            risk.release(inc.meta.account(), filledQty * inc.price);
        }
        if (session.cancelledNewest) {
            if (session.preReserved && session.rem > 0L) {
                risk.release(inc.meta.account(), session.rem * inc.price);
            }
            return;
        }
        if (session.rem > 0L) {
            restOrExpire(market, inc, session.rem, session.preReserved);
        }
    }

    private void restOrExpire(SymbolMarket market, Order inc, long rem, boolean preReserved) {
        if (inc.activeType.canRest()) {
            inc.slice.configureForRest(inc.activeType, rem);
            inc.state = OrderState.RESTING;
            market.side(inc.meta.side()).addOrder(inc);
            activeOrders.put(inc.meta.id(), inc);
            if (!preReserved) {
                risk.reserve(inc.meta.account(), rem * inc.price);
            }
        } else if (inc.activeType == OrderType.IOC) {
            sink.cancelled(inc.meta.id(), "IOC");
        } else if (inc.activeType == OrderType.MARKET) {
            sink.cancelled(inc.meta.id(), "MARKET_UNFILLED");
        }
    }
}

/** Coordinates protocol commands across risk ledger, symbol markets, and order matcher. */
final class MatchingEngine {
    private final SequenceClock clock = new SequenceClock();
    private final RiskLedger risk = new RiskLedger();
    private final Map<String, SymbolMarket> markets = new HashMap<>();
    private final Map<Long, Order> activeOrders = new HashMap<>();
    private final EventSink sink;
    private final OrderMatcher matcher;

    MatchingEngine(EventSink sink) {
        this.sink = sink;
        this.matcher = new OrderMatcher(clock, risk, activeOrders, sink);
    }

    void handleRisk(String account, long maxNotional) {
        risk.setLimit(account, maxNotional);
    }

    void handleBook(String symbol, long depth) {
        SymbolMarket market = markets.get(symbol);
        if (market == null || depth <= 0L) {
            sink.book(symbol, "NONE", "NONE");
            return;
        }
        sink.book(symbol, market.bids.formatDepth(depth), market.asks.formatDepth(depth));
    }

    void handleStats(String symbol) {
        SymbolMarket market = markets.get(symbol);
        if (market == null) {
            sink.stats(symbol, new SymbolStats(), 0, 0);
            return;
        }
        sink.stats(symbol, market.stats, market.openOrderCount(), market.stops.count());
    }

    void handleCancel(long orderId) {
        Order node = activeOrders.remove(orderId);
        if (node == null) {
            sink.error(orderId, "NOT_FOUND");
            return;
        }
        SymbolMarket market = markets.get(node.meta.symbol());
        if (node.state == OrderState.PENDING_STOP) {
            market.stops.remove(node);
        } else {
            market.side(node.meta.side()).removeOrder(node);
        }
        risk.release(node.meta.account(), node.openNotional());
        node.state = OrderState.DONE;
        sink.cancelled(orderId, "USER");
    }

    void handlePlace(PlaceSpec spec) {
        if (spec.violatesRisk(risk)) {
            sink.rejected(spec.orderId(), "RISK_LIMIT");
            return;
        }
        SymbolMarket market = markets.computeIfAbsent(spec.symbol(), SymbolMarket::new);
        if (spec.type() == OrderType.STOP_LIMIT) {
            parkStopOrder(market, spec);
            return;
        }
        if (spec.type() == OrderType.FOK
                && !FokSimulator.canFill(spec, market.side(spec.side().opposite()))) {
            sink.rejected(spec.orderId(), "FOK_UNFILLABLE");
            return;
        }
        Order incoming = new Order(spec, clock.nextPriority(), OrderState.DONE);
        matcher.enterFresh(market, incoming, spec.qty());
    }

    void handleModify(long orderId, long newPrice, long newQty) {
        Order node = activeOrders.get(orderId);
        if (node == null || node.state != OrderState.RESTING) {
            sink.error(orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldNotional = node.openNotional();
        long newNotional = newQty * newPrice;
        if (!risk.allowsDelta(node.meta.account(), oldNotional, newNotional)) {
            sink.rejected(orderId, "RISK_LIMIT");
            return;
        }
        sink.modified(orderId);
        risk.release(node.meta.account(), oldNotional);
        if (newPrice == node.price && newQty <= node.totalQty()) {
            long visDrop = node.slice.shrinkInPlace(node.activeType, newQty);
            node.link.level.adjustVisible(-visDrop);
            risk.reserve(node.meta.account(), newNotional);
            return;
        }
        reenterModified(node, newPrice, newQty);
    }

    private void parkStopOrder(SymbolMarket market, PlaceSpec spec) {
        Order stop = new Order(spec, clock.nextPriority(), OrderState.PENDING_STOP);
        market.stops.add(stop);
        activeOrders.put(stop.meta.id(), stop);
        risk.reserve(spec.account(), spec.notional());
    }

    private void reenterModified(Order node, long newPrice, long newQty) {
        SymbolMarket market = markets.get(node.meta.symbol());
        market.side(node.meta.side()).removeOrder(node);
        activeOrders.remove(node.meta.id());
        node.prepareReentry(node.activeType, newPrice, newQty, clock.nextPriority());
        matcher.enterFresh(market, node, newQty);
    }
}

/** Line-oriented command dispatcher for the Aegis matching engine protocol. */
final class CommandDispatcher {
    private final MatchingEngine engine;

    CommandDispatcher(MatchingEngine engine) {
        this.engine = engine;
    }

    boolean dispatchLine(String line) {
        StringTokenizer tok = new StringTokenizer(line);
        if (!tok.hasMoreTokens()) {
            return true;
        }
        String cmd = tok.nextToken();
        if ("END".equals(cmd)) {
            return false;
        }
        executeCommand(cmd, tok);
        return true;
    }

    private void executeCommand(String cmd, StringTokenizer tok) {
        switch (cmd) {
            case "PLACE" -> engine.handlePlace(PlaceSpec.parse(tok));
            case "CANCEL" -> engine.handleCancel(Long.parseLong(tok.nextToken()));
            case "MODIFY" -> engine.handleModify(
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()));
            case "RISK" -> engine.handleRisk(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "BOOK" -> engine.handleBook(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "STATS" -> engine.handleStats(tok.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + cmd);
        }
    }
}
