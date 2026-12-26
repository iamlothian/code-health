# Blinded Neutral 3rd-Party Judging Packet

## Model: `gemini-carbon-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 4120.1 ms | **Stress Time:** 597.5 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3018.5 ms | **Stress Time:** 519.8 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;
import java.util.TreeSet;

public class Solution {

    enum Side {
        BUY, SELL
    }

    enum OrderType {
        LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT
    }

    enum StpMode {
        NONE, CANCEL_NEWEST, CANCEL_OLDEST
    }

    enum OrderStatus {
        RESTING, PENDING_STOP, INACTIVE
    }

    static class Account {
        final String id;
        boolean hasMaxNotional = false;
        long maxNotional = 0;
        long openNotional = 0;

        Account(String id) {
            this.id = id;
        }
    }

    static class Order {
        final long orderId;
        final Account account;
        final SymbolBook symbolBook;
        final Side side;
        OrderType type;
        long price;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final StpMode stp;
        long prio;
        OrderStatus status = OrderStatus.INACTIVE;

        // Linked list pointers within PriceLevel
        Order prev;
        Order next;
        PriceLevel level;

        Order(long orderId, Account account, SymbolBook symbolBook, Side side, OrderType type,
              long price, long qty, long extra, StpMode stp, long prio) {
            this.orderId = orderId;
            this.account = account;
            this.symbolBook = symbolBook;
            this.side = side;
            this.type = type;
            this.price = price;
            this.stp = stp;
            this.prio = prio;
            if (type == OrderType.ICEBERG) {
                this.displayQty = extra;
                this.stopPrice = 0;
            } else if (type == OrderType.STOP_LIMIT) {
                this.displayQty = 0;
                this.stopPrice = extra;
            } else {
                this.displayQty = 0;
                this.stopPrice = 0;
            }
            this.visibleQty = qty;
            this.hiddenQty = 0;
        }

        long totalQty() {
            return visibleQty + hiddenQty;
        }
    }

    static class PriceLevel {
        final long price;
        long totalVisibleQty = 0;
        Order head;
        Order tail;

        PriceLevel(long price) {
            this.price = price;
        }

        void addLast(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
            totalVisibleQty += o.visibleQty;
        }

        void remove(Order o) {
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            } else {
                tail = o.prev;
            }
            totalVisibleQty -= o.visibleQty;
            o.prev = null;
            o.next = null;
            o.level = null;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static class SymbolBook {
        final String symbol;
        // BIDS: descending price
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        // ASKS: ascending price
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();

        // Pending STOP_LIMIT orders
        // BUY stops trigger when stop_price <= max_px -> keep sorted by stopPrice ASC, then prio ASC
        final TreeSet<Order> pendingBuyStops = new TreeSet<>((a, b) -> {
            int cmp = Long.compare(a.stopPrice, b.stopPrice);
            return cmp != 0 ? cmp : Long.compare(a.prio, b.prio);
        });
        // SELL stops trigger when stop_price >= min_px -> keep sorted by stopPrice DESC, then prio ASC
        final TreeSet<Order> pendingSellStops = new TreeSet<>((a, b) -> {
            int cmp = Long.compare(b.stopPrice, a.stopPrice);
            return cmp != 0 ? cmp : Long.compare(a.prio, b.prio);
        });

        long tradeCount = 0;
        long totalVol = 0;
        long totalNotional = 0;
        boolean hasLastTrade = false;
        long lastTradePrice = 0;
        int restingOrderCount = 0;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }

        TreeMap<Long, PriceLevel> getSideMap(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, PriceLevel> getOppositeSideMap(Side side) {
            return side == Side.BUY ? asks : bids;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = getSideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.addLast(o);
            o.status = OrderStatus.RESTING;
            restingOrderCount++;
        }

        void removeResting(Order o) {
            PriceLevel lvl = o.level;
            lvl.remove(o);
            if (lvl.isEmpty()) {
                getSideMap(o.side).remove(lvl.price);
            }
            o.status = OrderStatus.INACTIVE;
            restingOrderCount--;
        }

        void addPendingStop(Order o) {
            o.status = OrderStatus.PENDING_STOP;
            if (o.side == Side.BUY) {
                pendingBuyStops.add(o);
            } else {
                pendingSellStops.add(o);
            }
        }

        void removePendingStop(Order o) {
            if (o.side == Side.BUY) {
                pendingBuyStops.remove(o);
            } else {
                pendingSellStops.remove(o);
            }
            o.status = OrderStatus.INACTIVE;
        }

        int pendingStopCount() {
            return pendingBuyStops.size() + pendingSellStops.size();
        }
    }

    static class MatchOutcome {
        boolean traded = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;
        boolean cancelledNewest = false;
        long remainingQty = 0;
    }

    private long globalTradeSeq = 0;
    private long globalPrio = 0;
    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, SymbolBook> symbols = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private PrintWriter out;

    private Account getAccount(String id) {
        Account acc = accounts.get(id);
        if (acc == null) {
            acc = new Account(id);
            accounts.put(id, acc);
        }
        return acc;
    }

    private SymbolBook getSymbolBook(String sym) {
        SymbolBook sb = symbols.get(sym);
        if (sb == null) {
            sb = new SymbolBook(sym);
            symbols.put(sym, sb);
        }
        return sb;
    }

    private void handleRisk(String accountId, long maxNotional) {
        Account acc = getAccount(accountId);
        acc.hasMaxNotional = true;
        acc.maxNotional = maxNotional;
    }

    private boolean exceedsRisk(Account acc, long deltaNotional) {
        if (!acc.hasMaxNotional) {
            return false;
        }
        // Use exact check avoiding overflow if needed (max values: 25000 * 10^9 * 10^9 could exceed long if summed,
        // though problem states "totals fit in signed 64-bit integers")
        return acc.openNotional + deltaNotional > acc.maxNotional;
    }

    private void handlePlace(long orderId, String accountId, String symbolStr, Side side,
                             OrderType type, long price, long qty, long extra, StpMode stp) {
        Account acc = getAccount(accountId);
        SymbolBook book = getSymbolBook(symbolStr);

        // Step A: Pre-trade risk check for LIMIT, ICEBERG, STOP_LIMIT
        if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
            long reqNotional = qty * price;
            if (exceedsRisk(acc, reqNotional)) {
                out.println("REJECTED " + orderId + " RISK_LIMIT");
                return;
            }
        }

        // Step B: STOP_LIMIT submission
        if (type == OrderType.STOP_LIMIT) {
            long prio = ++globalPrio;
            Order stopOrder = new Order(orderId, acc, book, side, type, price, qty, extra, stp, prio);
            acc.openNotional += qty * price;
            book.addPendingStop(stopOrder);
            ordersById.put(orderId, stopOrder);
            return;
        }

        // Step C: FOK Atomicity Check
        if (type == OrderType.FOK) {
            if (!canFillFok(book, acc, side, price, qty, stp)) {
                out.println("REJECTED " + orderId + " FOK_UNFILLABLE");
                return;
            }
        }

        // Step D: Price-Time Priority Matching
        long prio = ++globalPrio;
        Order incoming = new Order(orderId, acc, book, side, type, price, qty, extra, stp, prio);
        MatchOutcome outcome = executeMatch(incoming, qty);

        // Step E: Post-Match Remainder Handling
        if (outcome.remainingQty > 0 && !outcome.cancelledNewest) {
            if (type == OrderType.LIMIT) {
                incoming.visibleQty = outcome.remainingQty;
                incoming.hiddenQty = 0;
                acc.openNotional += outcome.remainingQty * price;
                book.addResting(incoming);
                ordersById.put(orderId, incoming);
            } else if (type == OrderType.ICEBERG) {
                long vis = Math.min(incoming.displayQty, outcome.remainingQty);
                incoming.visibleQty = vis;
                incoming.hiddenQty = outcome.remainingQty - vis;
                acc.openNotional += outcome.remainingQty * price;
                book.addResting(incoming);
                ordersById.put(orderId, incoming);
            } else if (type == OrderType.IOC) {
                out.println("CANCELLED " + orderId + " IOC");
            } else if (type == OrderType.MARKET) {
                out.println("CANCELLED " + orderId + " MARKET_UNFILLED");
            }
        }

        // Step F: STOP_LIMIT Trigger Cascade (BFS)
        if (outcome.traded) {
            runStopCascade(book, outcome.minPx, outcome.maxPx);
        }
    }

    private boolean crosses(Side incomingSide, OrderType incomingType, long incomingPrice, long restingPrice) {
        if (incomingType == OrderType.MARKET) {
            return true;
        }
        if (incomingSide == Side.BUY) {
            return restingPrice <= incomingPrice;
        } else {
            return restingPrice >= incomingPrice;
        }
    }

    private boolean canFillFok(SymbolBook book, Account incomingAcc, Side side, long limitPrice, long qtyNeeded, StpMode stp) {
        long rem = qtyNeeded;
        TreeMap<Long, PriceLevel> oppMap = book.getOppositeSideMap(side);

        for (Map.Entry<Long, PriceLevel> entry : oppMap.entrySet()) {
            long lvlPrice = entry.getKey();
            if (!crosses(side, OrderType.FOK, limitPrice, lvlPrice)) {
                break;
            }
            PriceLevel lvl = entry.getValue();

            // Simulate matching at this price level
            // Note: Iceberg replenishment gives a fresh prio at the back of THIS price level's FIFO queue!
            // Because all orders in this PriceLevel have the exact same price, we must simulate the FIFO queue
            // at this price level accurately (especially with STP CANCEL_NEWEST / CANCEL_OLDEST + Iceberg replenishment).
            ArrayDeque<SimOrder> simQueue = new ArrayDeque<>();
            for (Order curr = lvl.head; curr != null; curr = curr.next) {
                simQueue.addLast(new SimOrder(curr.account, curr.visibleQty, curr.hiddenQty, curr.displayQty));
            }

            while (rem > 0 && !simQueue.isEmpty()) {
                SimOrder resting = simQueue.peekFirst();
                if (resting.account == incomingAcc && stp != StpMode.NONE) {
                    if (stp == StpMode.CANCEL_NEWEST) {
                        return false; // Discards remaining incoming.rem -> cannot fill full qty
                    } else if (stp == StpMode.CANCEL_OLDEST) {
                        simQueue.pollFirst();
                        continue;
                    }
                }

                long fill = Math.min(rem, resting.visibleQty);
                rem -= fill;
                resting.visibleQty -= fill;

                if (resting.visibleQty == 0) {
                    simQueue.pollFirst();
                    if (resting.hiddenQty > 0) {
                        long rep = Math.min(resting.displayQty, resting.hiddenQty);
                        resting.visibleQty = rep;
                        resting.hiddenQty -= rep;
                        simQueue.addLast(resting);
                    }
                }
            }

            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    static class SimOrder {
        final Account account;
        long visibleQty;
        long hiddenQty;
        final long displayQty;

        SimOrder(Account account, long visibleQty, long hiddenQty, long displayQty) {
            this.account = account;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
        }
    }

    private MatchOutcome executeMatch(Order incoming, long initialRem) {
        MatchOutcome outcome = new MatchOutcome();
        long rem = initialRem;
        SymbolBook book = incoming.symbolBook;
        TreeMap<Long, PriceLevel> oppMap = book.getOppositeSideMap(incoming.side);

        while (rem > 0 && !oppMap.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppMap.firstEntry();
            PriceLevel bestLevel = bestEntry.getValue();
            Order resting = bestLevel.head;

            if (!crosses(incoming.side, incoming.type, incoming.price, resting.price)) {
                break;
            }

            // STP check
            if (incoming.account == resting.account && incoming.stp != StpMode.NONE) {
                if (incoming.stp == StpMode.CANCEL_NEWEST) {
                    out.println("CANCELLED " + incoming.orderId + " STP");
                    outcome.cancelledNewest = true;
                    outcome.remainingQty = 0;
                    return outcome;
                } else if (incoming.stp == StpMode.CANCEL_OLDEST) {
                    long restingRemTotal = resting.totalQty();
                    resting.account.openNotional -= restingRemTotal * resting.price;
                    book.removeResting(resting);
                    ordersById.remove(resting.orderId);
                    out.println("CANCELLED " + resting.orderId + " STP");
                    continue;
                }
            }

            // Fill execution
            long fillQty = Math.min(rem, resting.visibleQty);
            long execPrice = resting.price;

            long tradeSeq = ++globalTradeSeq;
            long buyOrderId = incoming.side == Side.BUY ? incoming.orderId : resting.orderId;
            long sellOrderId = incoming.side == Side.SELL ? incoming.orderId : resting.orderId;

            out.println("TRADE " + tradeSeq + " " + book.symbol + " " + buyOrderId + " " + sellOrderId + " " + execPrice + " " + fillQty);

            // Update symbol stats
            book.tradeCount++;
            book.totalVol += fillQty;
            book.totalNotional += fillQty * execPrice;
            book.hasLastTrade = true;
            book.lastTradePrice = execPrice;

            // Update outcome trade price range
            outcome.traded = true;
            if (execPrice < outcome.minPx) outcome.minPx = execPrice;
            if (execPrice > outcome.maxPx) outcome.maxPx = execPrice;

            // Adjust quantities and open_notional
            rem -= fillQty;
            resting.visibleQty -= fillQty;
            bestLevel.totalVisibleQty -= fillQty;
            resting.account.openNotional -= fillQty * resting.price;

            // Resting ICEBERG replenishment or removal
            if (resting.visibleQty == 0) {
                if (resting.hiddenQty > 0) {
                    // Remove from front of level and move to back with replenished slice & fresh prio
                    bestLevel.remove(resting); // Note: resting.visibleQty is 0 so totalVisibleQty -= 0
                    long rep = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = rep;
                    resting.hiddenQty -= rep;
                    resting.prio = ++globalPrio;
                    bestLevel.addLast(resting);
                } else {
                    book.removeResting(resting);
                    ordersById.remove(resting.orderId);
                }
            }
        }

        outcome.remainingQty = rem;
        return outcome;
    }

    private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
        List<Order> newlyTriggered = new ArrayList<>();

        // BUY stop triggers iff stop.stop_price <= max_px
        Iterator<Order> buyIt = book.pendingBuyStops.iterator();
        while (buyIt.hasNext()) {
            Order s = buyIt.next();
            if (s.stopPrice <= maxPx) {
                newlyTriggered.add(s);
                buyIt.remove();
                s.status = OrderStatus.INACTIVE;
            } else {
                break; // sorted ascending by stopPrice
            }
        }

        // SELL stop triggers iff stop.stop_price >= min_px
        Iterator<Order> sellIt = book.pendingSellStops.iterator();
        while (sellIt.hasNext()) {
            Order s = sellIt.next();
            if (s.stopPrice >= minPx) {
                newlyTriggered.add(s);
                sellIt.remove();
                s.status = OrderStatus.INACTIVE;
            } else {
                break; // sorted descending by stopPrice
            }
        }

        if (!newlyTriggered.isEmpty()) {
            newlyTriggered.sort(Comparator.comparingLong(o -> o.prio));
            for (Order s : newlyTriggered) {
                queue.addLast(s);
            }
        }
    }

    private void runStopCascade(SymbolBook book, long initialMinPx, long initialMaxPx) {
        ArrayDeque<Order> activationQueue = new ArrayDeque<>();
        collectTriggeredStops(book, initialMinPx, initialMaxPx, activationQueue);

        while (!activationQueue.isEmpty()) {
            Order s = activationQueue.pollFirst();
            // Note: s is removed from pendingStops. While in activationQueue, could it have been cancelled?
            // All commands are single-threaded sequential; cascade happens within a single PLACE or MODIFY command.
            // Can STP CANCEL_OLDEST cancel a stop in activationQueue? No, STP only hits resting orders on the book!
            ordersById.remove(s.orderId);

            out.println("TRIGGERED " + s.orderId);

            long origQty = s.visibleQty; // stored in visibleQty when created as STOP_LIMIT
            // Release full qty * s.price upfront, then re-add resting remainder if it rests!
            // Let's verify: During executeMatch, could STP or anything inspect open_notional(s.account)?
            // No risk check happens during matching or stop cascade! And removing origQty * s.price upfront
            // then adding rem * s.price if it rests is mathematically identical to:
            // "s's qty * price is already counted in open_notional(s.account) from submission: release filled_qty * s.price
            // for immediate fills (and rem * s.price if terminated by CANCEL_NEWEST), leaving any resting remainder in open_notional."
            // Even better: if s self-trades with another resting order of s.account, neither affects risk checks during matching,
            // and at the end of matching, open_notional has exact resting remainder!
            s.account.openNotional -= origQty * s.price;

            s.type = OrderType.LIMIT;
            s.prio = ++globalPrio;
            s.hiddenQty = 0;

            MatchOutcome outcome = executeMatch(s, origQty);

            if (outcome.remainingQty > 0 && !outcome.cancelledNewest) {
                s.visibleQty = outcome.remainingQty;
                s.hiddenQty = 0;
                s.account.openNotional += outcome.remainingQty * s.price;
                book.addResting(s);
                ordersById.put(s.orderId, s);
            }

            if (outcome.traded) {
                collectTriggeredStops(book, outcome.minPx, outcome.maxPx, activationQueue);
            }
        }
    }

    private void handleCancel(long orderId) {
        Order o = ordersById.get(orderId);
        if (o == null || (o.status != OrderStatus.RESTING && o.status != OrderStatus.PENDING_STOP)) {
            out.println("ERR " + orderId + " NOT_FOUND");
            return;
        }

        if (o.status == OrderStatus.RESTING) {
            long remTotal = o.totalQty();
            o.account.openNotional -= remTotal * o.price;
            o.symbolBook.removeResting(o);
            ordersById.remove(orderId);
            out.println("CANCELLED " + orderId + " USER");
        } else if (o.status == OrderStatus.PENDING_STOP) {
            long remTotal = o.totalQty();
            o.account.openNotional -= remTotal * o.price;
            o.symbolBook.removePendingStop(o);
            ordersById.remove(orderId);
            out.println("CANCELLED " + orderId + " USER");
        }
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        Order o = ordersById.get(orderId);
        if (o == null || o.status != OrderStatus.RESTING || (o.type != OrderType.LIMIT && o.type != OrderType.ICEBERG)) {
            out.println("ERR " + orderId + " NOT_MODIFIABLE");
            return;
        }

        long oldPrice = o.price;
        long oldTotalQty = o.totalQty();
        long deltaNotional = newQty * newPrice - oldTotalQty * oldPrice;

        if (exceedsRisk(o.account, deltaNotional)) {
            out.println("REJECTED " + orderId + " RISK_LIMIT");
            return;
        }

        out.println("MODIFIED " + orderId);
        o.account.openNotional -= oldTotalQty * oldPrice;

        if (newPrice == oldPrice && newQty <= oldTotalQty) {
            // Case 1: Priority Preserved
            PriceLevel lvl = o.level;
            long oldVis = o.visibleQty;
            if (o.type == OrderType.LIMIT) {
                o.visibleQty = newQty;
                o.hiddenQty = 0;
            } else {
                // ICEBERG: shrink hidden reserve first, then visible slice
                long newVis = Math.min(oldVis, newQty);
                o.visibleQty = newVis;
                o.hiddenQty = newQty - newVis;
            }
            lvl.totalVisibleQty += (o.visibleQty - oldVis);
            o.account.openNotional += newQty * newPrice;
        } else {
            // Case 2: Priority Reset & Re-Match
            SymbolBook book = o.symbolBook;
            book.removeResting(o);
            ordersById.remove(orderId);

            o.price = newPrice;
            o.prio = ++globalPrio;

            MatchOutcome outcome = executeMatch(o, newQty);

            if (outcome.remainingQty > 0 && !outcome.cancelledNewest) {
                if (o.type == OrderType.LIMIT) {
                    o.visibleQty = outcome.remainingQty;
                    o.hiddenQty = 0;
                } else {
                    long vis = Math.min(o.displayQty, outcome.remainingQty);
                    o.visibleQty = vis;
                    o.hiddenQty = outcome.remainingQty - vis;
                }
                o.account.openNotional += outcome.remainingQty * newPrice;
                book.addResting(o);
                ordersById.put(orderId, o);
            }

            if (outcome.traded) {
                runStopCascade(book, outcome.minPx, outcome.maxPx);
            }
        }
    }

    private void handleBook(String symbolStr, long depth) {
        SymbolBook book = symbols.get(symbolStr);
        String bidsStr = formatSide(book == null ? null : book.bids, depth);
        String asksStr = formatSide(book == null ? null : book.asks, depth);
        out.println("BOOK " + symbolStr + " BIDS " + bidsStr + " ASKS " + asksStr);
    }

    private String formatSide(TreeMap<Long, PriceLevel> sideMap, long depth) {
        if (sideMap == null || sideMap.isEmpty() || depth <= 0) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        long count = 0;
        for (Map.Entry<Long, PriceLevel> entry : sideMap.entrySet()) {
            if (count >= depth) {
                break;
            }
            PriceLevel lvl = entry.getValue();
            if (lvl.totalVisibleQty <= 0) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(lvl.price).append(':').append(lvl.totalVisibleQty);
            count++;
        }
        return count == 0 ? "NONE" : sb.toString();
    }

    private void handleStats(String symbolStr) {
        SymbolBook book = symbols.get(symbolStr);
        if (book == null) {
            out.println("STATS " + symbolStr + " TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
            return;
        }
        String lastStr = book.hasLastTrade ? Long.toString(book.lastTradePrice) : "NONE";
        out.println("STATS " + symbolStr
                + " TRADES " + book.tradeCount
                + " VOL " + book.totalVol
                + " NOTIONAL " + book.totalNotional
                + " LAST " + lastStr
                + " OPEN " + book.restingOrderCount
                + " STOPS " + book.pendingStopCount());
    }

    private void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        out = new PrintWriter(new BufferedWriter(new OutputStreamWriter(System.out)));

        String line;
        while ((line = br.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if ("END".equals(cmd)) {
                break;
            }
            switch (cmd) {
                case "RISK": {
                    String account = st.nextToken();
                    long maxNotional = Long.parseLong(st.nextToken());
                    handleRisk(account, maxNotional);
                    break;
                }
                case "PLACE": {
                    long orderId = Long.parseLong(st.nextToken());
                    String account = st.nextToken();
                    String symbol = st.nextToken();
                    Side side = Side.valueOf(st.nextToken());
                    OrderType type = OrderType.valueOf(st.nextToken());
                    long price = Long.parseLong(st.nextToken());
                    long qty = Long.parseLong(st.nextToken());
                    long extra = Long.parseLong(st.nextToken());
                    StpMode stp = StpMode.valueOf(st.nextToken());
                    handlePlace(orderId, account, symbol, side, type, price, qty, extra, stp);
                    break;
                }
                case "CANCEL": {
                    long orderId = Long.parseLong(st.nextToken());
                    handleCancel(orderId);
                    break;
                }
                case "MODIFY": {
                    long orderId = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    handleModify(orderId, newPrice, newQty);
                    break;
                }
                case "BOOK": {
                    String symbol = st.nextToken();
                    long depth = Long.parseLong(st.nextToken());
                    handleBook(symbol, depth);
                    break;
                }
                case "STATS": {
                    String symbol = st.nextToken();
                    handleStats(symbol);
                    break;
                }
                default:
                    break;
            }
        }
        out.flush();
    }

    public static void main(String[] args) throws Exception {
        new Solution().run();
    }
}
```

## Model: `gemini-helium-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3336.2 ms | **Stress Time:** 706.8 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1820.9 ms | **Stress Time:** 383.6 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {
    private static final int TYPE_LIMIT = 0;
    private static final int TYPE_MARKET = 1;
    private static final int TYPE_IOC = 2;
    private static final int TYPE_FOK = 3;
    private static final int TYPE_ICEBERG = 4;
    private static final int TYPE_STOP_LIMIT = 5;

    private static final int STP_NONE = 0;
    private static final int STP_CANCEL_NEWEST = 1;
    private static final int STP_CANCEL_OLDEST = 2;

    private static final class Order {
        long id;
        String account;
        String symbol;
        boolean isBuy;
        int type;
        long price;
        long visibleQty;
        long hiddenQty;
        long displayQty;
        long stopPrice;
        int stp;
        long prio;
        boolean active;
        boolean isStop;

        Order prev;
        Order next;
        PriceLevel level;
    }

    private static final class PriceLevel {
        final long price;
        long visibleTotal;
        Order head;
        Order tail;

        PriceLevel(long price) {
            this.price = price;
        }

        void append(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
            visibleTotal += o.visibleQty;
        }

        void remove(Order o) {
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            } else {
                tail = o.prev;
            }
            o.prev = null;
            o.next = null;
            o.level = null;
            visibleTotal -= o.visibleQty;
        }
    }

    private static final class SimSlice {
        final String account;
        final long visibleQty;
        final long hiddenQty;
        final long displayQty;

        SimSlice(String account, long visibleQty, long hiddenQty, long displayQty) {
            this.account = account;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
        }
    }

    private static final class SymbolBook {
        final String symbol;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final List<Order> pendingStops = new ArrayList<>();
        int openCount;
        long tradeCount;
        long totalVol;
        long totalNotional;
        boolean hasLastTrade;
        long lastTradePrice;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }

        TreeMap<Long, PriceLevel> sideMap(boolean isBuy) {
            return isBuy ? bids : asks;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.isBuy);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.append(o);
            o.active = true;
            o.isStop = false;
            openCount++;
        }

        void removeResting(Order o) {
            PriceLevel lvl = o.level;
            lvl.remove(o);
            if (lvl.head == null) {
                sideMap(o.isBuy).remove(lvl.price);
            }
            o.active = false;
            openCount--;
        }
    }

    private static final Map<String, SymbolBook> books = new HashMap<>();
    private static final Map<Long, Order> orders = new HashMap<>();
    private static final Map<String, Long> maxNotionalMap = new HashMap<>();
    private static final Map<String, Long> openNotionalMap = new HashMap<>();
    private static long nextTradeSeq = 1;
    private static long nextPrio = 1;

    private static SymbolBook getBook(String symbol) {
        SymbolBook b = books.get(symbol);
        if (b == null) {
            b = new SymbolBook(symbol);
            books.put(symbol, b);
        }
        return b;
    }

    private static long getOpenNotional(String account) {
        Long v = openNotionalMap.get(account);
        return v == null ? 0L : v;
    }

    private static void addOpenNotional(String account, long delta) {
        long cur = getOpenNotional(account);
        openNotionalMap.put(account, cur + delta);
    }

    private static boolean checkRisk(String account, long delta) {
        Long cap = maxNotionalMap.get(account);
        if (cap == null) {
            return true;
        }
        return getOpenNotional(account) + delta <= cap;
    }

    private static int parseType(String s) {
        return switch (s) {
            case "LIMIT" -> TYPE_LIMIT;
            case "MARKET" -> TYPE_MARKET;
            case "IOC" -> TYPE_IOC;
            case "FOK" -> TYPE_FOK;
            case "ICEBERG" -> TYPE_ICEBERG;
            case "STOP_LIMIT" -> TYPE_STOP_LIMIT;
            default -> throw new IllegalArgumentException("Unknown type: " + s);
        };
    }

    private static int parseStp(String s) {
        return switch (s) {
            case "NONE" -> STP_NONE;
            case "CANCEL_NEWEST" -> STP_CANCEL_NEWEST;
            case "CANCEL_OLDEST" -> STP_CANCEL_OLDEST;
            default -> throw new IllegalArgumentException("Unknown stp: " + s);
        };
    }

    private static boolean canFillFok(SymbolBook book, Order incoming, long totalQty) {
        TreeMap<Long, PriceLevel> opp = book.sideMap(!incoming.isBuy);
        long rem = totalQty;
        for (PriceLevel lvl : opp.values()) {
            if (incoming.isBuy ? lvl.price > incoming.price : lvl.price < incoming.price) {
                break;
            }
            ArrayDeque<SimSlice> replenished = new ArrayDeque<>();
            for (Order resting = lvl.head; resting != null && rem > 0; resting = resting.next) {
                if (incoming.account.equals(resting.account) && incoming.stp != STP_NONE) {
                    if (incoming.stp == STP_CANCEL_NEWEST) {
                        return false;
                    }
                    continue;
                }
                long fill = Math.min(rem, resting.visibleQty);
                rem -= fill;
                if (resting.visibleQty == fill && resting.hiddenQty > 0) {
                    long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                    replenished.addLast(new SimSlice(resting.account, nextVis, resting.hiddenQty - nextVis, resting.displayQty));
                }
            }
            while (!replenished.isEmpty() && rem > 0) {
                SimSlice s = replenished.pollFirst();
                long fill = Math.min(rem, s.visibleQty);
                rem -= fill;
                if (s.visibleQty == fill && s.hiddenQty > 0) {
                    long nextVis = Math.min(s.displayQty, s.hiddenQty);
                    replenished.addLast(new SimSlice(s.account, nextVis, s.hiddenQty - nextVis, s.displayQty));
                }
            }
            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    private static long[] executeMatch(SymbolBook book, Order incoming, long qty, StringBuilder out) {
        TreeMap<Long, PriceLevel> opp = book.sideMap(!incoming.isBuy);
        long rem = qty;
        boolean cancelNewest = false;
        boolean anyTrade = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;

        while (rem > 0) {
            Map.Entry<Long, PriceLevel> entry = opp.firstEntry();
            if (entry == null) {
                break;
            }
            PriceLevel lvl = entry.getValue();
            if (incoming.type != TYPE_MARKET) {
                if (incoming.isBuy ? lvl.price > incoming.price : lvl.price < incoming.price) {
                    break;
                }
            }
            Order resting = lvl.head;
            if (incoming.account.equals(resting.account) && incoming.stp != STP_NONE) {
                if (incoming.stp == STP_CANCEL_NEWEST) {
                    out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                    cancelNewest = true;
                    rem = 0;
                    break;
                } else {
                    long released = (resting.visibleQty + resting.hiddenQty) * resting.price;
                    book.removeResting(resting);
                    orders.remove(resting.id);
                    addOpenNotional(resting.account, -released);
                    out.append("CANCELLED ").append(resting.id).append(" STP\n");
                    continue;
                }
            }

            long fill = Math.min(rem, resting.visibleQty);
            long execPx = resting.price;
            long seq = nextTradeSeq++;
            long buyId = incoming.isBuy ? incoming.id : resting.id;
            long sellId = incoming.isBuy ? resting.id : incoming.id;

            out.append("TRADE ").append(seq)
               .append(' ').append(book.symbol)
               .append(' ').append(buyId)
               .append(' ').append(sellId)
               .append(' ').append(execPx)
               .append(' ').append(fill).append('\n');

            book.tradeCount++;
            book.totalVol += fill;
            book.totalNotional += fill * execPx;
            book.hasLastTrade = true;
            book.lastTradePrice = execPx;

            anyTrade = true;
            if (execPx < minPx) {
                minPx = execPx;
            }
            if (execPx > maxPx) {
                maxPx = execPx;
            }

            rem -= fill;
            resting.visibleQty -= fill;
            lvl.visibleTotal -= fill;
            addOpenNotional(resting.account, -fill * resting.price);

            if (resting.visibleQty == 0) {
                if (resting.hiddenQty > 0) {
                    lvl.remove(resting);
                    long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = nextVis;
                    resting.hiddenQty -= nextVis;
                    resting.prio = nextPrio++;
                    lvl.append(resting);
                } else {
                    book.removeResting(resting);
                    orders.remove(resting.id);
                }
            }
        }

        if (rem > 0 && !cancelNewest) {
            if (incoming.type == TYPE_LIMIT) {
                incoming.visibleQty = rem;
                incoming.hiddenQty = 0;
                book.addResting(incoming);
                orders.put(incoming.id, incoming);
                addOpenNotional(incoming.account, rem * incoming.price);
            } else if (incoming.type == TYPE_ICEBERG) {
                long vis = Math.min(incoming.displayQty, rem);
                incoming.visibleQty = vis;
                incoming.hiddenQty = rem - vis;
                book.addResting(incoming);
                orders.put(incoming.id, incoming);
                addOpenNotional(incoming.account, rem * incoming.price);
            } else if (incoming.type == TYPE_IOC) {
                out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
            } else if (incoming.type == TYPE_MARKET) {
                out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
            }
        }

        return anyTrade ? new long[]{minPx, maxPx} : null;
    }

    private static void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
        if (book.pendingStops.isEmpty()) {
            return;
        }
        List<Order> triggered = new ArrayList<>();
        List<Order> remaining = new ArrayList<>();
        for (Order s : book.pendingStops) {
            boolean fire = s.isBuy ? (s.stopPrice <= maxPx) : (s.stopPrice >= minPx);
            if (fire) {
                triggered.add(s);
            } else {
                remaining.add(s);
            }
        }
        if (triggered.isEmpty()) {
            return;
        }
        book.pendingStops.clear();
        book.pendingStops.addAll(remaining);
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        for (Order s : triggered) {
            s.isStop = false;
            s.active = false;
            orders.remove(s.id);
            queue.addLast(s);
        }
    }

    private static void runStopCascade(SymbolBook book, long minPx, long maxPx, StringBuilder out) {
        ArrayDeque<Order> queue = new ArrayDeque<>();
        collectTriggeredStops(book, minPx, maxPx, queue);
        while (!queue.isEmpty()) {
            Order s = queue.pollFirst();
            out.append("TRIGGERED ").append(s.id).append('\n');
            long qty = s.visibleQty;
            // Remove pending notional before executing as a standard LIMIT order; any resting remainder is re-added.
            addOpenNotional(s.account, -qty * s.price);
            s.type = TYPE_LIMIT;
            s.prio = nextPrio++;
            long[] range = executeMatch(book, s, qty, out);
            if (range != null) {
                collectTriggeredStops(book, range[0], range[1], queue);
            }
        }
    }

    private static void handleBook(String symbol, int depth, StringBuilder out) {
        SymbolBook book = books.get(symbol);
        out.append("BOOK ").append(symbol).append(" BIDS ");
        appendSide(book == null ? null : book.bids, depth, out);
        out.append(" ASKS ");
        appendSide(book == null ? null : book.asks, depth, out);
        out.append('\n');
    }

    private static void appendSide(TreeMap<Long, PriceLevel> side, int depth, StringBuilder out) {
        if (side == null || side.isEmpty() || depth <= 0) {
            out.append("NONE");
            return;
        }
        int count = 0;
        for (PriceLevel lvl : side.values()) {
            if (lvl.visibleTotal <= 0) {
                continue;
            }
            if (count > 0) {
                out.append(',');
            }
            out.append(lvl.price).append(':').append(lvl.visibleTotal);
            count++;
            if (count >= depth) {
                break;
            }
        }
        if (count == 0) {
            out.append("NONE");
        }
    }

    private static void handleStats(String symbol, StringBuilder out) {
        SymbolBook book = books.get(symbol);
        if (book == null) {
            out.append("STATS ").append(symbol)
               .append(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0\n");
            return;
        }
        out.append("STATS ").append(symbol)
           .append(" TRADES ").append(book.tradeCount)
           .append(" VOL ").append(book.totalVol)
           .append(" NOTIONAL ").append(book.totalNotional)
           .append(" LAST ").append(book.hasLastTrade ? Long.toString(book.lastTradePrice) : "NONE")
           .append(" OPEN ").append(book.openCount)
           .append(" STOPS ").append(book.pendingStops.size())
           .append('\n');
    }

    public static void main(String[] args) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out));
        StringBuilder out = new StringBuilder();
        String line;

        while ((line = br.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if (cmd.equals("END")) {
                break;
            }
            switch (cmd) {
                case "RISK" -> {
                    String account = st.nextToken();
                    long maxNotional = Long.parseLong(st.nextToken());
                    maxNotionalMap.put(account, maxNotional);
                }
                case "PLACE" -> {
                    long id = Long.parseLong(st.nextToken());
                    String account = st.nextToken();
                    String symbol = st.nextToken();
                    boolean isBuy = st.nextToken().equals("BUY");
                    int type = parseType(st.nextToken());
                    long price = Long.parseLong(st.nextToken());
                    long qty = Long.parseLong(st.nextToken());
                    long extra = Long.parseLong(st.nextToken());
                    int stp = parseStp(st.nextToken());

                    if (type == TYPE_LIMIT || type == TYPE_ICEBERG || type == TYPE_STOP_LIMIT) {
                        if (!checkRisk(account, qty * price)) {
                            out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
                            break;
                        }
                    }

                    SymbolBook book = getBook(symbol);
                    Order o = new Order();
                    o.id = id;
                    o.account = account;
                    o.symbol = symbol;
                    o.isBuy = isBuy;
                    o.type = type;
                    o.price = price;
                    o.stp = stp;
                    if (type == TYPE_ICEBERG) {
                        o.displayQty = extra;
                    } else if (type == TYPE_STOP_LIMIT) {
                        o.stopPrice = extra;
                    }

                    if (type == TYPE_STOP_LIMIT) {
                        o.prio = nextPrio++;
                        o.visibleQty = qty;
                        o.hiddenQty = 0;
                        o.active = true;
                        o.isStop = true;
                        book.pendingStops.add(o);
                        orders.put(id, o);
                        addOpenNotional(account, qty * price);
                        break;
                    }

                    if (type == TYPE_FOK) {
                        if (!canFillFok(book, o, qty)) {
                            out.append("REJECTED ").append(id).append(" FOK_UNFILLABLE\n");
                            break;
                        }
                    }

                    o.prio = nextPrio++;
                    long[] range = executeMatch(book, o, qty, out);
                    if (range != null) {
                        runStopCascade(book, range[0], range[1], out);
                    }
                }
                case "CANCEL" -> {
                    long id = Long.parseLong(st.nextToken());
                    Order o = orders.remove(id);
                    if (o == null || !o.active) {
                        out.append("ERR ").append(id).append(" NOT_FOUND\n");
                        break;
                    }
                    SymbolBook book = books.get(o.symbol);
                    if (o.isStop) {
                        book.pendingStops.remove(o);
                        o.active = false;
                        addOpenNotional(o.account, -o.visibleQty * o.price);
                    } else {
                        long released = (o.visibleQty + o.hiddenQty) * o.price;
                        book.removeResting(o);
                        addOpenNotional(o.account, -released);
                    }
                    out.append("CANCELLED ").append(id).append(" USER\n");
                }
                case "MODIFY" -> {
                    long id = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    Order o = orders.get(id);
                    if (o == null || !o.active || o.isStop) {
                        out.append("ERR ").append(id).append(" NOT_MODIFIABLE\n");
                        break;
                    }
                    long oldTotal = o.visibleQty + o.hiddenQty;
                    long oldNotional = oldTotal * o.price;
                    long newNotional = newQty * newPrice;
                    if (!checkRisk(o.account, newNotional - oldNotional)) {
                        out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
                        break;
                    }
                    out.append("MODIFIED ").append(id).append('\n');
                    addOpenNotional(o.account, -oldNotional);

                    if (newPrice == o.price && newQty <= oldTotal) {
                        PriceLevel lvl = o.level;
                        if (o.type == TYPE_LIMIT) {
                            lvl.visibleTotal += (newQty - o.visibleQty);
                            o.visibleQty = newQty;
                            o.hiddenQty = 0;
                        } else {
                            long newVis = Math.min(o.visibleQty, newQty);
                            lvl.visibleTotal += (newVis - o.visibleQty);
                            o.visibleQty = newVis;
                            o.hiddenQty = newQty - newVis;
                        }
                        addOpenNotional(o.account, newNotional);
                    } else {
                        SymbolBook book = books.get(o.symbol);
                        book.removeResting(o);
                        orders.remove(o.id);
                        o.price = newPrice;
                        o.visibleQty = 0;
                        o.hiddenQty = 0;
                        o.prio = nextPrio++;
                        long[] range = executeMatch(book, o, newQty, out);
                        if (range != null) {
                            runStopCascade(book, range[0], range[1], out);
                        }
                    }
                }
                case "BOOK" -> {
                    String symbol = st.nextToken();
                    int depth = Integer.parseInt(st.nextToken());
                    handleBook(symbol, depth, out);
                }
                case "STATS" -> {
                    String symbol = st.nextToken();
                    handleStats(symbol, out);
                }
                default -> {
                    // Ignore unknown commands
                }
            }
        }

        bw.write(out.toString());
        bw.flush();
    }
}
```

## Model: `gemini-helium-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3249.5 ms | **Stress Time:** 625.5 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2142.2 ms | **Stress Time:** 553.5 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public class Solution {
    private enum Side { BUY, SELL }
    private enum OrderType { LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT }
    private enum Stp { NONE, CANCEL_NEWEST, CANCEL_OLDEST }

    private static final class Account {
        final String name;
        boolean hasRiskLimit;
        long maxNotional;
        long openNotional;

        Account(String name) {
            this.name = name;
        }

        boolean wouldExceedRisk(long addNotional) {
            if (!hasRiskLimit) return false;
            return openNotional > maxNotional || addNotional > maxNotional - openNotional;
        }

        boolean wouldExceedModifyRisk(long oldNotional, long newNotional) {
            if (!hasRiskLimit) return false;
            long base = openNotional - oldNotional;
            return base > maxNotional || newNotional > maxNotional - base;
        }
    }

    private static final class Order {
        final long id;
        final Account account;
        final SymbolBook symbol;
        final Side side;
        OrderType type;
        final Stp stp;
        final long displayQty;
        final long stopPrice;

        long price;
        long visibleQty;
        long hiddenQty;
        long prio;
        long origPrio;
        boolean pendingStop;
        boolean active;

        Order(long id, Account account, SymbolBook symbol, Side side, OrderType type,
              long price, long qty, long extra, Stp stp) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.stp = stp;
            if (type == OrderType.ICEBERG) {
                this.displayQty = extra;
                this.stopPrice = 0;
            } else if (type == OrderType.STOP_LIMIT) {
                this.displayQty = 0;
                this.stopPrice = extra;
            } else {
                this.displayQty = 0;
                this.stopPrice = 0;
            }
            this.visibleQty = qty;
            this.hiddenQty = 0;
        }

        long totalQty() {
            return visibleQty + hiddenQty;
        }
    }

    private static final class PriceLevel {
        final long price;
        long totalVisibleQty;
        final TreeMap<Long, Order> orders = new TreeMap<>();

        PriceLevel(long price) {
            this.price = price;
        }

        void add(Order o) {
            orders.put(o.prio, o);
            totalVisibleQty += o.visibleQty;
        }

        void remove(Order o) {
            orders.remove(o.prio);
            totalVisibleQty -= o.visibleQty;
        }

        boolean isEmpty() {
            return orders.isEmpty();
        }
    }

    private static final class SimEntry {
        final Account account;
        final long displayQty;
        long visible;
        long hidden;

        SimEntry(Order o) {
            this.account = o.account;
            this.displayQty = o.displayQty;
            this.visible = o.visibleQty;
            this.hidden = o.hiddenQty;
        }
    }

    private static final class SymbolBook {
        final String name;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, LinkedHashMap<Long, Order>> buyStops = new TreeMap<>();
        final TreeMap<Long, LinkedHashMap<Long, Order>> sellStops = new TreeMap<>();

        long tradeCount;
        long totalVol;
        long totalNotional;
        boolean hasLastTrade;
        long lastTradePrice;
        int openCount;
        int stopCount;

        SymbolBook(String name) {
            this.name = name;
        }

        TreeMap<Long, PriceLevel> sideMap(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, LinkedHashMap<Long, Order>> stopMap(Side side) {
            return side == Side.BUY ? buyStops : sellStops;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.add(o);
            o.active = true;
            o.pendingStop = false;
            openCount++;
        }

        void removeResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            lvl.remove(o);
            if (lvl.isEmpty()) {
                map.remove(o.price);
            }
            o.active = false;
            openCount--;
        }

        void addStop(Order o) {
            TreeMap<Long, LinkedHashMap<Long, Order>> map = stopMap(o.side);
            LinkedHashMap<Long, Order> bucket = map.get(o.stopPrice);
            if (bucket == null) {
                bucket = new LinkedHashMap<>();
                map.put(o.stopPrice, bucket);
            }
            bucket.put(o.id, o);
            o.pendingStop = true;
            o.active = false;
            stopCount++;
        }

        void removeStop(Order o) {
            TreeMap<Long, LinkedHashMap<Long, Order>> map = stopMap(o.side);
            LinkedHashMap<Long, Order> bucket = map.get(o.stopPrice);
            bucket.remove(o.id);
            if (bucket.isEmpty()) {
                map.remove(o.stopPrice);
            }
            o.pendingStop = false;
            stopCount--;
        }
    }

    private long tradeSeq = 0;
    private long prioSeq = 0;
    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, SymbolBook> symbols = new HashMap<>();
    private final Map<Long, Order> allOrders = new HashMap<>();
    private final StringBuilder out = new StringBuilder();

    private Account getAccount(String name) {
        Account acc = accounts.get(name);
        if (acc == null) {
            acc = new Account(name);
            accounts.put(name, acc);
        }
        return acc;
    }

    private SymbolBook getSymbol(String name) {
        SymbolBook sym = symbols.get(name);
        if (sym == null) {
            sym = new SymbolBook(name);
            symbols.put(name, sym);
        }
        return sym;
    }

    private void emitLine(String s) {
        out.append(s).append('\n');
    }

    private void handleRisk(String[] tok) {
        Account acc = getAccount(tok[1]);
        acc.hasRiskLimit = true;
        acc.maxNotional = Long.parseLong(tok[2]);
    }

    private void handlePlace(String[] tok) {
        long id = Long.parseLong(tok[1]);
        Account acc = getAccount(tok[2]);
        SymbolBook sym = getSymbol(tok[3]);
        Side side = Side.valueOf(tok[4]);
        OrderType type = OrderType.valueOf(tok[5]);
        long price = Long.parseLong(tok[6]);
        long qty = Long.parseLong(tok[7]);
        long extra = Long.parseLong(tok[8]);
        Stp stp = Stp.valueOf(tok[9]);

        // Step A: Pre-trade risk check
        if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
            long orderNotional = qty * price;
            if (acc.wouldExceedRisk(orderNotional)) {
                out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
                return;
            }
        }

        // Step B: STOP_LIMIT submission
        if (type == OrderType.STOP_LIMIT) {
            Order o = new Order(id, acc, sym, side, type, price, qty, extra, stp);
            o.prio = ++prioSeq;
            o.origPrio = o.prio;
            acc.openNotional += qty * price;
            sym.addStop(o);
            allOrders.put(id, o);
            return;
        }

        // Step C: FOK atomicity check
        if (type == OrderType.FOK) {
            if (!canFillFok(sym, acc, side, price, qty, stp)) {
                out.append("REJECTED ").append(id).append(" FOK_UNFILLABLE\n");
                return;
            }
        }

        Order incoming = new Order(id, acc, sym, side, type, price, qty, extra, stp);
        incoming.prio = ++prioSeq;
        incoming.origPrio = incoming.prio;
        long[] matchRange = matchAndRest(incoming, qty, false);
        if (matchRange != null) {
            triggerCascade(sym, matchRange[0], matchRange[1]);
        }
    }

    private boolean canFillFok(SymbolBook sym, Account acc, Side side, long price, long qty, Stp stp) {
        TreeMap<Long, PriceLevel> opp = sym.sideMap(side == Side.BUY ? Side.SELL : Side.BUY);
        long rem = qty;

        for (Map.Entry<Long, PriceLevel> entry : opp.entrySet()) {
            long lvlPrice = entry.getKey();
            if (side == Side.BUY ? lvlPrice > price : lvlPrice < price) {
                break;
            }
            PriceLevel lvl = entry.getValue();
            ArrayDeque<SimEntry> q = new ArrayDeque<>(lvl.orders.size());
            for (Order o : lvl.orders.values()) {
                q.addLast(new SimEntry(o));
            }
            while (rem > 0 && !q.isEmpty()) {
                SimEntry se = q.pollFirst();
                if (se.account == acc && stp != Stp.NONE) {
                    if (stp == Stp.CANCEL_NEWEST) {
                        return false;
                    }
                    // CANCEL_OLDEST: skip resting order entirely
                    continue;
                }
                long fill = Math.min(rem, se.visible);
                rem -= fill;
                se.visible -= fill;
                if (rem == 0) {
                    return true;
                }
                if (se.visible == 0 && se.hidden > 0) {
                    long repl = Math.min(se.displayQty, se.hidden);
                    se.visible = repl;
                    se.hidden -= repl;
                    q.addLast(se);
                }
            }
        }
        return rem == 0;
    }

    /**
     * Runs Step D (matching) and Step E (post-match remainder handling).
     * Returns [minTradePrice, maxTradePrice] if at least one trade executed, or null otherwise.
     */
    private long[] matchAndRest(Order incoming, long startQty, boolean alreadyInOpenNotional) {
        SymbolBook sym = incoming.symbol;
        TreeMap<Long, PriceLevel> opp = sym.sideMap(incoming.side == Side.BUY ? Side.SELL : Side.BUY);

        long rem = startQty;
        boolean cancelledNewest = false;
        boolean anyTrade = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;

        while (rem > 0 && !opp.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestLvlEntry = opp.firstEntry();
            long bestPx = bestLvlEntry.getKey();
            if (incoming.type != OrderType.MARKET) {
                if (incoming.side == Side.BUY ? bestPx > incoming.price : bestPx < incoming.price) {
                    break;
                }
            }
            PriceLevel lvl = bestLvlEntry.getValue();
            Order resting = lvl.orders.firstEntry().getValue();

            // STP check
            if (incoming.account == resting.account && incoming.stp != Stp.NONE) {
                if (incoming.stp == Stp.CANCEL_NEWEST) {
                    if (alreadyInOpenNotional) {
                        incoming.account.openNotional -= rem * incoming.price;
                    }
                    out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                    rem = 0;
                    cancelledNewest = true;
                    break;
                } else {
                    // CANCEL_OLDEST
                    resting.account.openNotional -= resting.totalQty() * resting.price;
                    sym.removeResting(resting);
                    allOrders.remove(resting.id);
                    out.append("CANCELLED ").append(resting.id).append(" STP\n");
                    continue;
                }
            }

            // Fill execution
            long fillQty = Math.min(rem, resting.visibleQty);
            long execPrice = resting.price;
            tradeSeq++;

            long buyId = incoming.side == Side.BUY ? incoming.id : resting.id;
            long sellId = incoming.side == Side.SELL ? incoming.id : resting.id;
            out.append("TRADE ").append(tradeSeq).append(' ')
               .append(sym.name).append(' ')
               .append(buyId).append(' ')
               .append(sellId).append(' ')
               .append(execPrice).append(' ')
               .append(fillQty).append('\n');

            sym.tradeCount++;
            sym.totalVol += fillQty;
            sym.totalNotional += fillQty * execPrice;
            sym.hasLastTrade = true;
            sym.lastTradePrice = execPrice;

            anyTrade = true;
            if (execPrice < minPx) minPx = execPrice;
            if (execPrice > maxPx) maxPx = execPrice;

            rem -= fillQty;
            if (alreadyInOpenNotional) {
                incoming.account.openNotional -= fillQty * incoming.price;
            }

            resting.visibleQty -= fillQty;
            lvl.totalVisibleQty -= fillQty;
            resting.account.openNotional -= fillQty * resting.price;

            if (resting.visibleQty == 0) {
                lvl.orders.remove(resting.prio);
                if (resting.hiddenQty > 0) {
                    long repl = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = repl;
                    resting.hiddenQty -= repl;
                    resting.prio = ++prioSeq;
                    lvl.orders.put(resting.prio, resting);
                    lvl.totalVisibleQty += repl;
                } else {
                    if (lvl.isEmpty()) {
                        opp.remove(bestPx);
                    }
                    resting.active = false;
                    allOrders.remove(resting.id);
                    sym.openCount--;
                }
            }
        }

        // Step E: Post-match remainder handling
        if (rem > 0 && !cancelledNewest) {
            if (incoming.type == OrderType.LIMIT || incoming.type == OrderType.STOP_LIMIT) {
                incoming.visibleQty = rem;
                incoming.hiddenQty = 0;
                if (!alreadyInOpenNotional) {
                    incoming.account.openNotional += rem * incoming.price;
                }
                sym.addResting(incoming);
                allOrders.put(incoming.id, incoming);
            } else if (incoming.type == OrderType.ICEBERG) {
                long vis = Math.min(incoming.displayQty, rem);
                incoming.visibleQty = vis;
                incoming.hiddenQty = rem - vis;
                if (!alreadyInOpenNotional) {
                    incoming.account.openNotional += rem * incoming.price;
                }
                sym.addResting(incoming);
                allOrders.put(incoming.id, incoming);
            } else if (incoming.type == OrderType.IOC) {
                out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
            } else if (incoming.type == OrderType.MARKET) {
                out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
            }
        }

        return anyTrade ? new long[]{minPx, maxPx} : null;
    }

    private void enqueueTriggeredStops(SymbolBook sym, long minPx, long maxPx, ArrayDeque<Order> queue) {
        List<Order> triggered = new ArrayList<>();

        // BUY stop triggers iff stop_price <= maxPx
        List<Long> buyKeys = new ArrayList<>(sym.buyStops.headMap(maxPx, true).keySet());
        for (Long k : buyKeys) {
            LinkedHashMap<Long, Order> bucket = sym.buyStops.remove(k);
            for (Order s : bucket.values()) {
                s.pendingStop = false;
                sym.stopCount--;
                allOrders.remove(s.id);
                triggered.add(s);
            }
        }

        // SELL stop triggers iff stop_price >= minPx
        List<Long> sellKeys = new ArrayList<>(sym.sellStops.tailMap(minPx, true).keySet());
        for (Long k : sellKeys) {
            LinkedHashMap<Long, Order> bucket = sym.sellStops.remove(k);
            for (Order s : bucket.values()) {
                s.pendingStop = false;
                sym.stopCount--;
                allOrders.remove(s.id);
                triggered.add(s);
            }
        }

        if (!triggered.isEmpty()) {
            triggered.sort(Comparator.comparingLong(o -> o.origPrio));
            for (Order s : triggered) {
                queue.addLast(s);
            }
        }
    }

    private void triggerCascade(SymbolBook sym, long minPx, long maxPx) {
        ArrayDeque<Order> queue = new ArrayDeque<>();
        enqueueTriggeredStops(sym, minPx, maxPx, queue);

        while (!queue.isEmpty()) {
            Order s = queue.pollFirst();
            out.append("TRIGGERED ").append(s.id).append('\n');
            s.type = OrderType.LIMIT;
            s.prio = ++prioSeq;
            long[] range = matchAndRest(s, s.totalQty(), true);
            if (range != null) {
                enqueueTriggeredStops(sym, range[0], range[1], queue);
            }
        }
    }

    private void handleCancel(String[] tok) {
        long id = Long.parseLong(tok[1]);
        Order o = allOrders.remove(id);
        if (o == null) {
            out.append("ERR ").append(id).append(" NOT_FOUND\n");
            return;
        }
        o.account.openNotional -= o.totalQty() * o.price;
        if (o.pendingStop) {
            o.symbol.removeStop(o);
        } else {
            o.symbol.removeResting(o);
        }
        out.append("CANCELLED ").append(id).append(" USER\n");
    }

    private void handleModify(String[] tok) {
        long id = Long.parseLong(tok[1]);
        long newPrice = Long.parseLong(tok[2]);
        long newQty = Long.parseLong(tok[3]);

        Order o = allOrders.get(id);
        if (o == null || !o.active || (o.type != OrderType.LIMIT && o.type != OrderType.ICEBERG)) {
            out.append("ERR ").append(id).append(" NOT_MODIFIABLE\n");
            return;
        }

        long oldTotalQty = o.totalQty();
        long oldNotional = oldTotalQty * o.price;
        long newNotional = newQty * newPrice;

        if (o.account.wouldExceedModifyRisk(oldNotional, newNotional)) {
            out.append("REJECTED ").append(id).append(" RISK_LIMIT\n");
            return;
        }

        out.append("MODIFIED ").append(id).append('\n');
        o.account.openNotional -= oldNotional;

        if (newPrice == o.price && newQty <= oldTotalQty) {
            // Case 1: Priority preserved
            PriceLevel lvl = o.symbol.sideMap(o.side).get(o.price);
            lvl.totalVisibleQty -= o.visibleQty;
            if (o.type == OrderType.LIMIT) {
                o.visibleQty = newQty;
                o.hiddenQty = 0;
            } else {
                o.visibleQty = Math.min(o.visibleQty, newQty);
                o.hiddenQty = newQty - o.visibleQty;
            }
            lvl.totalVisibleQty += o.visibleQty;
            o.account.openNotional += newNotional;
        } else {
            // Case 2: Priority reset & re-match
            o.symbol.removeResting(o);
            allOrders.remove(id);
            o.price = newPrice;
            o.prio = ++prioSeq;
            o.origPrio = o.prio;
            long[] range = matchAndRest(o, newQty, false);
            if (range != null) {
                triggerCascade(o.symbol, range[0], range[1]);
            }
        }
    }

    private void handleBook(String[] tok) {
        SymbolBook sym = symbols.get(tok[1]);
        long depth = Long.parseLong(tok[2]);

        out.append("BOOK ").append(tok[1]).append(" BIDS ");
        appendBookSide(sym == null ? null : sym.bids, depth);
        out.append(" ASKS ");
        appendBookSide(sym == null ? null : sym.asks, depth);
        out.append('\n');
    }

    private void appendBookSide(TreeMap<Long, PriceLevel> side, long depth) {
        if (side == null || side.isEmpty() || depth <= 0) {
            out.append("NONE");
            return;
        }
        long count = 0;
        for (Map.Entry<Long, PriceLevel> e : side.entrySet()) {
            if (count > 0) out.append(',');
            out.append(e.getKey()).append(':').append(e.getValue().totalVisibleQty);
            count++;
            if (count == depth) break;
        }
    }

    private void handleStats(String[] tok) {
        SymbolBook sym = symbols.get(tok[1]);
        out.append("STATS ").append(tok[1]);
        if (sym == null) {
            out.append(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0\n");
            return;
        }
        out.append(" TRADES ").append(sym.tradeCount)
           .append(" VOL ").append(sym.totalVol)
           .append(" NOTIONAL ").append(sym.totalNotional)
           .append(" LAST ").append(sym.hasLastTrade ? Long.toString(sym.lastTradePrice) : "NONE")
           .append(" OPEN ").append(sym.openCount)
           .append(" STOPS ").append(sym.stopCount)
           .append('\n');
    }

    private void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        String line;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equals("END")) break;
            String[] tok = line.split("\\s+");
            switch (tok[0]) {
                case "RISK":
                    handleRisk(tok);
                    break;
                case "PLACE":
                    handlePlace(tok);
                    break;
                case "CANCEL":
                    handleCancel(tok);
                    break;
                case "MODIFY":
                    handleModify(tok);
                    break;
                case "BOOK":
                    handleBook(tok);
                    break;
                case "STATS":
                    handleStats(tok);
                    break;
                case "END":
                    return;
                default:
                    throw new IllegalArgumentException("Unknown command: " + tok[0]);
            }
        }
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out));
        bw.write(out.toString());
        bw.flush();
    }

    public static void main(String[] args) throws IOException {
        new Solution().run();
    }
}
```

## Model: `gemini-hydrogen-low`

### Candidate Alpha
- **Black-Box Tests:** 11/12 passed
- **Total Time:** 3283.1 ms | **Stress Time:** 666.6 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 10/12 passed
- **Total Time:** 2026.8 ms | **Stress Time:** 416.6 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {

    private static final int TYPE_LIMIT = 0;
    private static final int TYPE_MARKET = 1;
    private static final int TYPE_IOC = 2;
    private static final int TYPE_FOK = 3;
    private static final int TYPE_ICEBERG = 4;
    private static final int TYPE_STOP_LIMIT = 5;

    private static final int STP_NONE = 0;
    private static final int STP_CANCEL_NEWEST = 1;
    private static final int STP_CANCEL_OLDEST = 2;

    static final class Account {
        long openNotional = 0L;
        boolean hasCap = false;
        long maxNotional = 0L;
    }

    static final class Order {
        final long orderId;
        final String account;
        final String symbol;
        final boolean isBuy;
        final int type;
        long price;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final int stp;
        long prio;
        boolean active;
        boolean isPendingStop;

        Order(long orderId, String account, String symbol, boolean isBuy, int type,
              long price, long visibleQty, long hiddenQty, long displayQty,
              long stopPrice, int stp, long prio) {
            this.orderId = orderId;
            this.account = account;
            this.symbol = symbol;
            this.isBuy = isBuy;
            this.type = type;
            this.price = price;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
            this.stopPrice = stopPrice;
            this.stp = stp;
            this.prio = prio;
        }

        long totalQty() {
            return visibleQty + hiddenQty;
        }
    }

    static final class PriceLevel {
        final ArrayDeque<Order> queue = new ArrayDeque<>();
        long totalVisibleQty = 0L;
    }

    static final class SymbolBook {
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final Map<Long, Order> pendingStops = new HashMap<>();
        long tradeCount = 0L;
        long totalVol = 0L;
        long totalNotional = 0L;
        long lastTradePrice = -1L;
        int openCount = 0;
    }

    private final Map<String, Account> accounts = new HashMap<>();
    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private final StringBuilder out = new StringBuilder();

    private long tradeSeq = 0L;
    private long prioSeq = 0L;

    private Account getAccount(String name) {
        return accounts.computeIfAbsent(name, k -> new Account());
    }

    private SymbolBook getBook(String symbol) {
        return books.computeIfAbsent(symbol, k -> new SymbolBook());
    }

    private static int parseType(String s) {
        switch (s) {
            case "LIMIT": return TYPE_LIMIT;
            case "MARKET": return TYPE_MARKET;
            case "IOC": return TYPE_IOC;
            case "FOK": return TYPE_FOK;
            case "ICEBERG": return TYPE_ICEBERG;
            case "STOP_LIMIT": return TYPE_STOP_LIMIT;
            default: throw new IllegalArgumentException("Unknown type: " + s);
        }
    }

    private static int parseStp(String s) {
        switch (s) {
            case "NONE": return STP_NONE;
            case "CANCEL_NEWEST": return STP_CANCEL_NEWEST;
            case "CANCEL_OLDEST": return STP_CANCEL_OLDEST;
            default: throw new IllegalArgumentException("Unknown stp: " + s);
        }
    }

    public static void main(String[] args) throws IOException {
        Solution engine = new Solution();
        engine.run();
    }

    private void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out));
        String line;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) {
                continue;
            }
            StringTokenizer st = new StringTokenizer(line);
            String cmd = st.nextToken();
            if (cmd.equals("END")) {
                break;
            }
            switch (cmd) {
                case "RISK":
                    handleRisk(st.nextToken(), Long.parseLong(st.nextToken()));
                    break;
                case "PLACE":
                    handlePlace(
                            Long.parseLong(st.nextToken()),
                            st.nextToken(),
                            st.nextToken(),
                            st.nextToken().equals("BUY"),
                            parseType(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            parseStp(st.nextToken())
                    );
                    break;
                case "CANCEL":
                    handleCancel(Long.parseLong(st.nextToken()));
                    break;
                case "MODIFY":
                    handleModify(
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken()),
                            Long.parseLong(st.nextToken())
                    );
                    break;
                case "BOOK":
                    handleBook(st.nextToken(), Integer.parseInt(st.nextToken()));
                    break;
                case "STATS":
                    handleStats(st.nextToken());
                    break;
                default:
                    throw new IllegalArgumentException("Unknown command: " + cmd);
            }
        }
        bw.write(out.toString());
        bw.flush();
    }

    private void handleRisk(String accountName, long maxNotional) {
        Account acc = getAccount(accountName);
        acc.hasCap = true;
        acc.maxNotional = maxNotional;
    }

    private void handlePlace(long orderId, String accountName, String symbol, boolean isBuy,
                             int type, long price, long qty, long extra, int stp) {
        Account acc = getAccount(accountName);
        if (type == TYPE_LIMIT || type == TYPE_ICEBERG || type == TYPE_STOP_LIMIT) {
            if (acc.hasCap && acc.openNotional + qty * price > acc.maxNotional) {
                out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                return;
            }
        }

        SymbolBook book = getBook(symbol);

        if (type == TYPE_STOP_LIMIT) {
            long prio = ++prioSeq;
            Order stopOrder = new Order(orderId, accountName, symbol, isBuy, TYPE_STOP_LIMIT,
                    price, qty, 0L, 0L, extra, stp, prio);
            stopOrder.isPendingStop = true;
            book.pendingStops.put(orderId, stopOrder);
            ordersById.put(orderId, stopOrder);
            acc.openNotional += qty * price;
            return;
        }

        if (type == TYPE_FOK) {
            if (!canFillFok(book, accountName, isBuy, price, qty, stp)) {
                out.append("REJECTED ").append(orderId).append(" FOK_UNFILLABLE\n");
                return;
            }
        }

        long prio = ++prioSeq;
        long displayQty = (type == TYPE_ICEBERG) ? extra : 0L;
        Order incoming = new Order(orderId, accountName, symbol, isBuy, type,
                price, qty, 0L, displayQty, 0L, stp, prio);

        long[] minMaxPx = matchOrder(book, incoming, false);
        if (minMaxPx != null) {
            triggerStops(book, minMaxPx[0], minMaxPx[1]);
        }
    }

    private boolean canFillFok(SymbolBook book, String accountName, boolean isBuy,
                               long price, long qty, int stp) {
        TreeMap<Long, PriceLevel> oppBook = isBuy ? book.asks : book.bids;
        long rem = qty;
        for (Map.Entry<Long, PriceLevel> entry : oppBook.entrySet()) {
            long levelPrice = entry.getKey();
            if (isBuy ? (levelPrice > price) : (levelPrice < price)) {
                break;
            }
            PriceLevel level = entry.getValue();
            for (Order resting : level.queue) {
                if (!resting.active) {
                    continue;
                }
                if (stp != STP_NONE && resting.account.equals(accountName)) {
                    if (stp == STP_CANCEL_NEWEST) {
                        return false;
                    }
                    // STP_CANCEL_OLDEST: resting order would be cancelled
                    continue;
                }
                long avail = resting.totalQty();
                if (avail >= rem) {
                    return true;
                }
                rem -= avail;
            }
        }
        return rem == 0L;
    }

    private long[] matchOrder(SymbolBook book, Order incoming, boolean alreadyInOpenNotional) {
        TreeMap<Long, PriceLevel> oppBook = incoming.isBuy ? book.asks : book.bids;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;
        boolean traded = false;
        boolean cancelledNewest = false;
        long rem = incoming.visibleQty;

        while (rem > 0L && !oppBook.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppBook.firstEntry();
            long bestPrice = bestEntry.getKey();
            if (incoming.type != TYPE_MARKET) {
                if (incoming.isBuy ? (bestPrice > incoming.price) : (bestPrice < incoming.price)) {
                    break;
                }
            }

            PriceLevel level = bestEntry.getValue();
            Order resting = level.queue.peekFirst();
            while (resting != null && !resting.active) {
                level.queue.pollFirst();
                resting = level.queue.peekFirst();
            }
            if (resting == null) {
                oppBook.remove(bestPrice);
                continue;
            }

            if (incoming.stp != STP_NONE && incoming.account.equals(resting.account)) {
                if (incoming.stp == STP_CANCEL_NEWEST) {
                    out.append("CANCELLED ").append(incoming.orderId).append(" STP\n");
                    if (alreadyInOpenNotional) {
                        getAccount(incoming.account).openNotional -= rem * incoming.price;
                    }
                    rem = 0L;
                    cancelledNewest = true;
                    break;
                } else {
                    // CANCEL_OLDEST
                    level.queue.pollFirst();
                    level.totalVisibleQty -= resting.visibleQty;
                    resting.active = false;
                    book.openCount--;
                    ordersById.remove(resting.orderId);
                    getAccount(resting.account).openNotional -= resting.totalQty() * resting.price;
                    out.append("CANCELLED ").append(resting.orderId).append(" STP\n");
                    if (level.totalVisibleQty == 0L) {
                        oppBook.remove(bestPrice);
                    }
                    continue;
                }
            }

            long fillQty = Math.min(rem, resting.visibleQty);
            long execPrice = resting.price;
            tradeSeq++;
            long buyId = incoming.isBuy ? incoming.orderId : resting.orderId;
            long sellId = incoming.isBuy ? resting.orderId : incoming.orderId;
            out.append("TRADE ").append(tradeSeq).append(' ')
               .append(incoming.symbol).append(' ')
               .append(buyId).append(' ')
               .append(sellId).append(' ')
               .append(execPrice).append(' ')
               .append(fillQty).append('\n');

            book.tradeCount++;
            book.totalVol += fillQty;
            book.totalNotional += fillQty * execPrice;
            book.lastTradePrice = execPrice;

            if (execPrice < minPx) minPx = execPrice;
            if (execPrice > maxPx) maxPx = execPrice;
            traded = true;

            rem -= fillQty;
            resting.visibleQty -= fillQty;
            level.totalVisibleQty -= fillQty;
            getAccount(resting.account).openNotional -= fillQty * resting.price;
            if (alreadyInOpenNotional) {
                getAccount(incoming.account).openNotional -= fillQty * incoming.price;
            }

            if (resting.visibleQty == 0L) {
                level.queue.pollFirst();
                if (resting.hiddenQty > 0L) {
                    long replenish = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = replenish;
                    resting.hiddenQty -= replenish;
                    resting.prio = ++prioSeq;
                    level.totalVisibleQty += replenish;
                    level.queue.addLast(resting);
                } else {
                    resting.active = false;
                    book.openCount--;
                    ordersById.remove(resting.orderId);
                    if (level.totalVisibleQty == 0L) {
                        oppBook.remove(bestPrice);
                    }
                }
            }
        }

        if (rem > 0L && !cancelledNewest) {
            if (incoming.type == TYPE_LIMIT) {
                incoming.visibleQty = rem;
                incoming.hiddenQty = 0L;
                restOrder(book, incoming);
                if (!alreadyInOpenNotional) {
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                }
            } else if (incoming.type == TYPE_ICEBERG) {
                long vis = Math.min(incoming.displayQty, rem);
                incoming.visibleQty = vis;
                incoming.hiddenQty = rem - vis;
                restOrder(book, incoming);
                if (!alreadyInOpenNotional) {
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                }
            } else if (incoming.type == TYPE_IOC) {
                out.append("CANCELLED ").append(incoming.orderId).append(" IOC\n");
            } else if (incoming.type == TYPE_MARKET) {
                out.append("CANCELLED ").append(incoming.orderId).append(" MARKET_UNFILLED\n");
            }
        }

        return traded ? new long[]{minPx, maxPx} : null;
    }

    private void restOrder(SymbolBook book, Order order) {
        TreeMap<Long, PriceLevel> sideBook = order.isBuy ? book.bids : book.asks;
        PriceLevel level = sideBook.computeIfAbsent(order.price, k -> new PriceLevel());
        order.active = true;
        level.queue.addLast(order);
        level.totalVisibleQty += order.visibleQty;
        book.openCount++;
        ordersById.put(order.orderId, order);
    }

    private void triggerStops(SymbolBook book, long initMinPx, long initMaxPx) {
        ArrayDeque<Order> activationQueue = new ArrayDeque<>();
        collectTriggeredStops(book, initMinPx, initMaxPx, activationQueue);

        while (!activationQueue.isEmpty()) {
            Order s = activationQueue.pollFirst();
            out.append("TRIGGERED ").append(s.orderId).append('\n');
            s.prio = ++prioSeq;
            Order limitOrder = new Order(s.orderId, s.account, s.symbol, s.isBuy, TYPE_LIMIT,
                    s.price, s.visibleQty, 0L, 0L, 0L, s.stp, s.prio);
            long[] minMaxPx = matchOrder(book, limitOrder, true);
            if (minMaxPx != null) {
                collectTriggeredStops(book, minMaxPx[0], minMaxPx[1], activationQueue);
            }
        }
    }

    private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx,
                                       ArrayDeque<Order> activationQueue) {
        if (book.pendingStops.isEmpty()) {
            return;
        }
        List<Order> triggered = new ArrayList<>();
        for (Order s : book.pendingStops.values()) {
            if (s.isBuy ? (s.stopPrice <= maxPx) : (s.stopPrice >= minPx)) {
                triggered.add(s);
            }
        }
        if (triggered.isEmpty()) {
            return;
        }
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        for (Order s : triggered) {
            s.isPendingStop = false;
            book.pendingStops.remove(s.orderId);
            ordersById.remove(s.orderId);
            activationQueue.addLast(s);
        }
    }

    private void handleCancel(long orderId) {
        Order order = ordersById.get(orderId);
        if (order == null) {
            out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
            return;
        }
        SymbolBook book = books.get(order.symbol);
        if (order.isPendingStop) {
            order.isPendingStop = false;
            book.pendingStops.remove(orderId);
            ordersById.remove(orderId);
            getAccount(order.account).openNotional -= order.totalQty() * order.price;
            out.append("CANCELLED ").append(orderId).append(" USER\n");
            return;
        }
        if (order.active) {
            removeRestingOrder(book, order);
            getAccount(order.account).openNotional -= order.totalQty() * order.price;
            out.append("CANCELLED ").append(orderId).append(" USER\n");
            return;
        }
        out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
    }

    private void removeRestingOrder(SymbolBook book, Order order) {
        order.active = false;
        book.openCount--;
        ordersById.remove(order.orderId);
        TreeMap<Long, PriceLevel> sideBook = order.isBuy ? book.bids : book.asks;
        PriceLevel level = sideBook.get(order.price);
        if (level != null) {
            level.totalVisibleQty -= order.visibleQty;
            if (level.totalVisibleQty == 0L) {
                sideBook.remove(order.price);
            }
        }
    }

    private void handleModify(long orderId, long newPrice, long newQty) {
        Order order = ordersById.get(orderId);
        if (order == null || !order.active || order.isPendingStop) {
            out.append("ERR ").append(orderId).append(" NOT_MODIFIABLE\n");
            return;
        }
        Account acc = getAccount(order.account);
        long oldTotalQty = order.totalQty();
        long oldPrice = order.price;
        if (acc.hasCap && acc.openNotional - oldTotalQty * oldPrice + newQty * newPrice > acc.maxNotional) {
            out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
            return;
        }

        out.append("MODIFIED ").append(orderId).append('\n');
        acc.openNotional -= oldTotalQty * oldPrice;
        SymbolBook book = books.get(order.symbol);

        if (newPrice == oldPrice && newQty <= oldTotalQty) {
            long newVis = (order.type == TYPE_LIMIT) ? newQty : Math.min(order.visibleQty, newQty);
            long newHid = newQty - newVis;
            TreeMap<Long, PriceLevel> sideBook = order.isBuy ? book.bids : book.asks;
            PriceLevel level = sideBook.get(oldPrice);
            level.totalVisibleQty += (newVis - order.visibleQty);
            order.visibleQty = newVis;
            order.hiddenQty = newHid;
            acc.openNotional += newQty * newPrice;
        } else {
            removeRestingOrder(book, order);
            order.price = newPrice;
            order.visibleQty = newQty;
            order.hiddenQty = 0L;
            order.prio = ++prioSeq;
            long[] minMaxPx = matchOrder(book, order, false);
            if (minMaxPx != null) {
                triggerStops(book, minMaxPx[0], minMaxPx[1]);
            }
        }
    }

    private void handleBook(String symbol, int depth) {
        SymbolBook book = books.get(symbol);
        out.append("BOOK ").append(symbol).append(" BIDS ");
        if (book == null || depth == 0 || book.bids.isEmpty()) {
            out.append("NONE");
        } else {
            appendBookSide(book.bids, depth);
        }
        out.append(" ASKS ");
        if (book == null || depth == 0 || book.asks.isEmpty()) {
            out.append("NONE");
        } else {
            appendBookSide(book.asks, depth);
        }
        out.append('\n');
    }

    private void appendBookSide(TreeMap<Long, PriceLevel> sideBook, int depth) {
        int count = 0;
        for (Map.Entry<Long, PriceLevel> entry : sideBook.entrySet()) {
            if (count > 0) {
                out.append(',');
            }
            out.append(entry.getKey()).append(':').append(entry.getValue().totalVisibleQty);
            count++;
            if (count >= depth) {
                break;
            }
        }
    }

    private void handleStats(String symbol) {
        SymbolBook book = books.get(symbol);
        if (book == null) {
            out.append("STATS ").append(symbol)
               .append(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0\n");
            return;
        }
        out.append("STATS ").append(symbol)
           .append(" TRADES ").append(book.tradeCount)
           .append(" VOL ").append(book.totalVol)
           .append(" NOTIONAL ").append(book.totalNotional)
           .append(" LAST ").append(book.lastTradePrice == -1L ? "NONE" : Long.toString(book.lastTradePrice))
           .append(" OPEN ").append(book.openCount)
           .append(" STOPS ").append(book.pendingStops.size())
           .append('\n');
    }
}
```

## Model: `gemini-hydrogen-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2510.0 ms | **Stress Time:** 607.0 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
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
     * Reads order-book commands from standard input until END or EOF and writes outputs to stdout.
     *
     * @param args command-line arguments (unused)
     * @throws IOException if reading from standard input fails
     */
    public static void main(String[] args) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        EventLog log = new EventLog(new StringBuilder(1 << 16));
        EngineState state = new EngineState(log);
        CommandProcessor processor = new CommandProcessor(state);
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if ("END".equals(trimmed)) {
                break;
            }
            processor.processLine(trimmed);
        }
        System.out.print(log.render());
    }
}

/** Order side. */
enum Side {
    BUY, SELL
}

/** Supported order types. */
enum OrderType {
    LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT
}

/** Self-trade prevention mode. */
enum StpMode {
    NONE, CANCEL_NEWEST, CANCEL_OLDEST
}

/** Immutable specification of a submitted order. */
record OrderSpec(
        long id,
        String account,
        String symbol,
        Side side,
        OrderType type,
        StpMode stp,
        long extra) {
}

/** Incoming order pricing and reservation context for matching. */
record MatchRequest(OrderSpec spec, long price, long qty, boolean preReserved) {
}

/** Simulated iceberg slice used during non-mutating FOK fillability checks. */
record SimSlice(String account, long visible, long hidden, long display) {
}

/** Buffered formatter for all clearing engine stdout events. */
final class EventLog {
    private final StringBuilder out;

    /** Creates an event log backed by the given buffer. */
    EventLog(StringBuilder out) {
        this.out = out;
    }

    /** Appends a TRADE event line. */
    void trade(long seq, String symbol, long buyId, long sellId, long execPrice, long fillQty) {
        out.append("TRADE ").append(seq).append(' ').append(symbol).append(' ')
                .append(buyId).append(' ').append(sellId).append(' ')
                .append(execPrice).append(' ').append(fillQty).append('\n');
    }

    /** Appends a simple two-token order event such as TRIGGERED or MODIFIED. */
    void orderEvent(String event, long orderId) {
        out.append(event).append(' ').append(orderId).append('\n');
    }

    /** Appends a three-token order event with a reason or error code. */
    void orderReason(String event, long orderId, String reason) {
        out.append(event).append(' ').append(orderId).append(' ').append(reason).append('\n');
    }

    /** Appends a BOOK snapshot line. */
    void book(String symbol, String bids, String asks) {
        out.append("BOOK ").append(symbol)
                .append(" BIDS ").append(bids)
                .append(" ASKS ").append(asks).append('\n');
    }

    /** Appends a STATS summary line. */
    void stats(String symbol, SymbolStats s, int open, int stops) {
        out.append("STATS ").append(symbol)
                .append(" TRADES ").append(s.tradeCount)
                .append(" VOL ").append(s.totalVol)
                .append(" NOTIONAL ").append(s.totalNotional)
                .append(" LAST ").append(s.lastPriceText())
                .append(" OPEN ").append(open)
                .append(" STOPS ").append(stops).append('\n');
    }

    /** Returns the full accumulated output text. */
    String render() {
        return out.toString();
    }
}

/** Monotonic global sequence generator for priorities and trade IDs. */
final class SequenceGen {
    private long nextPrio = 1L;
    private long nextTradeSeq = 1L;

    /** Allocates the next global monotonic priority sequence number. */
    long nextPrio() {
        return nextPrio++;
    }

    /** Allocates the next global monotonic trade sequence number. */
    long nextTradeSeq() {
        return nextTradeSeq++;
    }
}

/** Price range of trades executed during a single matching pass. */
final class TradeRange {
    long minPrice = Long.MAX_VALUE;
    long maxPrice = Long.MIN_VALUE;
    boolean anyTrade = false;

    /** Records an executed trade price into this range. */
    void record(long price) {
        anyTrade = true;
        if (price < minPrice) {
            minPrice = price;
        }
        if (price > maxPrice) {
            maxPrice = price;
        }
    }
}

/** Mutable state of a resting or pending order. */
final class Order {
    final OrderSpec spec;
    long price;
    long visibleQty;
    long hiddenQty;
    long prio;
    boolean active;

    /** Creates an active order with initial price, visible/hidden quantities, and priority. */
    Order(OrderSpec spec, long price, long visibleQty, long hiddenQty, long prio) {
        this.spec = spec;
        this.price = price;
        this.visibleQty = visibleQty;
        this.hiddenQty = hiddenQty;
        this.prio = prio;
        this.active = true;
    }

    /** Returns total remaining quantity (visible plus hidden reserve). */
    long totalQty() {
        return visibleQty + hiddenQty;
    }
}

/** Single price level holding orders in FIFO time-priority order. */
final class PriceLevel {
    final long price;
    long totalVisibleQty;
    final LinkedHashMap<Long, Order> orders = new LinkedHashMap<>();

    /** Creates an empty price level for the given limit price. */
    PriceLevel(long price) {
        this.price = price;
    }

    /** Appends an order to the tail of this price level. */
    void addOrder(Order order) {
        orders.put(order.spec.id(), order);
        totalVisibleQty += order.visibleQty;
    }

    /** Removes an order from this price level and updates visible volume. */
    void removeOrder(Order order) {
        Order removed = orders.remove(order.spec.id());
        if (removed != null) {
            totalVisibleQty -= removed.visibleQty;
        }
    }

    /** Adjusts the visible quantity of an existing order in this level. */
    void adjustVisible(Order order, long newVisible) {
        totalVisibleQty += (newVisible - order.visibleQty);
        order.visibleQty = newVisible;
    }

    /** Returns the highest-priority (oldest) order at this price level. */
    Order firstOrder() {
        return orders.values().iterator().next();
    }

    /** Returns true if no orders remain at this price level. */
    boolean isEmpty() {
        return orders.isEmpty();
    }
}

/** One side (bids or asks) of a symbol's limit book and pending stop orders. */
final class SideBook {
    final boolean isBid;
    final TreeMap<Long, PriceLevel> levels;
    final TreeMap<Long, LinkedHashMap<Long, Order>> stops = new TreeMap<>();

    /** Creates a side book ordered descending for bids or ascending for asks. */
    SideBook(boolean isBid) {
        this.isBid = isBid;
        this.levels = isBid ? new TreeMap<>(Comparator.reverseOrder()) : new TreeMap<>();
    }

    /** Returns the best price level, or null if empty. */
    PriceLevel bestLevel() {
        Map.Entry<Long, PriceLevel> entry = levels.firstEntry();
        return entry == null ? null : entry.getValue();
    }

    /** Adds a resting order to its limit price level. */
    void addResting(Order order) {
        PriceLevel level = levels.computeIfAbsent(order.price, PriceLevel::new);
        level.addOrder(order);
    }

    /** Removes a resting order from its limit price level, pruning empty levels. */
    void removeResting(Order order) {
        PriceLevel level = levels.get(order.price);
        if (level == null) {
            return;
        }
        level.removeOrder(order);
        if (level.isEmpty()) {
            levels.remove(order.price);
        }
    }

    /** Registers a pending stop order at its stop trigger price. */
    void addStop(Order order) {
        stops.computeIfAbsent(order.spec.extra(), k -> new LinkedHashMap<>())
                .put(order.spec.id(), order);
    }

    /** Removes a pending stop order from its stop trigger bucket. */
    void removeStop(Order order) {
        LinkedHashMap<Long, Order> bucket = stops.get(order.spec.extra());
        if (bucket == null) {
            return;
        }
        bucket.remove(order.spec.id());
        if (bucket.isEmpty()) {
            stops.remove(order.spec.extra());
        }
    }

    /** Drains all pending stops triggered by the given trade price range, sorted by prio. */
    List<Order> drainTriggeredStops(TradeRange range) {
        NavigableMap<Long, LinkedHashMap<Long, Order>> sub = isBid
                ? stops.headMap(range.maxPrice, true)
                : stops.tailMap(range.minPrice, true);
        if (sub.isEmpty()) {
            return List.of();
        }
        List<Order> triggered = new ArrayList<>();
        Iterator<Map.Entry<Long, LinkedHashMap<Long, Order>>> it = sub.entrySet().iterator();
        while (it.hasNext()) {
            triggered.addAll(it.next().getValue().values());
            it.remove();
        }
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        return triggered;
    }

    /** Formats up to depth visible price levels for BOOK output. */
    String formatDepth(int depth) {
        if (depth <= 0 || levels.isEmpty()) {
            return "NONE";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (PriceLevel level : levels.values()) {
            if (level.totalVisibleQty <= 0) {
                continue;
            }
            if (count > 0) {
                sb.append(',');
            }
            sb.append(level.price).append(':').append(level.totalVisibleQty);
            count++;
            if (count == depth) {
                break;
            }
        }
        return count == 0 ? "NONE" : sb.toString();
    }
}

/** Per-symbol trade statistics. */
final class SymbolStats {
    long tradeCount;
    long totalVol;
    long totalNotional;
    Long lastPrice;

    /** Updates cumulative statistics for an executed trade. */
    void recordTrade(long execPrice, long fillQty) {
        tradeCount++;
        totalVol += fillQty;
        totalNotional += fillQty * execPrice;
        lastPrice = execPrice;
    }

    /** Returns the formatted last trade price or NONE. */
    String lastPriceText() {
        return lastPrice == null ? "NONE" : Long.toString(lastPrice);
    }
}

/** Complete order book and statistics for a single trading symbol. */
final class SymbolBook {
    final String symbol;
    final SideBook bids = new SideBook(true);
    final SideBook asks = new SideBook(false);
    final SymbolStats stats = new SymbolStats();

    /** Creates an empty book for the given symbol. */
    SymbolBook(String symbol) {
        this.symbol = symbol;
    }

    /** Returns the book side matching the given order side. */
    SideBook side(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns the opposite book side for matching against the given side. */
    SideBook opposite(Side side) {
        return side == Side.BUY ? asks : bids;
    }

    /** Counts total active resting orders across both sides. */
    int openCount() {
        return countOrders(bids) + countOrders(asks);
    }

    /** Counts total pending stop orders across both sides. */
    int stopCount() {
        return countStops(bids) + countStops(asks);
    }

    private static int countOrders(SideBook book) {
        int total = 0;
        for (PriceLevel level : book.levels.values()) {
            total += level.orders.size();
        }
        return total;
    }

    private static int countStops(SideBook book) {
        int total = 0;
        for (LinkedHashMap<Long, Order> bucket : book.stops.values()) {
            total += bucket.size();
        }
        return total;
    }
}

/** Pre-trade open-notional risk tracker across all accounts. */
final class AccountRisk {
    private final Map<String, Long> limits = new HashMap<>();
    private final Map<String, Long> openNotionals = new HashMap<>();

    /** Sets or updates the maximum open-notional limit for an account. */
    void setLimit(String account, long maxNotional) {
        limits.put(account, maxNotional);
    }

    /** Returns true if adding deltaNotional stays within the account's limit. */
    boolean canAdd(String account, long deltaNotional) {
        return canReplace(account, 0L, deltaNotional);
    }

    /** Returns true if replacing oldNotional with newNotional stays within the account's limit. */
    boolean canReplace(String account, long oldNotional, long newNotional) {
        Long limit = limits.get(account);
        if (limit == null) {
            return true;
        }
        long afterRelease = openNotionals.getOrDefault(account, 0L) - oldNotional;
        return afterRelease <= limit && newNotional <= limit - afterRelease;
    }

    /** Adds notional exposure to an account. */
    void add(String account, long notional) {
        if (notional > 0) {
            openNotionals.merge(account, notional, Long::sum);
        }
    }

    /** Releases notional exposure from an account. */
    void release(String account, long notional) {
        if (notional > 0) {
            openNotionals.merge(account, -notional, Long::sum);
        }
    }
}

/** Shared mutable engine state passed across matching, stop cascade, and command handlers. */
final class EngineState {
    final AccountRisk risk = new AccountRisk();
    final Map<String, SymbolBook> books = new HashMap<>();
    final Map<Long, Order> restingOrders = new HashMap<>();
    final Map<Long, Order> pendingStops = new HashMap<>();
    final SequenceGen seq = new SequenceGen();
    final EventLog log;

    /** Creates engine state writing formatted events to the given event log. */
    EngineState(EventLog log) {
        this.log = log;
    }

    /** Returns or creates the symbol book for the given symbol. */
    SymbolBook bookFor(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    /** Registers an active resting order on its symbol book and risk ledger. */
    void addRestingOrder(Order order, boolean addRisk) {
        bookFor(order.spec.symbol()).side(order.spec.side()).addResting(order);
        restingOrders.put(order.spec.id(), order);
        if (addRisk) {
            risk.add(order.spec.account(), order.totalQty() * order.price);
        }
    }

    /** Registers a pending stop order on its symbol book and risk ledger. */
    void addPendingStop(Order stop) {
        bookFor(stop.spec.symbol()).side(stop.spec.side()).addStop(stop);
        pendingStops.put(stop.spec.id(), stop);
        risk.add(stop.spec.account(), stop.totalQty() * stop.price);
    }
}

/** Non-mutating FOK fillability simulator. */
final class FokChecker {
    private final EngineState state;

    /** Creates a FOK checker bound to the engine state. */
    FokChecker(EngineState state) {
        this.state = state;
    }

    /** Returns true if an incoming FOK order can be completely filled without mutating state. */
    boolean canFill(OrderSpec spec, long price, long qty) {
        SymbolBook book = state.books.get(spec.symbol());
        if (book == null) {
            return false;
        }
        SideBook opposite = book.opposite(spec.side());
        long rem = qty;
        for (PriceLevel level : opposite.levels.values()) {
            if (!OrderMatcher.priceCrosses(spec.side(), OrderType.FOK, price, level.price)) {
                break;
            }
            rem = simulateLevel(level, spec, rem);
            if (rem <= 0) {
                return rem == 0;
            }
        }
        return false;
    }

    private long simulateLevel(PriceLevel level, OrderSpec spec, long rem) {
        Deque<SimSlice> replenished = new ArrayDeque<>();
        for (Order resting : level.orders.values()) {
            SimSlice slice = new SimSlice(
                    resting.spec.account(), resting.visibleQty, resting.hiddenQty, resting.spec.extra());
            rem = simulateSlice(slice, spec, rem, replenished);
            if (rem <= 0) {
                return rem;
            }
        }
        while (!replenished.isEmpty()) {
            rem = simulateSlice(replenished.pollFirst(), spec, rem, replenished);
            if (rem <= 0) {
                return rem;
            }
        }
        return rem;
    }

    private long simulateSlice(
            SimSlice slice,
            OrderSpec incoming,
            long rem,
            Deque<SimSlice> replenished) {
        if (incoming.account().equals(slice.account()) && incoming.stp() != StpMode.NONE) {
            return incoming.stp() == StpMode.CANCEL_NEWEST ? -1L : rem;
        }
        long fill = Math.min(rem, slice.visible());
        long nextRem = rem - fill;
        if (nextRem > 0 && slice.visible() - fill == 0 && slice.hidden() > 0) {
            long nextVis = Math.min(slice.display(), slice.hidden());
            replenished.addLast(new SimSlice(
                    slice.account(), nextVis, slice.hidden() - nextVis, slice.display()));
        }
        return nextRem;
    }
}

/** Core price-time priority matcher, STP handler, and remainder processor. */
final class OrderMatcher {
    private final EngineState state;

    /** Creates an order matcher operating on the shared engine state. */
    OrderMatcher(EngineState state) {
        this.state = state;
    }

    /** Returns true if an incoming price crosses a resting opposite price. */
    static boolean priceCrosses(Side side, OrderType type, long incomingPrice, long restingPrice) {
        if (type == OrderType.MARKET) {
            return true;
        }
        return side == Side.BUY ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
    }

    /** Executes aggressive matching and remainder handling for an accepted order. */
    TradeRange execute(MatchRequest req) {
        SymbolBook book = state.bookFor(req.spec().symbol());
        SideBook opposite = book.opposite(req.spec().side());
        TradeRange range = new TradeRange();
        long rem = req.qty();

        while (rem > 0) {
            PriceLevel best = opposite.bestLevel();
            if (best == null || !priceCrosses(req.spec().side(), req.spec().type(), req.price(), best.price)) {
                break;
            }
            long nextRem = matchAgainstBest(book, opposite, best.firstOrder(), req, rem, range);
            if (nextRem < 0) {
                return range;
            }
            rem = nextRem;
        }

        if (rem > 0) {
            handleRemainder(req, rem);
        }
        return range;
    }

    private long matchAgainstBest(
            SymbolBook book,
            SideBook opposite,
            Order resting,
            MatchRequest req,
            long rem,
            TradeRange range) {
        if (isSelfTrade(req.spec(), resting)) {
            if (req.spec().stp() == StpMode.CANCEL_NEWEST) {
                handleCancelNewest(req, rem);
                return -1L;
            }
            cancelRestingStp(opposite, resting);
            return rem;
        }
        long fill = Math.min(rem, resting.visibleQty);
        applyFill(book, req, resting, fill);
        range.record(resting.price);
        handleRestingPostFill(opposite, resting);
        return rem - fill;
    }

    private static boolean isSelfTrade(OrderSpec incoming, Order resting) {
        return incoming.account().equals(resting.spec.account()) && incoming.stp() != StpMode.NONE;
    }

    private void handleCancelNewest(MatchRequest req, long rem) {
        if (req.preReserved()) {
            state.risk.release(req.spec().account(), rem * req.price());
        }
        state.log.orderReason("CANCELLED", req.spec().id(), "STP");
    }

    private void cancelRestingStp(SideBook opposite, Order resting) {
        opposite.removeResting(resting);
        state.restingOrders.remove(resting.spec.id());
        resting.active = false;
        state.risk.release(resting.spec.account(), resting.totalQty() * resting.price);
        state.log.orderReason("CANCELLED", resting.spec.id(), "STP");
    }

    private void applyFill(SymbolBook book, MatchRequest req, Order resting, long fill) {
        OrderSpec incoming = req.spec();
        long seq = state.seq.nextTradeSeq();
        long buyId = incoming.side() == Side.BUY ? incoming.id() : resting.spec.id();
        long sellId = incoming.side() == Side.SELL ? incoming.id() : resting.spec.id();
        long execPrice = resting.price;

        state.log.trade(seq, book.symbol, buyId, sellId, execPrice, fill);
        book.stats.recordTrade(execPrice, fill);
        state.risk.release(resting.spec.account(), fill * resting.price);
        if (req.preReserved()) {
            state.risk.release(incoming.account(), fill * req.price());
        }
        PriceLevel level = book.opposite(incoming.side()).levels.get(execPrice);
        if (level != null) {
            level.adjustVisible(resting, resting.visibleQty - fill);
        }
    }

    private void handleRestingPostFill(SideBook opposite, Order resting) {
        if (resting.visibleQty > 0) {
            return;
        }
        opposite.removeResting(resting);
        if (resting.hiddenQty > 0) {
            long nextVis = Math.min(resting.spec.extra(), resting.hiddenQty);
            resting.visibleQty = nextVis;
            resting.hiddenQty -= nextVis;
            resting.prio = state.seq.nextPrio();
            opposite.addResting(resting);
        } else {
            state.restingOrders.remove(resting.spec.id());
            resting.active = false;
        }
    }

    private void handleRemainder(MatchRequest req, long rem) {
        OrderSpec spec = req.spec();
        if (spec.type() == OrderType.IOC) {
            state.log.orderReason("CANCELLED", spec.id(), "IOC");
            return;
        }
        if (spec.type() == OrderType.MARKET) {
            state.log.orderReason("CANCELLED", spec.id(), "MARKET_UNFILLED");
            return;
        }
        long vis = spec.type() == OrderType.ICEBERG ? Math.min(spec.extra(), rem) : rem;
        Order resting = new Order(spec, req.price(), vis, rem - vis, state.seq.nextPrio());
        state.addRestingOrder(resting, !req.preReserved());
    }
}

/** Breadth-first STOP_LIMIT trigger cascade processor. */
final class StopActivator {
    private final EngineState state;
    private final OrderMatcher matcher;

    /** Creates a stop activator using the given state and matcher. */
    StopActivator(EngineState state, OrderMatcher matcher) {
        this.state = state;
        this.matcher = matcher;
    }

    /** Triggers all pending stops on the symbol in BFS order starting from initialRange. */
    void cascade(String symbol, TradeRange initialRange) {
        if (!initialRange.anyTrade) {
            return;
        }
        SymbolBook book = state.books.get(symbol);
        if (book == null) {
            return;
        }
        Deque<Order> queue = new ArrayDeque<>();
        enqueueTriggered(book, initialRange, queue);
        while (!queue.isEmpty()) {
            Order stop = queue.pollFirst();
            state.pendingStops.remove(stop.spec.id());
            stop.active = false;
            state.log.orderEvent("TRIGGERED", stop.spec.id());
            state.seq.nextPrio();
            OrderSpec limitSpec = new OrderSpec(
                    stop.spec.id(), stop.spec.account(), stop.spec.symbol(),
                    stop.spec.side(), OrderType.LIMIT, stop.spec.stp(), 0L);
            TradeRange nextRange = matcher.execute(
                    new MatchRequest(limitSpec, stop.price, stop.totalQty(), true));
            if (nextRange.anyTrade) {
                enqueueTriggered(book, nextRange, queue);
            }
        }
    }

    private void enqueueTriggered(SymbolBook book, TradeRange range, Deque<Order> queue) {
        List<Order> triggered = new ArrayList<>();
        triggered.addAll(book.bids.drainTriggeredStops(range));
        triggered.addAll(book.asks.drainTriggeredStops(range));
        triggered.sort(Comparator.comparingLong(o -> o.prio));
        queue.addAll(triggered);
    }
}

/** Handles mutating order lifecycle commands: PLACE, CANCEL, and MODIFY. */
final class OrderCommandHandler {
    private final EngineState state;
    private final FokChecker fokChecker;
    private final OrderMatcher matcher;
    private final StopActivator stopActivator;

    /** Creates an order command handler wired to the engine state. */
    OrderCommandHandler(EngineState state) {
        this.state = state;
        this.fokChecker = new FokChecker(state);
        this.matcher = new OrderMatcher(state);
        this.stopActivator = new StopActivator(state, matcher);
    }

    /** Handles a PLACE command. */
    void handlePlace(String[] t) {
        OrderSpec spec = new OrderSpec(
                Long.parseLong(t[1]), t[2], t[3],
                Side.valueOf(t[4]), OrderType.valueOf(t[5]),
                StpMode.valueOf(t[9]), Long.parseLong(t[8]));
        long price = Long.parseLong(t[6]);
        long qty = Long.parseLong(t[7]);

        if (requiresRiskCheck(spec.type()) && !state.risk.canAdd(spec.account(), qty * price)) {
            state.log.orderReason("REJECTED", spec.id(), "RISK_LIMIT");
            return;
        }
        if (spec.type() == OrderType.STOP_LIMIT) {
            submitStopLimit(spec, price, qty);
            return;
        }
        if (spec.type() == OrderType.FOK && !fokChecker.canFill(spec, price, qty)) {
            state.log.orderReason("REJECTED", spec.id(), "FOK_UNFILLABLE");
            return;
        }
        state.seq.nextPrio();
        TradeRange range = matcher.execute(new MatchRequest(spec, price, qty, false));
        stopActivator.cascade(spec.symbol(), range);
    }

    private static boolean requiresRiskCheck(OrderType type) {
        return type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT;
    }

    private void submitStopLimit(OrderSpec spec, long price, long qty) {
        Order stop = new Order(spec, price, qty, 0L, state.seq.nextPrio());
        state.addPendingStop(stop);
    }

    /** Handles a CANCEL command. */
    void handleCancel(String[] t) {
        long orderId = Long.parseLong(t[1]);
        if (cancelFromMap(state.restingOrders, orderId, false)
                || cancelFromMap(state.pendingStops, orderId, true)) {
            return;
        }
        state.log.orderReason("ERR", orderId, "NOT_FOUND");
    }

    private boolean cancelFromMap(Map<Long, Order> map, long orderId, boolean isStop) {
        Order order = map.remove(orderId);
        if (order == null) {
            return false;
        }
        SideBook sideBook = state.bookFor(order.spec.symbol()).side(order.spec.side());
        if (isStop) {
            sideBook.removeStop(order);
        } else {
            sideBook.removeResting(order);
        }
        order.active = false;
        state.risk.release(order.spec.account(), order.totalQty() * order.price);
        state.log.orderReason("CANCELLED", order.spec.id(), "USER");
        return true;
    }

    /** Handles a MODIFY command. */
    void handleModify(String[] t) {
        long orderId = Long.parseLong(t[1]);
        long newPrice = Long.parseLong(t[2]);
        long newQty = Long.parseLong(t[3]);
        Order order = state.restingOrders.get(orderId);
        if (order == null || !order.active) {
            state.log.orderReason("ERR", orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldQty = order.totalQty();
        long oldNotional = oldQty * order.price;
        long newNotional = newQty * newPrice;
        if (!state.risk.canReplace(order.spec.account(), oldNotional, newNotional)) {
            state.log.orderReason("REJECTED", orderId, "RISK_LIMIT");
            return;
        }
        state.log.orderEvent("MODIFIED", orderId);
        state.risk.release(order.spec.account(), oldNotional);
        if (newPrice == order.price && newQty <= oldQty) {
            modifyInPlace(order, newQty, newNotional);
        } else {
            modifyWithReset(order, newPrice, newQty);
        }
    }

    private void modifyInPlace(Order order, long newQty, long newNotional) {
        long newVis = order.spec.type() == OrderType.ICEBERG
                ? Math.min(order.visibleQty, newQty)
                : newQty;
        long newHid = newQty - newVis;
        SymbolBook book = state.bookFor(order.spec.symbol());
        PriceLevel level = book.side(order.spec.side()).levels.get(order.price);
        if (level != null) {
            level.adjustVisible(order, newVis);
        } else {
            order.visibleQty = newVis;
        }
        order.hiddenQty = newHid;
        state.risk.add(order.spec.account(), newNotional);
    }

    private void modifyWithReset(Order order, long newPrice, long newQty) {
        SymbolBook book = state.bookFor(order.spec.symbol());
        book.side(order.spec.side()).removeResting(order);
        state.restingOrders.remove(order.spec.id());
        order.active = false;
        state.seq.nextPrio();
        TradeRange range = matcher.execute(new MatchRequest(order.spec, newPrice, newQty, false));
        stopActivator.cascade(order.spec.symbol(), range);
    }
}

/** Handles RISK configuration and read-only BOOK/STATS queries. */
final class QueryCommandHandler {
    private final EngineState state;

    /** Creates a query/risk handler wired to the engine state. */
    QueryCommandHandler(EngineState state) {
        this.state = state;
    }

    /** Handles a RISK command. */
    void handleRisk(String[] t) {
        state.risk.setLimit(t[1], Long.parseLong(t[2]));
    }

    /** Handles a BOOK query command. */
    void handleBook(String[] t) {
        String symbol = t[1];
        int depth = Integer.parseInt(t[2]);
        SymbolBook book = state.books.get(symbol);
        String bids = book == null ? "NONE" : book.bids.formatDepth(depth);
        String asks = book == null ? "NONE" : book.asks.formatDepth(depth);
        state.log.book(symbol, bids, asks);
    }

    /** Handles a STATS query command. */
    void handleStats(String[] t) {
        String symbol = t[1];
        SymbolBook book = state.books.get(symbol);
        SymbolStats stats = book == null ? new SymbolStats() : book.stats;
        int open = book == null ? 0 : book.openCount();
        int stops = book == null ? 0 : book.stopCount();
        state.log.stats(symbol, stats, open, stops);
    }
}

/** Top-level command dispatcher. */
final class CommandProcessor {
    private final OrderCommandHandler orderHandler;
    private final QueryCommandHandler queryHandler;

    /** Creates a command processor wired to the given engine state. */
    CommandProcessor(EngineState state) {
        this.orderHandler = new OrderCommandHandler(state);
        this.queryHandler = new QueryCommandHandler(state);
    }

    /** Parses and executes a single trimmed non-empty command line. */
    void processLine(String line) {
        String[] tokens = line.split("\\s+");
        switch (tokens[0]) {
            case "RISK" -> queryHandler.handleRisk(tokens);
            case "PLACE" -> orderHandler.handlePlace(tokens);
            case "CANCEL" -> orderHandler.handleCancel(tokens);
            case "MODIFY" -> orderHandler.handleModify(tokens);
            case "BOOK" -> queryHandler.handleBook(tokens);
            case "STATS" -> queryHandler.handleStats(tokens);
            default -> throw new IllegalArgumentException("Unknown command: " + tokens[0]);
        }
    }
}
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2012.4 ms | **Stress Time:** 386.8 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {

    enum Side {
        BUY, SELL
    }

    enum OrderType {
        LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT
    }

    enum StpMode {
        NONE, CANCEL_NEWEST, CANCEL_OLDEST
    }

    static final class Account {
        final String name;
        boolean hasMaxNotional;
        long maxNotional;
        long openNotional;

        Account(String name) {
            this.name = name;
        }
    }

    static final class Order {
        final long id;
        final Account account;
        final SymbolBook symbol;
        final Side side;
        OrderType type;
        long price;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final StpMode stp;
        long prio;

        boolean activeResting;
        boolean pendingStop;
        PriceLevel level;
        Order prev;
        Order next;

        Order(long id, Account account, SymbolBook symbol, Side side, OrderType type,
              long price, long visibleQty, long hiddenQty, long displayQty,
              long stopPrice, StpMode stp, long prio) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
            this.stopPrice = stopPrice;
            this.stp = stp;
            this.prio = prio;
        }

        long totalQty() {
            return visibleQty + hiddenQty;
        }
    }

    static final class PriceLevel {
        final long price;
        long totalVisibleQty;
        Order head;
        Order tail;

        PriceLevel(long price) {
            this.price = price;
        }

        void addLast(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
            totalVisibleQty += o.visibleQty;
        }

        void remove(Order o) {
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            } else {
                tail = o.prev;
            }
            o.prev = null;
            o.next = null;
            o.level = null;
            totalVisibleQty -= o.visibleQty;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class StopBucket {
        Order head;
        Order tail;

        void addLast(Order o) {
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
        }

        void remove(Order o) {
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            } else {
                tail = o.prev;
            }
            o.prev = null;
            o.next = null;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class SymbolBook {
        final String name;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, StopBucket> buyStops = new TreeMap<>();
        final TreeMap<Long, StopBucket> sellStops = new TreeMap<>();

        long tradeCount;
        long totalVol;
        long totalNotional;
        boolean hasLastTrade;
        long lastTradePrice;
        long openRestingCount;
        long pendingStopCount;

        SymbolBook(String name) {
            this.name = name;
        }

        TreeMap<Long, PriceLevel> sideMap(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, PriceLevel> oppositeMap(Side side) {
            return side == Side.BUY ? asks : bids;
        }

        void addResting(Order o) {
            TreeMap<Long, PriceLevel> map = sideMap(o.side);
            PriceLevel lvl = map.get(o.price);
            if (lvl == null) {
                lvl = new PriceLevel(o.price);
                map.put(o.price, lvl);
            }
            lvl.addLast(o);
            o.activeResting = true;
            openRestingCount++;
        }

        void removeResting(Order o) {
            PriceLevel lvl = o.level;
            lvl.remove(o);
            if (lvl.isEmpty()) {
                sideMap(o.side).remove(lvl.price);
            }
            o.activeResting = false;
            openRestingCount--;
        }

        void addPendingStop(Order o) {
            TreeMap<Long, StopBucket> map = (o.side == Side.BUY) ? buyStops : sellStops;
            StopBucket bucket = map.get(o.stopPrice);
            if (bucket == null) {
                bucket = new StopBucket();
                map.put(o.stopPrice, bucket);
            }
            bucket.addLast(o);
            o.pendingStop = true;
            pendingStopCount++;
        }

        void removePendingStop(Order o) {
            TreeMap<Long, StopBucket> map = (o.side == Side.BUY) ? buyStops : sellStops;
            StopBucket bucket = map.get(o.stopPrice);
            bucket.remove(o);
            if (bucket.isEmpty()) {
                map.remove(o.stopPrice);
            }
            o.pendingStop = false;
            pendingStopCount--;
        }
    }

    static final class SimOrder {
        final Account account;
        long visible;
        long hidden;
        final long display;

        SimOrder(Order o) {
            this.account = o.account;
            this.visible = o.visibleQty;
            this.hidden = o.hiddenQty;
            this.display = o.displayQty;
        }
    }

    static final class Engine {
        long tradeSeq = 0;
        long prioSeq = 0;
        final Map<String, Account> accounts = new HashMap<>();
        final Map<String, SymbolBook> symbols = new HashMap<>();
        final Map<Long, Order> orders = new HashMap<>();
        final StringBuilder out = new StringBuilder(1 << 16);

        Account getOrCreateAccount(String name) {
            Account acc = accounts.get(name);
            if (acc == null) {
                acc = new Account(name);
                accounts.put(name, acc);
            }
            return acc;
        }

        SymbolBook getOrCreateSymbol(String name) {
            SymbolBook sym = symbols.get(name);
            if (sym == null) {
                sym = new SymbolBook(name);
                symbols.put(name, sym);
            }
            return sym;
        }

        boolean exceedsRisk(Account acc, long addNotional) {
            return acc.hasMaxNotional && acc.openNotional > acc.maxNotional - addNotional;
        }

        void handleRisk(String accountName, long maxNotional) {
            Account acc = getOrCreateAccount(accountName);
            acc.hasMaxNotional = true;
            acc.maxNotional = maxNotional;
        }

        void handlePlace(long orderId, String accountName, String symbolName, Side side,
                         OrderType type, long price, long qty, long extra, StpMode stp) {
            Account acc = getOrCreateAccount(accountName);
            SymbolBook sym = getOrCreateSymbol(symbolName);

            if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
                long orderNotional = qty * price;
                if (exceedsRisk(acc, orderNotional)) {
                    out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                    return;
                }
            }

            if (type == OrderType.STOP_LIMIT) {
                long prio = ++prioSeq;
                Order order = new Order(orderId, acc, sym, side, OrderType.STOP_LIMIT,
                        price, qty, 0L, 0L, extra, stp, prio);
                acc.openNotional += qty * price;
                sym.addPendingStop(order);
                orders.put(orderId, order);
                return;
            }

            if (type == OrderType.FOK) {
                if (!canFillFok(sym, acc, side, price, qty, stp)) {
                    out.append("REJECTED ").append(orderId).append(" FOK_UNFILLABLE\n");
                    return;
                }
            }

            long prio = ++prioSeq;
            long displayQty = (type == OrderType.ICEBERG) ? extra : 0L;
            Order incoming = new Order(orderId, acc, sym, side, type,
                    price, qty, 0L, displayQty, 0L, stp, prio);

            long[] tradeBounds = matchAndRest(incoming);
            if (tradeBounds != null) {
                runStopCascade(sym, tradeBounds[0], tradeBounds[1]);
            }
        }

        boolean canFillFok(SymbolBook sym, Account acc, Side side, long limitPrice, long qty, StpMode stp) {
            long rem = qty;
            TreeMap<Long, PriceLevel> opp = sym.oppositeMap(side);
            for (Map.Entry<Long, PriceLevel> entry : opp.entrySet()) {
                long levelPrice = entry.getKey();
                if (side == Side.BUY && levelPrice > limitPrice) {
                    break;
                }
                if (side == Side.SELL && levelPrice < limitPrice) {
                    break;
                }
                PriceLevel lvl = entry.getValue();
                if (stp == StpMode.NONE) {
                    for (Order o = lvl.head; o != null; o = o.next) {
                        rem -= o.totalQty();
                        if (rem <= 0) {
                            return true;
                        }
                    }
                } else if (stp == StpMode.CANCEL_OLDEST) {
                    for (Order o = lvl.head; o != null; o = o.next) {
                        if (o.account != acc) {
                            rem -= o.totalQty();
                            if (rem <= 0) {
                                return true;
                            }
                        }
                    }
                } else {
                    // CANCEL_NEWEST: exact FIFO + iceberg replenishment simulation
                    ArrayDeque<SimOrder> q = new ArrayDeque<>();
                    for (Order o = lvl.head; o != null; o = o.next) {
                        q.addLast(new SimOrder(o));
                    }
                    while (rem > 0 && !q.isEmpty()) {
                        SimOrder cur = q.pollFirst();
                        if (cur.account == acc) {
                            return false;
                        }
                        long fill = Math.min(rem, cur.visible);
                        rem -= fill;
                        cur.visible -= fill;
                        if (cur.visible == 0 && cur.hidden > 0) {
                            cur.visible = Math.min(cur.display, cur.hidden);
                            cur.hidden -= cur.visible;
                            q.addLast(cur);
                        }
                    }
                    if (rem <= 0) {
                        return true;
                    }
                }
            }
            return rem <= 0;
        }

        // Returns null if no trades executed; otherwise [minExecPrice, maxExecPrice].
        long[] matchAndRest(Order incoming) {
            SymbolBook sym = incoming.symbol;
            TreeMap<Long, PriceLevel> opp = sym.oppositeMap(incoming.side);

            long rem = incoming.visibleQty;
            boolean cancelledNewest = false;
            boolean anyTrade = false;
            long minPx = Long.MAX_VALUE;
            long maxPx = Long.MIN_VALUE;

            while (rem > 0 && !opp.isEmpty()) {
                Map.Entry<Long, PriceLevel> bestEntry = opp.firstEntry();
                long bestPrice = bestEntry.getKey();

                if (incoming.type != OrderType.MARKET) {
                    if (incoming.side == Side.BUY && bestPrice > incoming.price) {
                        break;
                    }
                    if (incoming.side == Side.SELL && bestPrice < incoming.price) {
                        break;
                    }
                }

                PriceLevel lvl = bestEntry.getValue();
                Order resting = lvl.head;

                if (incoming.account == resting.account && incoming.stp != StpMode.NONE) {
                    if (incoming.stp == StpMode.CANCEL_NEWEST) {
                        out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                        cancelledNewest = true;
                        rem = 0;
                        break;
                    } else {
                        // CANCEL_OLDEST
                        long released = resting.totalQty() * resting.price;
                        resting.account.openNotional -= released;
                        sym.removeResting(resting);
                        orders.remove(resting.id);
                        out.append("CANCELLED ").append(resting.id).append(" STP\n");
                        continue;
                    }
                }

                long fillQty = Math.min(rem, resting.visibleQty);
                long execPrice = resting.price;

                long seq = ++tradeSeq;
                long buyId = (incoming.side == Side.BUY) ? incoming.id : resting.id;
                long sellId = (incoming.side == Side.SELL) ? incoming.id : resting.id;

                out.append("TRADE ").append(seq).append(' ').append(sym.name)
                        .append(' ').append(buyId).append(' ').append(sellId)
                        .append(' ').append(execPrice).append(' ').append(fillQty).append('\n');

                sym.tradeCount++;
                sym.totalVol += fillQty;
                sym.totalNotional += fillQty * execPrice;
                sym.hasLastTrade = true;
                sym.lastTradePrice = execPrice;

                anyTrade = true;
                if (execPrice < minPx) minPx = execPrice;
                if (execPrice > maxPx) maxPx = execPrice;

                rem -= fillQty;
                resting.visibleQty -= fillQty;
                lvl.totalVisibleQty -= fillQty;
                resting.account.openNotional -= fillQty * resting.price;

                if (resting.visibleQty == 0) {
                    if (resting.hiddenQty > 0) {
                        // Replenish iceberg and move to back of FIFO queue at this price level
                        lvl.remove(resting);
                        long rep = Math.min(resting.displayQty, resting.hiddenQty);
                        resting.visibleQty = rep;
                        resting.hiddenQty -= rep;
                        resting.prio = ++prioSeq;
                        lvl.addLast(resting);
                    } else {
                        sym.removeResting(resting);
                        orders.remove(resting.id);
                    }
                }
            }

            if (rem > 0 && !cancelledNewest) {
                if (incoming.type == OrderType.LIMIT) {
                    incoming.visibleQty = rem;
                    incoming.hiddenQty = 0L;
                    incoming.account.openNotional += rem * incoming.price;
                    sym.addResting(incoming);
                    orders.put(incoming.id, incoming);
                } else if (incoming.type == OrderType.ICEBERG) {
                    long vis = Math.min(incoming.displayQty, rem);
                    incoming.visibleQty = vis;
                    incoming.hiddenQty = rem - vis;
                    incoming.account.openNotional += rem * incoming.price;
                    sym.addResting(incoming);
                    orders.put(incoming.id, incoming);
                } else if (incoming.type == OrderType.IOC) {
                    out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
                } else if (incoming.type == OrderType.MARKET) {
                    out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
                }
            }

            return anyTrade ? new long[]{minPx, maxPx} : null;
        }

        void collectTriggeredStops(SymbolBook sym, long minPx, long maxPx, ArrayDeque<Order> queue) {
            List<Order> triggered = new ArrayList<>();

            // BUY stops trigger iff stop_price <= maxPx
            if (!sym.buyStops.isEmpty()) {
                Iterator<Map.Entry<Long, StopBucket>> it = sym.buyStops.headMap(maxPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    StopBucket bucket = it.next().getValue();
                    Order cur = bucket.head;
                    while (cur != null) {
                        Order nxt = cur.next;
                        cur.prev = null;
                        cur.next = null;
                        cur.pendingStop = false;
                        sym.pendingStopCount--;
                        triggered.add(cur);
                        cur = nxt;
                    }
                    it.remove();
                }
            }

            // SELL stops trigger iff stop_price >= minPx
            if (!sym.sellStops.isEmpty()) {
                Iterator<Map.Entry<Long, StopBucket>> it = sym.sellStops.tailMap(minPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    StopBucket bucket = it.next().getValue();
                    Order cur = bucket.head;
                    while (cur != null) {
                        Order nxt = cur.next;
                        cur.prev = null;
                        cur.next = null;
                        cur.pendingStop = false;
                        sym.pendingStopCount--;
                        triggered.add(cur);
                        cur = nxt;
                    }
                    it.remove();
                }
            }

            if (!triggered.isEmpty()) {
                triggered.sort(Comparator.comparingLong(o -> o.prio));
                for (Order s : triggered) {
                    queue.addLast(s);
                }
            }
        }

        void runStopCascade(SymbolBook sym, long initialMinPx, long initialMaxPx) {
            ArrayDeque<Order> queue = new ArrayDeque<>();
            collectTriggeredStops(sym, initialMinPx, initialMaxPx, queue);

            while (!queue.isEmpty()) {
                Order s = queue.pollFirst();
                orders.remove(s.id);
                out.append("TRIGGERED ").append(s.id).append('\n');

                // Release pre-reserved notional and let matchAndRest account for any resting remainder
                s.account.openNotional -= s.visibleQty * s.price;
                s.type = OrderType.LIMIT;
                s.prio = ++prioSeq;

                long[] bounds = matchAndRest(s);
                if (bounds != null) {
                    collectTriggeredStops(sym, bounds[0], bounds[1], queue);
                }
            }
        }

        void handleCancel(long orderId) {
            Order o = orders.get(orderId);
            if (o == null) {
                out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
                return;
            }
            orders.remove(orderId);
            o.account.openNotional -= o.totalQty() * o.price;
            if (o.activeResting) {
                o.symbol.removeResting(o);
            } else if (o.pendingStop) {
                o.symbol.removePendingStop(o);
            }
            out.append("CANCELLED ").append(orderId).append(" USER\n");
        }

        void handleModify(long orderId, long newPrice, long newQty) {
            Order o = orders.get(orderId);
            if (o == null || !o.activeResting) {
                out.append("ERR ").append(orderId).append(" NOT_MODIFIABLE\n");
                return;
            }

            long oldTotalQty = o.totalQty();
            long oldNotional = oldTotalQty * o.price;
            long newNotional = newQty * newPrice;

            if (o.account.hasMaxNotional &&
                    (o.account.openNotional - oldNotional) > (o.account.maxNotional - newNotional)) {
                out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                return;
            }

            out.append("MODIFIED ").append(orderId).append('\n');
            o.account.openNotional -= oldNotional;

            if (newPrice == o.price && newQty <= oldTotalQty) {
                // Case 1: Priority Preserved
                long oldVisible = o.visibleQty;
                if (o.type == OrderType.LIMIT) {
                    o.visibleQty = newQty;
                    o.hiddenQty = 0L;
                } else {
                    long vis = Math.min(oldVisible, newQty);
                    o.visibleQty = vis;
                    o.hiddenQty = newQty - vis;
                }
                o.level.totalVisibleQty += (o.visibleQty - oldVisible);
                o.account.openNotional += newNotional;
            } else {
                // Case 2: Priority Reset & Re-Match
                SymbolBook sym = o.symbol;
                sym.removeResting(o);
                orders.remove(o.id);

                o.price = newPrice;
                o.visibleQty = newQty;
                o.hiddenQty = 0L;
                o.prio = ++prioSeq;

                long[] bounds = matchAndRest(o);
                if (bounds != null) {
                    runStopCascade(sym, bounds[0], bounds[1]);
                }
            }
        }

        void handleBook(String symbolName, long depth) {
            SymbolBook sym = getOrCreateSymbol(symbolName);
            out.append("BOOK ").append(symbolName).append(" BIDS ");
            appendBookSide(sym.bids, depth);
            out.append(" ASKS ");
            appendBookSide(sym.asks, depth);
            out.append('\n');
        }

        void appendBookSide(TreeMap<Long, PriceLevel> sideMap, long depth) {
            if (depth <= 0 || sideMap.isEmpty()) {
                out.append("NONE");
                return;
            }
            long count = 0;
            for (PriceLevel lvl : sideMap.values()) {
                if (count >= depth) {
                    break;
                }
                if (count > 0) {
                    out.append(',');
                }
                out.append(lvl.price).append(':').append(lvl.totalVisibleQty);
                count++;
            }
        }

        void handleStats(String symbolName) {
            SymbolBook sym = getOrCreateSymbol(symbolName);
            out.append("STATS ").append(symbolName)
                    .append(" TRADES ").append(sym.tradeCount)
                    .append(" VOL ").append(sym.totalVol)
                    .append(" NOTIONAL ").append(sym.totalNotional)
                    .append(" LAST ").append(sym.hasLastTrade ? Long.toString(sym.lastTradePrice) : "NONE")
                    .append(" OPEN ").append(sym.openRestingCount)
                    .append(" STOPS ").append(sym.pendingStopCount)
                    .append('\n');
        }
    }

    public static void main(String[] args) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));
        Engine engine = new Engine();

        String line;
        while ((line = br.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if ("END".equals(cmd)) {
                break;
            }
            switch (cmd) {
                case "RISK": {
                    String account = st.nextToken();
                    long maxNotional = Long.parseLong(st.nextToken());
                    engine.handleRisk(account, maxNotional);
                    break;
                }
                case "PLACE": {
                    long orderId = Long.parseLong(st.nextToken());
                    String account = st.nextToken();
                    String symbol = st.nextToken();
                    Side side = Side.valueOf(st.nextToken());
                    OrderType type = OrderType.valueOf(st.nextToken());
                    long price = Long.parseLong(st.nextToken());
                    long qty = Long.parseLong(st.nextToken());
                    long extra = Long.parseLong(st.nextToken());
                    StpMode stp = StpMode.valueOf(st.nextToken());
                    engine.handlePlace(orderId, account, symbol, side, type, price, qty, extra, stp);
                    break;
                }
                case "CANCEL": {
                    long orderId = Long.parseLong(st.nextToken());
                    engine.handleCancel(orderId);
                    break;
                }
                case "MODIFY": {
                    long orderId = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    engine.handleModify(orderId, newPrice, newQty);
                    break;
                }
                case "BOOK": {
                    String symbol = st.nextToken();
                    long depth = Long.parseLong(st.nextToken());
                    engine.handleBook(symbol, depth);
                    break;
                }
                case "STATS": {
                    String symbol = st.nextToken();
                    engine.handleStats(symbol);
                    break;
                }
                default:
                    throw new IllegalArgumentException("Unknown command: " + cmd);
            }
        }

        bw.write(engine.out.toString());
        bw.flush();
    }
}
```

## Model: `gemini-neon-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3447.8 ms | **Stress Time:** 837.1 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 1992.6 ms | **Stress Time:** 402.8 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {
    static final int SIDE_BUY = 0;
    static final int SIDE_SELL = 1;

    static final int TYPE_LIMIT = 0;
    static final int TYPE_MARKET = 1;
    static final int TYPE_IOC = 2;
    static final int TYPE_FOK = 3;
    static final int TYPE_ICEBERG = 4;
    static final int TYPE_STOP_LIMIT = 5;

    static final int STP_NONE = 0;
    static final int STP_CANCEL_NEWEST = 1;
    static final int STP_CANCEL_OLDEST = 2;

    static final class Order {
        final long id;
        final String account;
        final String symbol;
        final int side;
        int type;
        long price;
        long rem;
        long visibleQty;
        long hiddenQty;
        final long displayQty;
        final long stopPrice;
        final int stp;
        long prio;
        boolean isPendingStop;
        Order prev;
        Order next;
        PriceLevel level;

        Order(long id, String account, String symbol, int side, int type,
              long price, long qty, long displayQty, long stopPrice, int stp) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.rem = qty;
            this.displayQty = displayQty;
            this.stopPrice = stopPrice;
            this.stp = stp;
        }
    }

    static final class PriceLevel {
        final long price;
        Order head;
        Order tail;
        long totalVisibleQty;

        PriceLevel(long price) {
            this.price = price;
        }

        void addLast(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail == null) {
                head = o;
            } else {
                tail.next = o;
            }
            tail = o;
            totalVisibleQty += o.visibleQty;
        }

        void remove(Order o) {
            totalVisibleQty -= o.visibleQty;
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            } else {
                tail = o.prev;
            }
            o.prev = null;
            o.next = null;
            o.level = null;
        }

        void moveToTail(Order o) {
            if (o == tail) {
                return;
            }
            if (o.prev != null) {
                o.prev.next = o.next;
            } else {
                head = o.next;
            }
            if (o.next != null) {
                o.next.prev = o.prev;
            }
            o.prev = tail;
            o.next = null;
            if (tail != null) {
                tail.next = o;
            } else {
                head = o;
            }
            tail = o;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class SymbolBook {
        final String symbol;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Comparator.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> buyStops = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> sellStops = new TreeMap<>();
        long tradeCount;
        long totalVol;
        long totalNotional;
        long lastTradePrice;
        boolean hasLastTrade;
        long openCount;
        long stopCount;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }
    }

    static final class SimOrder {
        final String account;
        long visibleQty;
        long hiddenQty;
        final long displayQty;

        SimOrder(String account, long visibleQty, long hiddenQty, long displayQty) {
            this.account = account;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
            this.displayQty = displayQty;
        }
    }

    private final Map<String, SymbolBook> books = new HashMap<>();
    private final Map<String, Long> maxNotional = new HashMap<>();
    private final Map<String, Long> openNotional = new HashMap<>();
    private final Map<Long, Order> ordersById = new HashMap<>();
    private final StringBuilder out = new StringBuilder(1 << 16);
    private long tradeSeq = 0;
    private long globalPrio = 0;

    private SymbolBook getOrCreateBook(String symbol) {
        return books.computeIfAbsent(symbol, SymbolBook::new);
    }

    private long getOpenNotional(String account) {
        return openNotional.getOrDefault(account, 0L);
    }

    private void addOpenNotional(String account, long delta) {
        if (delta == 0) {
            return;
        }
        openNotional.put(account, getOpenNotional(account) + delta);
    }

    private void addRestingOrder(SymbolBook book, Order o) {
        TreeMap<Long, PriceLevel> sideBook = (o.side == SIDE_BUY) ? book.bids : book.asks;
        PriceLevel level = sideBook.computeIfAbsent(o.price, PriceLevel::new);
        level.addLast(o);
        ordersById.put(o.id, o);
        book.openCount++;
    }

    private void removeRestingOrder(SymbolBook book, Order o) {
        TreeMap<Long, PriceLevel> sideBook = (o.side == SIDE_BUY) ? book.bids : book.asks;
        PriceLevel level = o.level;
        level.remove(o);
        if (level.isEmpty()) {
            sideBook.remove(level.price);
        }
        ordersById.remove(o.id);
        book.openCount--;
    }

    private void addPendingStop(SymbolBook book, Order o) {
        TreeMap<Long, LinkedHashSet<Order>> stopMap = (o.side == SIDE_BUY) ? book.buyStops : book.sellStops;
        stopMap.computeIfAbsent(o.stopPrice, k -> new LinkedHashSet<>()).add(o);
        o.isPendingStop = true;
        ordersById.put(o.id, o);
        book.stopCount++;
    }

    private void removePendingStop(SymbolBook book, Order o) {
        TreeMap<Long, LinkedHashSet<Order>> stopMap = (o.side == SIDE_BUY) ? book.buyStops : book.sellStops;
        LinkedHashSet<Order> set = stopMap.get(o.stopPrice);
        if (set != null) {
            set.remove(o);
            if (set.isEmpty()) {
                stopMap.remove(o.stopPrice);
            }
        }
        o.isPendingStop = false;
        ordersById.remove(o.id);
        book.stopCount--;
    }

    private boolean canFillFok(SymbolBook book, Order incoming) {
        long rem = incoming.rem;
        TreeMap<Long, PriceLevel> oppBook = (incoming.side == SIDE_BUY) ? book.asks : book.bids;
        for (Map.Entry<Long, PriceLevel> entry : oppBook.entrySet()) {
            long bestPx = entry.getKey();
            if (incoming.side == SIDE_BUY && bestPx > incoming.price) {
                break;
            }
            if (incoming.side == SIDE_SELL && bestPx < incoming.price) {
                break;
            }
            PriceLevel level = entry.getValue();
            ArrayDeque<SimOrder> queue = new ArrayDeque<>();
            for (Order curr = level.head; curr != null; curr = curr.next) {
                queue.addLast(new SimOrder(curr.account, curr.visibleQty, curr.hiddenQty, curr.displayQty));
            }
            while (rem > 0 && !queue.isEmpty()) {
                SimOrder r = queue.peekFirst();
                if (incoming.account.equals(r.account) && incoming.stp != STP_NONE) {
                    if (incoming.stp == STP_CANCEL_NEWEST) {
                        return false;
                    } else {
                        queue.pollFirst();
                        continue;
                    }
                }
                long fill = Math.min(rem, r.visibleQty);
                rem -= fill;
                r.visibleQty -= fill;
                if (r.visibleQty == 0) {
                    queue.pollFirst();
                    if (r.hiddenQty > 0) {
                        long repl = Math.min(r.displayQty, r.hiddenQty);
                        r.visibleQty = repl;
                        r.hiddenQty -= repl;
                        queue.addLast(r);
                    }
                }
            }
            if (rem == 0) {
                return true;
            }
        }
        return rem == 0;
    }

    private long[] matchOrder(SymbolBook book, Order incoming) {
        TreeMap<Long, PriceLevel> oppBook = (incoming.side == SIDE_BUY) ? book.asks : book.bids;
        boolean traded = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;
        boolean cancelledByStp = false;

        while (incoming.rem > 0 && !oppBook.isEmpty()) {
            Map.Entry<Long, PriceLevel> bestEntry = oppBook.firstEntry();
            long bestPx = bestEntry.getKey();
            if (incoming.type != TYPE_MARKET) {
                if (incoming.side == SIDE_BUY && bestPx > incoming.price) {
                    break;
                }
                if (incoming.side == SIDE_SELL && bestPx < incoming.price) {
                    break;
                }
            }
            PriceLevel level = bestEntry.getValue();
            Order resting = level.head;

            if (incoming.account.equals(resting.account) && incoming.stp != STP_NONE) {
                if (incoming.stp == STP_CANCEL_NEWEST) {
                    out.append("CANCELLED ").append(incoming.id).append(" STP\n");
                    incoming.rem = 0;
                    cancelledByStp = true;
                    break;
                } else {
                    long restingTotal = resting.visibleQty + resting.hiddenQty;
                    removeRestingOrder(book, resting);
                    addOpenNotional(resting.account, -(restingTotal * resting.price));
                    out.append("CANCELLED ").append(resting.id).append(" STP\n");
                    continue;
                }
            }

            long fillQty = Math.min(incoming.rem, resting.visibleQty);
            long execPrice = resting.price;
            tradeSeq++;
            long buyId = (incoming.side == SIDE_BUY) ? incoming.id : resting.id;
            long sellId = (incoming.side == SIDE_BUY) ? resting.id : incoming.id;
            out.append("TRADE ").append(tradeSeq)
               .append(' ').append(book.symbol)
               .append(' ').append(buyId)
               .append(' ').append(sellId)
               .append(' ').append(execPrice)
               .append(' ').append(fillQty).append('\n');

            book.tradeCount++;
            book.totalVol += fillQty;
            book.totalNotional += fillQty * execPrice;
            book.lastTradePrice = execPrice;
            book.hasLastTrade = true;

            traded = true;
            if (execPrice < minPx) minPx = execPrice;
            if (execPrice > maxPx) maxPx = execPrice;

            incoming.rem -= fillQty;
            resting.visibleQty -= fillQty;
            level.totalVisibleQty -= fillQty;
            addOpenNotional(resting.account, -(fillQty * resting.price));

            if (resting.visibleQty == 0) {
                if (resting.hiddenQty > 0) {
                    long repl = Math.min(resting.displayQty, resting.hiddenQty);
                    resting.visibleQty = repl;
                    resting.hiddenQty -= repl;
                    level.totalVisibleQty += repl;
                    resting.prio = ++globalPrio;
                    level.moveToTail(resting);
                } else {
                    removeRestingOrder(book, resting);
                }
            }
        }

        if (incoming.rem > 0 && !cancelledByStp) {
            if (incoming.type == TYPE_LIMIT) {
                incoming.visibleQty = incoming.rem;
                incoming.hiddenQty = 0;
                addRestingOrder(book, incoming);
                addOpenNotional(incoming.account, incoming.rem * incoming.price);
            } else if (incoming.type == TYPE_ICEBERG) {
                incoming.visibleQty = Math.min(incoming.displayQty, incoming.rem);
                incoming.hiddenQty = incoming.rem - incoming.visibleQty;
                addRestingOrder(book, incoming);
                addOpenNotional(incoming.account, incoming.rem * incoming.price);
            } else if (incoming.type == TYPE_IOC) {
                out.append("CANCELLED ").append(incoming.id).append(" IOC\n");
            } else if (incoming.type == TYPE_MARKET) {
                out.append("CANCELLED ").append(incoming.id).append(" MARKET_UNFILLED\n");
            }
        }

        return traded ? new long[]{minPx, maxPx} : null;
    }

    private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
        List<Order> triggered = null;

        NavigableMap<Long, LinkedHashSet<Order>> buySub = book.buyStops.headMap(maxPx, true);
        if (!buySub.isEmpty()) {
            triggered = new ArrayList<>();
            for (LinkedHashSet<Order> set : buySub.values()) {
                for (Order o : set) {
                    o.isPendingStop = false;
                    ordersById.remove(o.id);
                    book.stopCount--;
                    triggered.add(o);
                }
            }
            buySub.clear();
        }

        NavigableMap<Long, LinkedHashSet<Order>> sellSub = book.sellStops.tailMap(minPx, true);
        if (!sellSub.isEmpty()) {
            if (triggered == null) {
                triggered = new ArrayList<>();
            }
            for (LinkedHashSet<Order> set : sellSub.values()) {
                for (Order o : set) {
                    o.isPendingStop = false;
                    ordersById.remove(o.id);
                    book.stopCount--;
                    triggered.add(o);
                }
            }
            sellSub.clear();
        }

        if (triggered != null) {
            triggered.sort(Comparator.comparingLong(o -> o.prio));
            for (Order o : triggered) {
                queue.addLast(o);
            }
        }
    }

    private void runStopCascade(SymbolBook book, long minPx, long maxPx) {
        ArrayDeque<Order> queue = new ArrayDeque<>();
        collectTriggeredStops(book, minPx, maxPx, queue);
        while (!queue.isEmpty()) {
            Order s = queue.pollFirst();
            out.append("TRIGGERED ").append(s.id).append('\n');
            addOpenNotional(s.account, -(s.rem * s.price));
            s.type = TYPE_LIMIT;
            s.prio = ++globalPrio;
            long[] range = matchOrder(book, s);
            if (range != null) {
                collectTriggeredStops(book, range[0], range[1], queue);
            }
        }
    }

    private void handleRisk(StringTokenizer st) {
        String account = st.nextToken();
        long limit = Long.parseLong(st.nextToken());
        maxNotional.put(account, limit);
    }

    private void handlePlace(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        String account = st.nextToken();
        String symbol = st.nextToken();
        int side = st.nextToken().equals("BUY") ? SIDE_BUY : SIDE_SELL;
        int type = parseType(st.nextToken());
        long price = Long.parseLong(st.nextToken());
        long qty = Long.parseLong(st.nextToken());
        long extra = Long.parseLong(st.nextToken());
        int stp = parseStp(st.nextToken());

        if (type == TYPE_LIMIT || type == TYPE_ICEBERG || type == TYPE_STOP_LIMIT) {
            Long cap = maxNotional.get(account);
            if (cap != null && getOpenNotional(account) + qty * price > cap) {
                out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
                return;
            }
        }

        SymbolBook book = getOrCreateBook(symbol);
        long displayQty = (type == TYPE_ICEBERG) ? extra : 0;
        long stopPrice = (type == TYPE_STOP_LIMIT) ? extra : 0;
        Order order = new Order(orderId, account, symbol, side, type, price, qty, displayQty, stopPrice, stp);

        if (type == TYPE_STOP_LIMIT) {
            order.prio = ++globalPrio;
            addPendingStop(book, order);
            addOpenNotional(account, qty * price);
            return;
        }

        if (type == TYPE_FOK) {
            if (!canFillFok(book, order)) {
                out.append("REJECTED ").append(orderId).append(" FOK_UNFILLABLE\n");
                return;
            }
        }

        order.prio = ++globalPrio;
        long[] range = matchOrder(book, order);
        if (range != null) {
            runStopCascade(book, range[0], range[1]);
        }
    }

    private void handleCancel(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        Order order = ordersById.get(orderId);
        if (order == null) {
            out.append("ERR ").append(orderId).append(" NOT_FOUND\n");
            return;
        }
        SymbolBook book = books.get(order.symbol);
        if (order.isPendingStop) {
            removePendingStop(book, order);
            addOpenNotional(order.account, -(order.rem * order.price));
        } else {
            long totalQty = order.visibleQty + order.hiddenQty;
            removeRestingOrder(book, order);
            addOpenNotional(order.account, -(totalQty * order.price));
        }
        out.append("CANCELLED ").append(orderId).append(" USER\n");
    }

    private void handleModify(StringTokenizer st) {
        long orderId = Long.parseLong(st.nextToken());
        long newPrice = Long.parseLong(st.nextToken());
        long newQty = Long.parseLong(st.nextToken());

        Order order = ordersById.get(orderId);
        if (order == null || order.isPendingStop || (order.type != TYPE_LIMIT && order.type != TYPE_ICEBERG)) {
            out.append("ERR ").append(orderId).append(" NOT_MODIFIABLE\n");
            return;
        }

        long oldTotalQty = order.visibleQty + order.hiddenQty;
        long oldPrice = order.price;
        Long cap = maxNotional.get(order.account);
        if (cap != null && getOpenNotional(order.account) - oldTotalQty * oldPrice + newQty * newPrice > cap) {
            out.append("REJECTED ").append(orderId).append(" RISK_LIMIT\n");
            return;
        }

        out.append("MODIFIED ").append(orderId).append('\n');
        addOpenNotional(order.account, -(oldTotalQty * oldPrice));
        SymbolBook book = books.get(order.symbol);

        if (newPrice == oldPrice && newQty <= oldTotalQty) {
            long oldVis = order.visibleQty;
            if (order.type == TYPE_LIMIT) {
                order.visibleQty = newQty;
            } else {
                order.visibleQty = Math.min(oldVis, newQty);
                order.hiddenQty = newQty - order.visibleQty;
            }
            order.level.totalVisibleQty += (order.visibleQty - oldVis);
            addOpenNotional(order.account, newQty * newPrice);
        } else {
            removeRestingOrder(book, order);
            order.price = newPrice;
            order.rem = newQty;
            order.visibleQty = 0;
            order.hiddenQty = 0;
            order.prio = ++globalPrio;
            long[] range = matchOrder(book, order);
            if (range != null) {
                runStopCascade(book, range[0], range[1]);
            }
        }
    }

    private void handleBook(StringTokenizer st) {
        String symbol = st.nextToken();
        long depth = Long.parseLong(st.nextToken());
        SymbolBook book = books.get(symbol);

        out.append("BOOK ").append(symbol).append(" BIDS ");
        appendSideBook(book == null ? null : book.bids, depth);
        out.append(" ASKS ");
        appendSideBook(book == null ? null : book.asks, depth);
        out.append('\n');
    }

    private void appendSideBook(TreeMap<Long, PriceLevel> sideBook, long depth) {
        if (sideBook == null || sideBook.isEmpty() || depth == 0) {
            out.append("NONE");
            return;
        }
        long count = 0;
        for (Map.Entry<Long, PriceLevel> entry : sideBook.entrySet()) {
            if (count > 0) {
                out.append(',');
            }
            out.append(entry.getKey()).append(':').append(entry.getValue().totalVisibleQty);
            count++;
            if (count >= depth) {
                break;
            }
        }
    }

    private void handleStats(StringTokenizer st) {
        String symbol = st.nextToken();
        SymbolBook book = books.get(symbol);
        if (book == null) {
            out.append("STATS ").append(symbol)
               .append(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0\n");
            return;
        }
        out.append("STATS ").append(symbol)
           .append(" TRADES ").append(book.tradeCount)
           .append(" VOL ").append(book.totalVol)
           .append(" NOTIONAL ").append(book.totalNotional)
           .append(" LAST ").append(book.hasLastTrade ? Long.toString(book.lastTradePrice) : "NONE")
           .append(" OPEN ").append(book.openCount)
           .append(" STOPS ").append(book.stopCount).append('\n');
    }

    private static int parseType(String s) {
        return switch (s) {
            case "LIMIT" -> TYPE_LIMIT;
            case "MARKET" -> TYPE_MARKET;
            case "IOC" -> TYPE_IOC;
            case "FOK" -> TYPE_FOK;
            case "ICEBERG" -> TYPE_ICEBERG;
            case "STOP_LIMIT" -> TYPE_STOP_LIMIT;
            default -> throw new IllegalArgumentException("Unknown type: " + s);
        };
    }

    private static int parseStp(String s) {
        return switch (s) {
            case "NONE" -> STP_NONE;
            case "CANCEL_NEWEST" -> STP_CANCEL_NEWEST;
            case "CANCEL_OLDEST" -> STP_CANCEL_OLDEST;
            default -> throw new IllegalArgumentException("Unknown stp: " + s);
        };
    }

    public void run() throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in), 1 << 16);
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out), 1 << 16);
        String line;
        while ((line = br.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if (cmd.equals("END")) {
                break;
            }
            switch (cmd) {
                case "RISK" -> handleRisk(st);
                case "PLACE" -> handlePlace(st);
                case "CANCEL" -> handleCancel(st);
                case "MODIFY" -> handleModify(st);
                case "BOOK" -> handleBook(st);
                case "STATS" -> handleStats(st);
                default -> {
                }
            }
            if (out.length() >= (1 << 15)) {
                bw.write(out.toString());
                out.setLength(0);
            }
        }
        if (out.length() > 0) {
            bw.write(out.toString());
            out.setLength(0);
        }
        bw.flush();
    }

    public static void main(String[] args) throws IOException {
        new Solution().run();
    }
}
```

## Model: `gemini-neon-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3273.9 ms | **Stress Time:** 757.9 ms
- **Single-File Compliant:** True

```java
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2177.2 ms | **Stress Time:** 462.9 ms
- **Single-File Compliant:** True

```java
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.StringTokenizer;
import java.util.TreeMap;

public class Solution {

    enum Side {
        BUY, SELL
    }

    enum OrderType {
        LIMIT, MARKET, IOC, FOK, ICEBERG, STOP_LIMIT
    }

    enum StpMode {
        NONE, CANCEL_NEWEST, CANCEL_OLDEST
    }

    enum OrderState {
        RESTING, PENDING_STOP, DONE
    }

    static final class AccountRisk {
        long openNotional = 0L;
        boolean hasLimit = false;
        long maxNotional = 0L;

        boolean canAdd(long addedNotional) {
            if (!hasLimit) {
                return true;
            }
            if (openNotional > maxNotional) {
                return false;
            }
            return addedNotional <= maxNotional - openNotional;
        }

        boolean canModify(long oldNotional, long newNotional) {
            if (!hasLimit) {
                return true;
            }
            long base = openNotional - oldNotional;
            if (base > maxNotional) {
                return false;
            }
            return newNotional <= maxNotional - base;
        }
    }

    static final class Order {
        final long id;
        final String account;
        final String symbol;
        final Side side;
        OrderType type;
        final StpMode stp;
        long price;
        final long displayQty;
        final long stopPrice;
        long visibleQty;
        long hiddenQty;
        long prio;
        OrderState state = OrderState.DONE;

        PriceLevel level;
        Order prev;
        Order next;

        Order(long id, String account, String symbol, Side side, OrderType type,
              long price, long qty, long extra, StpMode stp) {
            this.id = id;
            this.account = account;
            this.symbol = symbol;
            this.side = side;
            this.type = type;
            this.price = price;
            this.displayQty = (type == OrderType.ICEBERG) ? extra : 0L;
            this.stopPrice = (type == OrderType.STOP_LIMIT) ? extra : 0L;
            this.visibleQty = qty;
            this.hiddenQty = 0L;
            this.stp = stp;
        }

        long totalRemainingQty() {
            return visibleQty + hiddenQty;
        }
    }

    static final class PriceLevel {
        final long price;
        long totalVisibleQty = 0L;
        Order head;
        Order tail;

        PriceLevel(long price) {
            this.price = price;
        }

        void addLast(Order order) {
            order.level = this;
            order.prev = tail;
            order.next = null;
            if (tail != null) {
                tail.next = order;
            } else {
                head = order;
            }
            tail = order;
            totalVisibleQty += order.visibleQty;
        }

        void remove(Order order) {
            totalVisibleQty -= order.visibleQty;
            if (order.prev != null) {
                order.prev.next = order.next;
            } else {
                head = order.next;
            }
            if (order.next != null) {
                order.next.prev = order.prev;
            } else {
                tail = order.prev;
            }
            order.level = null;
            order.prev = null;
            order.next = null;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    static final class SimIceberg {
        final Order order;
        final long visibleQty;
        final long hiddenQty;

        SimIceberg(Order order, long visibleQty, long hiddenQty) {
            this.order = order;
            this.visibleQty = visibleQty;
            this.hiddenQty = hiddenQty;
        }
    }

    static final class MatchResult {
        boolean traded = false;
        long minPx = Long.MAX_VALUE;
        long maxPx = Long.MIN_VALUE;

        void recordTrade(long px) {
            traded = true;
            if (px < minPx) {
                minPx = px;
            }
            if (px > maxPx) {
                maxPx = px;
            }
        }
    }

    static final class SymbolBook {
        final String symbol;
        final TreeMap<Long, PriceLevel> bids = new TreeMap<>(Collections.reverseOrder());
        final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> buyStops = new TreeMap<>();
        final TreeMap<Long, LinkedHashSet<Order>> sellStops = new TreeMap<>();

        long tradeCount = 0L;
        long totalVol = 0L;
        long totalNotional = 0L;
        long lastTradePrice = 0L;
        boolean hasTrade = false;
        int openOrderCount = 0;
        int pendingStopCount = 0;

        SymbolBook(String symbol) {
            this.symbol = symbol;
        }

        TreeMap<Long, PriceLevel> sideBook(Side side) {
            return side == Side.BUY ? bids : asks;
        }

        TreeMap<Long, PriceLevel> oppositeBook(Side side) {
            return side == Side.BUY ? asks : bids;
        }

        TreeMap<Long, LinkedHashSet<Order>> stopBook(Side side) {
            return side == Side.BUY ? buyStops : sellStops;
        }
    }

    static final class MatchingEngine {
        private static final Comparator<Order> BY_PRIO_ASC = Comparator.comparingLong(o -> o.prio);

        private long tradeSeq = 0L;
        private long prioSeq = 0L;
        private final Map<String, AccountRisk> accounts = new HashMap<>();
        private final Map<String, SymbolBook> books = new HashMap<>();
        private final Map<Long, Order> liveOrders = new HashMap<>();
        private final PrintWriter out;

        MatchingEngine(PrintWriter out) {
            this.out = out;
        }

        private AccountRisk getAccount(String name) {
            return accounts.computeIfAbsent(name, k -> new AccountRisk());
        }

        private SymbolBook getBook(String symbol) {
            return books.computeIfAbsent(symbol, SymbolBook::new);
        }

        void handleRisk(String account, long maxNotional) {
            AccountRisk risk = getAccount(account);
            risk.hasLimit = true;
            risk.maxNotional = maxNotional;
        }

        void handlePlace(long orderId, String account, String symbol, Side side, OrderType type,
                         long price, long qty, long extra, StpMode stp) {
            AccountRisk acc = getAccount(account);

            // Step A: Pre-trade risk check
            if (type == OrderType.LIMIT || type == OrderType.ICEBERG || type == OrderType.STOP_LIMIT) {
                long notional = qty * price;
                if (!acc.canAdd(notional)) {
                    out.print("REJECTED ");
                    out.print(orderId);
                    out.println(" RISK_LIMIT");
                    return;
                }
            }

            SymbolBook book = getBook(symbol);
            Order order = new Order(orderId, account, symbol, side, type, price, qty, extra, stp);

            // Step B: STOP_LIMIT submission
            if (type == OrderType.STOP_LIMIT) {
                order.prio = ++prioSeq;
                order.state = OrderState.PENDING_STOP;
                addPendingStop(book, order);
                liveOrders.put(orderId, order);
                acc.openNotional += qty * price;
                return;
            }

            // Step C: FOK atomicity check
            if (type == OrderType.FOK) {
                if (!canFillFok(book, order, qty)) {
                    out.print("REJECTED ");
                    out.print(orderId);
                    out.println(" FOK_UNFILLABLE");
                    return;
                }
            }

            // Step D + Step E
            MatchResult res = executeMatchingAndRest(book, order, qty);

            // Step F: STOP_LIMIT trigger cascade
            if (res.traded) {
                triggerStopCascade(book, res.minPx, res.maxPx);
            }
        }

        void handleCancel(long orderId) {
            Order order = liveOrders.get(orderId);
            if (order == null) {
                out.print("ERR ");
                out.print(orderId);
                out.println(" NOT_FOUND");
                return;
            }
            SymbolBook book = getBook(order.symbol);
            AccountRisk acc = getAccount(order.account);
            long remNotional = order.totalRemainingQty() * order.price;
            acc.openNotional -= remNotional;

            if (order.state == OrderState.RESTING) {
                removeRestingOrder(book, order);
            } else if (order.state == OrderState.PENDING_STOP) {
                removePendingStop(book, order);
            }
            order.state = OrderState.DONE;
            liveOrders.remove(orderId);

            out.print("CANCELLED ");
            out.print(orderId);
            out.println(" USER");
        }

        void handleModify(long orderId, long newPrice, long newQty) {
            Order order = liveOrders.get(orderId);
            if (order == null || order.state != OrderState.RESTING
                    || (order.type != OrderType.LIMIT && order.type != OrderType.ICEBERG)) {
                out.print("ERR ");
                out.print(orderId);
                out.println(" NOT_MODIFIABLE");
                return;
            }

            AccountRisk acc = getAccount(order.account);
            long oldTotalQty = order.totalRemainingQty();
            long oldNotional = oldTotalQty * order.price;
            long newNotional = newQty * newPrice;

            if (!acc.canModify(oldNotional, newNotional)) {
                out.print("REJECTED ");
                out.print(orderId);
                out.println(" RISK_LIMIT");
                return;
            }

            out.print("MODIFIED ");
            out.println(orderId);

            acc.openNotional -= oldNotional;

            // Case 1: Priority preserved
            if (newPrice == order.price && newQty <= oldTotalQty) {
                if (order.type == OrderType.LIMIT) {
                    long deltaVis = newQty - order.visibleQty;
                    order.visibleQty = newQty;
                    order.level.totalVisibleQty += deltaVis;
                } else {
                    long newVis = Math.min(order.visibleQty, newQty);
                    long deltaVis = newVis - order.visibleQty;
                    order.visibleQty = newVis;
                    order.hiddenQty = newQty - newVis;
                    order.level.totalVisibleQty += deltaVis;
                }
                acc.openNotional += newNotional;
                return;
            }

            // Case 2: Priority reset & re-match
            SymbolBook book = getBook(order.symbol);
            removeRestingOrder(book, order);
            liveOrders.remove(orderId);
            order.state = OrderState.DONE;
            order.price = newPrice;
            order.visibleQty = newQty;
            order.hiddenQty = 0L;

            MatchResult res = executeMatchingAndRest(book, order, newQty);
            if (res.traded) {
                triggerStopCascade(book, res.minPx, res.maxPx);
            }
        }

        void handleBook(String symbol, long depth) {
            SymbolBook book = books.get(symbol);
            out.print("BOOK ");
            out.print(symbol);
            out.print(" BIDS ");
            if (book == null || depth <= 0 || book.bids.isEmpty()) {
                out.print("NONE");
            } else {
                writeBookSide(book.bids, depth);
            }
            out.print(" ASKS ");
            if (book == null || depth <= 0 || book.asks.isEmpty()) {
                out.println("NONE");
            } else {
                writeBookSide(book.asks, depth);
                out.println();
            }
        }

        private void writeBookSide(TreeMap<Long, PriceLevel> sideBook, long depth) {
            long count = 0;
            for (PriceLevel lvl : sideBook.values()) {
                if (count > 0) {
                    out.print(',');
                }
                out.print(lvl.price);
                out.print(':');
                out.print(lvl.totalVisibleQty);
                count++;
                if (count == depth) {
                    break;
                }
            }
        }

        void handleStats(String symbol) {
            SymbolBook book = books.get(symbol);
            out.print("STATS ");
            out.print(symbol);
            if (book == null) {
                out.println(" TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0");
                return;
            }
            out.print(" TRADES ");
            out.print(book.tradeCount);
            out.print(" VOL ");
            out.print(book.totalVol);
            out.print(" NOTIONAL ");
            out.print(book.totalNotional);
            out.print(" LAST ");
            if (book.hasTrade) {
                out.print(book.lastTradePrice);
            } else {
                out.print("NONE");
            }
            out.print(" OPEN ");
            out.print(book.openOrderCount);
            out.print(" STOPS ");
            out.println(book.pendingStopCount);
        }

        private boolean priceCrosses(Side incomingSide, OrderType incomingType, long incomingPrice, long restingPrice) {
            if (incomingType == OrderType.MARKET) {
                return true;
            }
            return incomingSide == Side.BUY ? (restingPrice <= incomingPrice) : (restingPrice >= incomingPrice);
        }

        private boolean canFillFok(SymbolBook book, Order incoming, long qty) {
            long rem = qty;
            TreeMap<Long, PriceLevel> oppBook = book.oppositeBook(incoming.side);
            ArrayDeque<SimIceberg> replenished = null;

            for (PriceLevel level : oppBook.values()) {
                if (!priceCrosses(incoming.side, incoming.type, incoming.price, level.price)) {
                    break;
                }
                Order curr = level.head;
                if (replenished != null) {
                    replenished.clear();
                }

                while (rem > 0) {
                    if (curr != null) {
                        Order resting = curr;
                        curr = curr.next;

                        if (incoming.stp != StpMode.NONE && incoming.account.equals(resting.account)) {
                            if (incoming.stp == StpMode.CANCEL_NEWEST) {
                                return false;
                            }
                            // CANCEL_OLDEST: skip resting completely
                            continue;
                        }

                        long fill = Math.min(rem, resting.visibleQty);
                        rem -= fill;
                        if (fill == resting.visibleQty && resting.hiddenQty > 0) {
                            if (replenished == null) {
                                replenished = new ArrayDeque<>();
                            }
                            long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                            long nextHid = resting.hiddenQty - nextVis;
                            replenished.addLast(new SimIceberg(resting, nextVis, nextHid));
                        }
                    } else if (replenished != null && !replenished.isEmpty()) {
                        SimIceberg sim = replenished.pollFirst();
                        long fill = Math.min(rem, sim.visibleQty);
                        rem -= fill;
                        if (fill == sim.visibleQty && sim.hiddenQty > 0) {
                            long nextVis = Math.min(sim.order.displayQty, sim.hiddenQty);
                            long nextHid = sim.hiddenQty - nextVis;
                            replenished.addLast(new SimIceberg(sim.order, nextVis, nextHid));
                        }
                    } else {
                        break;
                    }
                }

                if (rem == 0) {
                    return true;
                }
            }
            return rem == 0;
        }

        private MatchResult executeMatchingAndRest(SymbolBook book, Order incoming, long initialQty) {
            incoming.prio = ++prioSeq;
            long rem = initialQty;
            boolean cancelledByStp = false;
            MatchResult result = new MatchResult();
            TreeMap<Long, PriceLevel> oppBook = book.oppositeBook(incoming.side);

            while (rem > 0 && !oppBook.isEmpty()) {
                Map.Entry<Long, PriceLevel> bestEntry = oppBook.firstEntry();
                PriceLevel bestLevel = bestEntry.getValue();
                if (!priceCrosses(incoming.side, incoming.type, incoming.price, bestLevel.price)) {
                    break;
                }

                Order resting = bestLevel.head;
                if (incoming.stp != StpMode.NONE && incoming.account.equals(resting.account)) {
                    if (incoming.stp == StpMode.CANCEL_NEWEST) {
                        out.print("CANCELLED ");
                        out.print(incoming.id);
                        out.println(" STP");
                        rem = 0L;
                        cancelledByStp = true;
                        break;
                    } else {
                        // CANCEL_OLDEST
                        AccountRisk restAcc = getAccount(resting.account);
                        restAcc.openNotional -= resting.totalRemainingQty() * resting.price;
                        removeRestingOrder(book, resting);
                        resting.state = OrderState.DONE;
                        liveOrders.remove(resting.id);
                        out.print("CANCELLED ");
                        out.print(resting.id);
                        out.println(" STP");
                        continue;
                    }
                }

                long fillQty = Math.min(rem, resting.visibleQty);
                long execPrice = resting.price;
                long seq = ++tradeSeq;

                long buyId = incoming.side == Side.BUY ? incoming.id : resting.id;
                long sellId = incoming.side == Side.SELL ? incoming.id : resting.id;

                out.print("TRADE ");
                out.print(seq);
                out.print(' ');
                out.print(book.symbol);
                out.print(' ');
                out.print(buyId);
                out.print(' ');
                out.print(sellId);
                out.print(' ');
                out.print(execPrice);
                out.print(' ');
                out.println(fillQty);

                book.tradeCount++;
                book.totalVol += fillQty;
                book.totalNotional += fillQty * execPrice;
                book.lastTradePrice = execPrice;
                book.hasTrade = true;
                result.recordTrade(execPrice);

                rem -= fillQty;
                resting.visibleQty -= fillQty;
                bestLevel.totalVisibleQty -= fillQty;

                AccountRisk restAcc = getAccount(resting.account);
                restAcc.openNotional -= fillQty * resting.price;

                if (resting.visibleQty == 0L) {
                    if (resting.hiddenQty > 0L) {
                        // Iceberg replenishment: detach from head, replenish, assign fresh prio, append to tail
                        bestLevel.remove(resting);
                        long nextVis = Math.min(resting.displayQty, resting.hiddenQty);
                        resting.visibleQty = nextVis;
                        resting.hiddenQty -= nextVis;
                        resting.prio = ++prioSeq;
                        bestLevel.addLast(resting);
                    } else {
                        removeRestingOrder(book, resting);
                        resting.state = OrderState.DONE;
                        liveOrders.remove(resting.id);
                    }
                }
            }

            // Step E: Post-match remainder handling
            if (rem > 0L && !cancelledByStp) {
                if (incoming.type == OrderType.LIMIT) {
                    incoming.visibleQty = rem;
                    incoming.hiddenQty = 0L;
                    restOrder(book, incoming);
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                } else if (incoming.type == OrderType.ICEBERG) {
                    long vis = Math.min(incoming.displayQty, rem);
                    incoming.visibleQty = vis;
                    incoming.hiddenQty = rem - vis;
                    restOrder(book, incoming);
                    getAccount(incoming.account).openNotional += rem * incoming.price;
                } else if (incoming.type == OrderType.IOC) {
                    out.print("CANCELLED ");
                    out.print(incoming.id);
                    out.println(" IOC");
                } else if (incoming.type == OrderType.MARKET) {
                    out.print("CANCELLED ");
                    out.print(incoming.id);
                    out.println(" MARKET_UNFILLED");
                }
            }

            return result;
        }

        private void triggerStopCascade(SymbolBook book, long initialMinPx, long initialMaxPx) {
            ArrayDeque<Order> queue = new ArrayDeque<>();
            collectTriggeredStops(book, initialMinPx, initialMaxPx, queue);

            while (!queue.isEmpty()) {
                Order stop = queue.pollFirst();
                out.print("TRIGGERED ");
                out.println(stop.id);

                // Release the stop's reserved notional before Step D+E (Step E will re-add any resting remainder)
                long stopQty = stop.totalRemainingQty();
                getAccount(stop.account).openNotional -= stopQty * stop.price;
                liveOrders.remove(stop.id);
                stop.state = OrderState.DONE;
                stop.type = OrderType.LIMIT;

                MatchResult res = executeMatchingAndRest(book, stop, stopQty);
                if (res.traded) {
                    collectTriggeredStops(book, res.minPx, res.maxPx, queue);
                }
            }
        }

        private void collectTriggeredStops(SymbolBook book, long minPx, long maxPx, ArrayDeque<Order> queue) {
            List<Order> triggered = null;

            // BUY stops trigger iff stopPrice <= maxPx
            if (!book.buyStops.isEmpty()) {
                Iterator<Map.Entry<Long, LinkedHashSet<Order>>> it =
                        book.buyStops.headMap(maxPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    LinkedHashSet<Order> set = it.next().getValue();
                    if (triggered == null) {
                        triggered = new ArrayList<>();
                    }
                    triggered.addAll(set);
                    book.pendingStopCount -= set.size();
                    it.remove();
                }
            }

            // SELL stops trigger iff stopPrice >= minPx
            if (!book.sellStops.isEmpty()) {
                Iterator<Map.Entry<Long, LinkedHashSet<Order>>> it =
                        book.sellStops.tailMap(minPx, true).entrySet().iterator();
                while (it.hasNext()) {
                    LinkedHashSet<Order> set = it.next().getValue();
                    if (triggered == null) {
                        triggered = new ArrayList<>();
                    }
                    triggered.addAll(set);
                    book.pendingStopCount -= set.size();
                    it.remove();
                }
            }

            if (triggered != null && !triggered.isEmpty()) {
                triggered.sort(BY_PRIO_ASC);
                for (Order o : triggered) {
                    queue.addLast(o);
                }
            }
        }

        private void restOrder(SymbolBook book, Order order) {
            TreeMap<Long, PriceLevel> sideBook = book.sideBook(order.side);
            PriceLevel level = sideBook.computeIfAbsent(order.price, PriceLevel::new);
            level.addLast(order);
            order.state = OrderState.RESTING;
            book.openOrderCount++;
            liveOrders.put(order.id, order);
        }

        private void removeRestingOrder(SymbolBook book, Order order) {
            PriceLevel level = order.level;
            level.remove(order);
            if (level.isEmpty()) {
                book.sideBook(order.side).remove(level.price);
            }
            book.openOrderCount--;
        }

        private void addPendingStop(SymbolBook book, Order order) {
            TreeMap<Long, LinkedHashSet<Order>> stopBook = book.stopBook(order.side);
            stopBook.computeIfAbsent(order.stopPrice, k -> new LinkedHashSet<>()).add(order);
            book.pendingStopCount++;
        }

        private void removePendingStop(SymbolBook book, Order order) {
            TreeMap<Long, LinkedHashSet<Order>> stopBook = book.stopBook(order.side);
            LinkedHashSet<Order> set = stopBook.get(order.stopPrice);
            if (set != null) {
                set.remove(order);
                if (set.isEmpty()) {
                    stopBook.remove(order.stopPrice);
                }
            }
            book.pendingStopCount--;
        }
    }

    public static void main(String[] args) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8), 65536);
        PrintWriter out = new PrintWriter(new BufferedOutputStream(System.out, 65536), false);
        MatchingEngine engine = new MatchingEngine(out);

        String line;
        while ((line = br.readLine()) != null) {
            StringTokenizer st = new StringTokenizer(line);
            if (!st.hasMoreTokens()) {
                continue;
            }
            String cmd = st.nextToken();
            if ("END".equals(cmd)) {
                break;
            }
            switch (cmd) {
                case "RISK" -> {
                    String account = st.nextToken();
                    long maxNotional = Long.parseLong(st.nextToken());
                    engine.handleRisk(account, maxNotional);
                }
                case "PLACE" -> {
                    long orderId = Long.parseLong(st.nextToken());
                    String account = st.nextToken();
                    String symbol = st.nextToken();
                    Side side = Side.valueOf(st.nextToken());
                    OrderType type = OrderType.valueOf(st.nextToken());
                    long price = Long.parseLong(st.nextToken());
                    long qty = Long.parseLong(st.nextToken());
                    long extra = Long.parseLong(st.nextToken());
                    StpMode stp = StpMode.valueOf(st.nextToken());
                    engine.handlePlace(orderId, account, symbol, side, type, price, qty, extra, stp);
                }
                case "CANCEL" -> {
                    long orderId = Long.parseLong(st.nextToken());
                    engine.handleCancel(orderId);
                }
                case "MODIFY" -> {
                    long orderId = Long.parseLong(st.nextToken());
                    long newPrice = Long.parseLong(st.nextToken());
                    long newQty = Long.parseLong(st.nextToken());
                    engine.handleModify(orderId, newPrice, newQty);
                }
                case "BOOK" -> {
                    String symbol = st.nextToken();
                    long depth = Long.parseLong(st.nextToken());
                    engine.handleBook(symbol, depth);
                }
                case "STATS" -> {
                    String symbol = st.nextToken();
                    engine.handleStats(symbol);
                }
                default -> throw new IllegalArgumentException("Unknown command: " + cmd);
            }
        }
        out.flush();
    }
}
```
