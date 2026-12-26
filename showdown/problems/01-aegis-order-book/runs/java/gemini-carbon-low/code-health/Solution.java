import java.io.*;
import java.util.*;

/** Entrypoint for the Aegis Limit Order Book and Continuous Clearing Engine. */
public class Solution {
    private Solution() {
    }

    /** Reads protocol commands from stdin and writes execution events to stdout. */
    public static void main(String[] args) {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        PrintWriter writer = new PrintWriter(System.out, false);
        MatchingEngine engine = new MatchingEngine(new EventLogger(writer));
        ProtocolReader protocol = new ProtocolReader(engine);
        try {
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (!protocol.processLine(line)) {
                    break;
                }
            }
            writer.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading stdin", e);
        }
    }
}

/** Order direction on a symbol order book. */
enum Side {
    BUY,
    SELL;

    /** Returns the opposing book side. */
    Side opposite() {
        return this == BUY ? SELL : BUY;
    }

    /** Checks whether an incoming aggressor price crosses a resting maker price. */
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

    /** Returns true if pre-trade notional limits apply to this order type. */
    boolean requiresRiskCheck() {
        return this == LIMIT || this == ICEBERG || this == STOP_LIMIT;
    }

    /** Returns true if an unfilled remainder rests on the order book. */
    boolean canRest() {
        return this == LIMIT || this == ICEBERG;
    }
}

/** Self-trade prevention policy. */
enum StpPolicy {
    NONE,
    CANCEL_NEWEST,
    CANCEL_OLDEST
}

/** Lifecycle state of an active or completed order. */
enum OrderStatus {
    PENDING_STOP,
    RESTING,
    INACTIVE
}

/** Parsed parameters of a PLACE command. */
record PlaceRequest(
        long orderId, String account, String symbol, Side side,
        OrderType type, long price, long qty, long extra, StpPolicy stp) {

    /** Parses a PLACE command from the remaining tokens on a line. */
    static PlaceRequest parse(StringTokenizer tok) {
        return new PlaceRequest(
                Long.parseLong(tok.nextToken()), tok.nextToken(), tok.nextToken(),
                Side.valueOf(tok.nextToken()), OrderType.valueOf(tok.nextToken()),
                Long.parseLong(tok.nextToken()), Long.parseLong(tok.nextToken()),
                Long.parseLong(tok.nextToken()), StpPolicy.valueOf(tok.nextToken()));
    }

    /** Computes full order notional at submission. */
    long notional() {
        return qty * price;
    }

    /** Checks whether submitting this order exceeds the account risk limit. */
    boolean exceedsRisk(RiskManager risk) {
        return type.requiresRiskCheck() && !risk.canReplace(account, 0L, notional());
    }
}

/** Immutable identity and policy attributes fixed when an order is created. */
record OrderHeader(long id, String account, String symbol, Side side, long extra, StpPolicy stp) {
}

/** Executed fill details ready for output formatting. */
record TradeRecord(long seq, String symbol, long buyId, long sellId, long price, long qty) {
    /** Builds a trade record resolving buyer and seller order IDs from aggressor side. */
    static TradeRecord fromMatch(long seq, OrderEntry taker, OrderEntry maker, long fillQty) {
        boolean takerBuys = taker.header.side() == Side.BUY;
        long buyId = takerBuys ? taker.header.id() : maker.header.id();
        long sellId = takerBuys ? maker.header.id() : taker.header.id();
        return new TradeRecord(seq, taker.header.symbol(), buyId, sellId, maker.price, fillQty);
    }
}

/** Trade execution price range produced by a single matching pass. */
record MatchBand(boolean hasTrades, long minPrice, long maxPrice) {
}

/** Global monotonic sequence generator for trade IDs and time priority numbers. */
final class SequenceGenerator {
    private long tradeSeq = 0L;
    private long prioritySeq = 0L;

    /** Allocates the next 1-based global trade sequence number. */
    long nextTradeSeq() {
        return ++tradeSeq;
    }

    /** Allocates the next 1-based global time-priority sequence number. */
    long nextPriority() {
        return ++prioritySeq;
    }
}

/** Account-level pre-trade open notional exposure tracker. */
final class RiskManager {
    private final Map<String, Long> maxNotionals = new HashMap<>();
    private final Map<String, Long> openNotionals = new HashMap<>();

    /** Sets or updates the maximum allowed open notional for an account. */
    void setLimit(String account, long maxNotional) {
        maxNotionals.put(account, maxNotional);
    }

    /** Verifies whether replacing oldNotional with newNotional stays within account cap. */
    boolean canReplace(String account, long oldNotional, long newNotional) {
        Long limit = maxNotionals.get(account);
        if (limit == null) {
            return true;
        }
        long current = openNotionals.getOrDefault(account, 0L);
        return current - oldNotional + newNotional <= limit;
    }

    /** Adjusts an account's open notional exposure by signed delta. */
    void adjustExposure(String account, long delta) {
        if (delta != 0L) {
            openNotionals.merge(account, delta, Long::sum);
        }
    }
}

/** Emits formatted engine events and query responses to the output writer. */
final class EventLogger {
    private final PrintWriter out;

    /** Creates an event logger writing to the supplied output stream. */
    EventLogger(PrintWriter out) {
        this.out = out;
    }

    /** Emits a REJECTED event line. */
    void rejected(long orderId, String reason) {
        out.println("REJECTED " + orderId + " " + reason);
    }

    /** Emits a CANCELLED event line. */
    void cancelled(long orderId, String reason) {
        out.println("CANCELLED " + orderId + " " + reason);
    }

    /** Emits an ERR event line. */
    void error(long orderId, String reason) {
        out.println("ERR " + orderId + " " + reason);
    }

    /** Emits a TRIGGERED stop-limit activation line. */
    void triggered(long orderId) {
        out.println("TRIGGERED " + orderId);
    }

    /** Emits a MODIFIED order acknowledgement line. */
    void modified(long orderId) {
        out.println("MODIFIED " + orderId);
    }

    /** Emits a TRADE execution line. */
    void trade(TradeRecord trade) {
        out.println("TRADE " + trade.seq() + " " + trade.symbol() + " " + trade.buyId()
                + " " + trade.sellId() + " " + trade.price() + " " + trade.qty());
    }

    /** Emits an L2 BOOK snapshot line. */
    void book(String symbol, String bidsStr, String asksStr) {
        out.println("BOOK " + symbol + " BIDS " + bidsStr + " ASKS " + asksStr);
    }

    /** Emits a STATS summary line for a symbol. */
    void stats(String symbol, MarketStats stats, int openOrders, int pendingStops) {
        String lastPx = stats.hasTraded() ? Long.toString(stats.lastTradePrice()) : "NONE";
        out.println("STATS " + symbol + " TRADES " + stats.tradeCount()
                + " VOL " + stats.totalVolume() + " NOTIONAL " + stats.totalNotional()
                + " LAST " + lastPx + " OPEN " + openOrders + " STOPS " + pendingStops);
    }
}

/** Tracks visible slice and hidden iceberg reserve quantities for an order. */
final class IcebergQty {
    private final long displayQty;
    long visible;
    long hidden;

    /** Initializes quantity state with full quantity in visible before resting split. */
    IcebergQty(long initialQty, long displayQty) {
        this.displayQty = displayQty;
        this.visible = initialQty;
    }

    /** Returns combined visible and hidden remaining quantity. */
    long total() {
        return visible + hidden;
    }

    /** Resets quantity to an unsplit total ahead of aggressive matching. */
    void resetUnallocated(long totalQty) {
        this.visible = totalQty;
        this.hidden = 0L;
    }

    /** Partitions resting remainder into visible display slice and hidden reserve. */
    void initResting(OrderType type, long totalQty) {
        splitQuantity(type, displayQty, totalQty);
    }

    /** Shrinks total quantity in place, consuming hidden reserve before visible slice. */
    long reduceInPlace(OrderType type, long newTotalQty) {
        long oldVisible = this.visible;
        splitQuantity(type, oldVisible, newTotalQty);
        return oldVisible - this.visible;
    }

    /** Reloads visible slice from hidden reserve up to displayQty. */
    void replenish() {
        long slice = Math.min(displayQty, this.hidden);
        this.visible = slice;
        this.hidden -= slice;
    }

    private void splitQuantity(OrderType type, long maxVisible, long totalQty) {
        this.visible = type == OrderType.ICEBERG ? Math.min(maxVisible, totalQty) : totalQty;
        this.hidden = totalQty - this.visible;
    }
}

/** Intrusive doubly-linked list node linking a resting order into its price queue. */
final class QueueNode {
    final OrderEntry order;
    PriceQueue queue;
    QueueNode prev;
    QueueNode next;

    /** Binds a queue link node to its owning order entry. */
    QueueNode(OrderEntry order) {
        this.order = order;
    }
}

/** Mutable representation of a pending stop or resting book order. */
final class OrderEntry {
    final OrderHeader header;
    final IcebergQty qty;
    final QueueNode node;
    OrderType workingType;
    OrderStatus status;
    long price;
    long priority;

    /** Constructs an order entry from a parsed PLACE request. */
    OrderEntry(PlaceRequest req, long priority, OrderStatus status) {
        this.header = new OrderHeader(
                req.orderId(), req.account(), req.symbol(), req.side(), req.extra(), req.stp());
        this.qty = new IcebergQty(req.qty(), req.extra());
        this.node = new QueueNode(this);
        this.workingType = req.type();
        this.status = status;
        this.price = req.price();
        this.priority = priority;
    }

    /** Returns remaining open notional value for risk accounting. */
    long openNotional() {
        return qty.total() * price;
    }

    /** Resets price, quantity, type, and priority before re-entering matching. */
    void resetForMatch(OrderType nextType, long nextPrice, long nextQty, long nextPrio) {
        this.workingType = nextType;
        this.status = OrderStatus.INACTIVE;
        this.price = nextPrice;
        this.priority = nextPrio;
        this.qty.resetUnallocated(nextQty);
    }
}

/** FIFO queue of resting orders sharing a single price level. */
final class PriceQueue {
    final long price;
    QueueNode head;
    private QueueNode tail;
    long visibleSum;

    /** Creates an empty FIFO order queue at the given limit price. */
    PriceQueue(long price) {
        this.price = price;
    }

    /** Returns the oldest resting order at this price level, or null if empty. */
    OrderEntry peekFirst() {
        return head == null ? null : head.order;
    }

    /** Appends an order to the tail of this price queue and adds its visible quantity. */
    void enqueue(OrderEntry entry) {
        QueueNode link = entry.node;
        link.queue = this;
        link.prev = tail;
        link.next = null;
        if (tail == null) {
            head = link;
        } else {
            tail.next = link;
        }
        tail = link;
        visibleSum += entry.qty.visible;
    }

    /** Unlinks an order from this queue in O(1) time and subtracts its visible quantity. */
    void detach(OrderEntry entry) {
        QueueNode link = entry.node;
        visibleSum -= entry.qty.visible;
        if (link.prev == null) {
            head = link.next;
        } else {
            link.prev.next = link.next;
        }
        if (link.next == null) {
            tail = link.prev;
        } else {
            link.next.prev = link.prev;
        }
        link.prev = null;
        link.next = null;
        link.queue = null;
    }
}

/** Half-book storing sorted price queues for either bids or asks. */
final class HalfBook {
    private final NavigableMap<Long, PriceQueue> levels;
    int restingCount = 0;

    /** Initializes a sorted half-book ordered best-price-first for the given side. */
    HalfBook(Side side) {
        Comparator<Long> cmp = side == Side.BUY ? Comparator.reverseOrder() : Comparator.naturalOrder();
        this.levels = new TreeMap<>(cmp);
    }

    /** Returns the best-priced queue on this side, or null if empty. */
    PriceQueue bestQueue() {
        Map.Entry<Long, PriceQueue> first = levels.firstEntry();
        return first == null ? null : first.getValue();
    }

    /** Inserts a resting order at the tail of its price queue. */
    void insert(OrderEntry entry) {
        levels.computeIfAbsent(entry.price, PriceQueue::new).enqueue(entry);
        restingCount++;
    }

    /** Removes a resting order and prunes its price queue if empty. */
    void remove(OrderEntry entry) {
        PriceQueue queue = levels.get(entry.price);
        if (queue == null) {
            return;
        }
        queue.detach(entry);
        restingCount--;
        if (queue.head == null) {
            levels.remove(queue.price);
        }
    }

    /** Detaches, replenishes, and re-appends an exhausted iceberg slice at a fresh priority. */
    void cycleIceberg(OrderEntry entry, long newPriority) {
        PriceQueue queue = levels.get(entry.price);
        queue.detach(entry);
        entry.qty.replenish();
        entry.priority = newPriority;
        queue.enqueue(entry);
    }

    /** Formats up to maxDepth price levels into aggregated price:qty pairs. */
    String renderDepth(long maxDepth) {
        StringBuilder out = new StringBuilder();
        long limit = Math.min(maxDepth, levels.size());
        long emitted = 0L;
        for (PriceQueue queue : levels.values()) {
            if (emitted == limit) {
                break;
            }
            if (emitted > 0L) {
                out.append(',');
            }
            out.append(queue.price).append(':').append(queue.visibleSum);
            emitted++;
        }
        return emitted == 0L ? "NONE" : out.toString();
    }

    /** Exposes price queues in price-priority order for non-mutating FOK inspection. */
    Iterable<PriceQueue> queues() {
        return levels.values();
    }
}

/** Price-indexed pending STOP_LIMIT order registry for a single symbol. */
final class PendingStopBook {
    private final NavigableMap<Long, List<OrderEntry>> buyStops = new TreeMap<>();
    private final NavigableMap<Long, List<OrderEntry>> sellStops = new TreeMap<>();
    int totalStops = 0;

    /** Stores a newly accepted STOP_LIMIT order under its stop trigger price. */
    void register(OrderEntry stopOrder) {
        indexFor(stopOrder.header.side())
                .computeIfAbsent(stopOrder.header.extra(), k -> new ArrayList<>())
                .add(stopOrder);
        totalStops++;
    }

    /** Removes a pending STOP_LIMIT order when cancelled by the user. */
    void unregister(OrderEntry stopOrder) {
        NavigableMap<Long, List<OrderEntry>> index = indexFor(stopOrder.header.side());
        long triggerPrice = stopOrder.header.extra();
        List<OrderEntry> bucket = index.get(triggerPrice);
        if (bucket != null && bucket.remove(stopOrder)) {
            totalStops--;
            if (bucket.isEmpty()) {
                index.remove(triggerPrice);
            }
        }
    }

    /** Removes and returns all stops triggered by [minTradePx, maxTradePx] ordered by prio. */
    List<OrderEntry> drainTriggered(long minTradePx, long maxTradePx) {
        List<OrderEntry> activated = new ArrayList<>();
        drainSlice(buyStops.headMap(maxTradePx, true), activated);
        drainSlice(sellStops.tailMap(minTradePx, true), activated);
        if (activated.size() > 1) {
            activated.sort(Comparator.comparingLong(o -> o.priority));
        }
        return activated;
    }

    private NavigableMap<Long, List<OrderEntry>> indexFor(Side side) {
        return side == Side.BUY ? buyStops : sellStops;
    }

    private void drainSlice(NavigableMap<Long, List<OrderEntry>> slice, List<OrderEntry> out) {
        if (slice.isEmpty()) {
            return;
        }
        for (List<OrderEntry> bucket : slice.values()) {
            totalStops -= bucket.size();
            out.addAll(bucket);
        }
        slice.clear();
    }
}

/** Cumulative trade metrics for a single symbol. */
final class MarketStats {
    private long tradeCount = 0L;
    private long totalVolume = 0L;
    private long totalNotional = 0L;
    private long lastTradePrice = 0L;
    private boolean hasTraded = false;

    /** Records an executed trade into cumulative symbol statistics. */
    void onTrade(long execPrice, long fillQty) {
        tradeCount++;
        totalVolume += fillQty;
        totalNotional += execPrice * fillQty;
        lastTradePrice = execPrice;
        hasTraded = true;
    }

    /** Returns total executed trade count. */
    long tradeCount() {
        return tradeCount;
    }

    /** Returns total executed share/contract volume. */
    long totalVolume() {
        return totalVolume;
    }

    /** Returns cumulative executed notional value. */
    long totalNotional() {
        return totalNotional;
    }

    /** Returns most recent execution price. */
    long lastTradePrice() {
        return lastTradePrice;
    }

    /** Returns true if at least one trade has executed on this symbol. */
    boolean hasTraded() {
        return hasTraded;
    }
}

/** Aggregates bid/ask books, pending stops, and statistics for one symbol. */
final class OrderBook {
    final String symbol;
    final HalfBook bids = new HalfBook(Side.BUY);
    final HalfBook asks = new HalfBook(Side.SELL);
    final PendingStopBook stops = new PendingStopBook();
    final MarketStats stats = new MarketStats();

    /** Creates an empty symbol order book. */
    OrderBook(String symbol) {
        this.symbol = symbol;
    }

    /** Selects the bid or ask half-book for the given side. */
    HalfBook half(Side side) {
        return side == Side.BUY ? bids : asks;
    }

    /** Returns combined count of active resting orders across both sides. */
    int openCount() {
        return bids.restingCount + asks.restingCount;
    }
}

/** Read-only pre-check determining whether a FOK order can fill in full without STP abort. */
final class FokInspector {
    private FokInspector() {
    }

    /** Simulates FOK execution across crossing opposite price levels without mutating state. */
    static boolean isFillable(PlaceRequest req, HalfBook opposite) {
        long remaining = req.qty();
        for (PriceQueue queue : opposite.queues()) {
            if (!req.side().crosses(OrderType.FOK, req.price(), queue.price)) {
                return false;
            }
            remaining = inspectQueue(req, queue, remaining);
            if (remaining <= 0L) {
                return remaining == 0L;
            }
        }
        return false;
    }

    private static long inspectQueue(PlaceRequest req, PriceQueue queue, long needed) {
        if (req.stp() == StpPolicy.CANCEL_NEWEST && containsAccount(req.account(), queue)) {
            return fillBeforeSelfOrder(req.account(), queue, needed);
        }
        return fillAcrossWholeQueue(req, queue, needed);
    }

    private static boolean containsAccount(String account, PriceQueue queue) {
        for (QueueNode cur = queue.head; cur != null; cur = cur.next) {
            if (cur.order.header.account().equals(account)) {
                return true;
            }
        }
        return false;
    }

    private static long fillBeforeSelfOrder(String account, PriceQueue queue, long needed) {
        long rem = needed;
        for (QueueNode cur = queue.head; cur != null; cur = cur.next) {
            OrderEntry maker = cur.order;
            if (maker.header.account().equals(account)) {
                return -1L;
            }
            rem -= Math.min(rem, maker.qty.visible);
            if (rem == 0L) {
                return 0L;
            }
        }
        return rem;
    }

    private static long fillAcrossWholeQueue(PlaceRequest req, PriceQueue queue, long needed) {
        long rem = needed;
        for (QueueNode cur = queue.head; cur != null; cur = cur.next) {
            OrderEntry maker = cur.order;
            boolean skipped = req.stp() == StpPolicy.CANCEL_OLDEST
                    && maker.header.account().equals(req.account());
            if (!skipped) {
                rem -= Math.min(rem, maker.qty.total());
                if (rem == 0L) {
                    return 0L;
                }
            }
        }
        return rem;
    }
}

/** Tracks mutable state during a single aggressive order matching pass. */
final class MatchContext {
    final OrderEntry taker;
    final boolean preReserved;
    long remaining;
    boolean abortedByStp = false;
    private boolean executedTrade = false;
    private long minTradePx = Long.MAX_VALUE;
    private long maxTradePx = Long.MIN_VALUE;

    /** Creates matching pass context for an incoming or triggered taker order. */
    MatchContext(OrderEntry taker, long initialQty, boolean preReserved) {
        this.taker = taker;
        this.remaining = initialQty;
        this.preReserved = preReserved;
    }

    /** Records an executed fill against the taker order. */
    void onFill(long fillQty, long execPrice) {
        this.remaining -= fillQty;
        this.executedTrade = true;
        this.minTradePx = Math.min(this.minTradePx, execPrice);
        this.maxTradePx = Math.max(this.maxTradePx, execPrice);
    }

    /** Builds the immutable trade price band summary for stop trigger checks. */
    MatchBand summary() {
        return new MatchBand(executedTrade, minTradePx, maxTradePx);
    }
}

/** Settles post-match taker remainders and exposure adjustments. */
final class RemainderSettler {
    private final RiskManager risk;
    private final Map<Long, OrderEntry> liveOrders;
    private final EventLogger logger;

    /** Creates a post-match taker remainder settler. */
    RemainderSettler(
            RiskManager risk, Map<Long, OrderEntry> liveOrders, EventLogger logger) {
        this.risk = risk;
        this.liveOrders = liveOrders;
        this.logger = logger;
    }

    /** Settles risk exposure and rests or cancels any unfilled taker remainder. */
    void settle(OrderBook book, MatchContext ctx, long filledQty) {
        OrderEntry taker = ctx.taker;
        if (ctx.preReserved && filledQty > 0L) {
            risk.adjustExposure(taker.header.account(), -filledQty * taker.price);
        }
        if (ctx.abortedByStp) {
            if (ctx.preReserved && ctx.remaining > 0L) {
                risk.adjustExposure(taker.header.account(), -ctx.remaining * taker.price);
            }
            return;
        }
        if (ctx.remaining > 0L) {
            restOrCancel(book, taker, ctx.remaining, ctx.preReserved);
        }
    }

    private void restOrCancel(
            OrderBook book, OrderEntry taker, long remaining, boolean preReserved) {
        if (taker.workingType.canRest()) {
            taker.qty.initResting(taker.workingType, remaining);
            taker.status = OrderStatus.RESTING;
            book.half(taker.header.side()).insert(taker);
            liveOrders.put(taker.header.id(), taker);
            if (!preReserved) {
                risk.adjustExposure(taker.header.account(), remaining * taker.price);
            }
        } else if (taker.workingType == OrderType.IOC) {
            logger.cancelled(taker.header.id(), "IOC");
        } else if (taker.workingType == OrderType.MARKET) {
            logger.cancelled(taker.header.id(), "MARKET_UNFILLED");
        }
    }
}

/** Performs price-time matching, STP handling, and BFS stop cascades. */
final class ExecutionPipeline {
    private final SequenceGenerator seq;
    private final RiskManager risk;
    private final Map<Long, OrderEntry> liveOrders;
    private final EventLogger logger;
    private final RemainderSettler settler;

    /** Creates an execution pipeline wired to shared sequence, risk, and live order state. */
    ExecutionPipeline(
            SequenceGenerator seq,
            RiskManager risk,
            Map<Long, OrderEntry> liveOrders,
            EventLogger logger) {
        this.seq = seq;
        this.risk = risk;
        this.liveOrders = liveOrders;
        this.logger = logger;
        this.settler = new RemainderSettler(risk, liveOrders, logger);
    }

    /** Executes an unreserved incoming or modified order and triggers any stop cascade. */
    void processAggressive(OrderBook book, OrderEntry taker, long initialQty) {
        MatchBand band = matchOrder(book, new MatchContext(taker, initialQty, false));
        if (band.hasTrades()) {
            cascadeStops(book, band);
        }
    }

    private void cascadeStops(OrderBook book, MatchBand initialBand) {
        Deque<OrderEntry> fifo = new ArrayDeque<>(
                book.stops.drainTriggered(initialBand.minPrice(), initialBand.maxPrice()));
        while (!fifo.isEmpty()) {
            MatchBand stepBand = activateStop(book, fifo.pollFirst());
            if (stepBand.hasTrades()) {
                fifo.addAll(book.stops.drainTriggered(stepBand.minPrice(), stepBand.maxPrice()));
            }
        }
    }

    private MatchBand activateStop(OrderBook book, OrderEntry stop) {
        liveOrders.remove(stop.header.id());
        logger.triggered(stop.header.id());
        long stopQty = stop.qty.total();
        stop.resetForMatch(OrderType.LIMIT, stop.price, stopQty, seq.nextPriority());
        return matchOrder(book, new MatchContext(stop, stopQty, true));
    }

    private MatchBand matchOrder(OrderBook book, MatchContext ctx) {
        OrderEntry taker = ctx.taker;
        long initialQty = ctx.remaining;
        HalfBook makerSide = book.half(taker.header.side().opposite());
        while (ctx.remaining > 0L && !ctx.abortedByStp) {
            OrderEntry maker = nextCrossingMaker(makerSide, taker);
            if (maker == null) {
                break;
            }
            if (!handleSelfTrade(makerSide, ctx, maker)) {
                executeFill(book, makerSide, ctx, maker);
            }
        }
        settler.settle(book, ctx, initialQty - ctx.remaining);
        return ctx.summary();
    }

    private OrderEntry nextCrossingMaker(HalfBook makerSide, OrderEntry taker) {
        PriceQueue best = makerSide.bestQueue();
        if (best == null || !taker.header.side().crosses(taker.workingType, taker.price, best.price)) {
            return null;
        }
        return best.peekFirst();
    }

    private boolean handleSelfTrade(HalfBook makerSide, MatchContext ctx, OrderEntry maker) {
        OrderEntry taker = ctx.taker;
        if (taker.header.stp() == StpPolicy.NONE
                || !taker.header.account().equals(maker.header.account())) {
            return false;
        }
        if (taker.header.stp() == StpPolicy.CANCEL_NEWEST) {
            logger.cancelled(taker.header.id(), "STP");
            ctx.abortedByStp = true;
            return true;
        }
        makerSide.remove(maker);
        liveOrders.remove(maker.header.id());
        risk.adjustExposure(maker.header.account(), -maker.openNotional());
        maker.status = OrderStatus.INACTIVE;
        logger.cancelled(maker.header.id(), "STP");
        return true;
    }

    private void executeFill(
            OrderBook book, HalfBook makerSide, MatchContext ctx, OrderEntry maker) {
        long fillQty = Math.min(ctx.remaining, maker.qty.visible);
        long execPx = maker.price;
        logger.trade(TradeRecord.fromMatch(seq.nextTradeSeq(), ctx.taker, maker, fillQty));
        book.stats.onTrade(execPx, fillQty);
        ctx.onFill(fillQty, execPx);

        maker.qty.visible -= fillQty;
        maker.node.queue.visibleSum -= fillQty;
        risk.adjustExposure(maker.header.account(), -fillQty * execPx);
        finalizeMaker(makerSide, maker);
    }

    private void finalizeMaker(HalfBook makerSide, OrderEntry maker) {
        if (maker.qty.visible > 0L) {
            return;
        }
        if (maker.qty.hidden > 0L) {
            makerSide.cycleIceberg(maker, seq.nextPriority());
            return;
        }
        makerSide.remove(maker);
        liveOrders.remove(maker.header.id());
        maker.status = OrderStatus.INACTIVE;
    }
}

/** Top-level multi-symbol matching engine coordinating risk, books, and order lifecycle. */
final class MatchingEngine {
    private final SequenceGenerator seq = new SequenceGenerator();
    private final RiskManager risk = new RiskManager();
    private final Map<String, OrderBook> books = new HashMap<>();
    private final Map<Long, OrderEntry> liveOrders = new HashMap<>();
    private final EventLogger logger;
    private final ExecutionPipeline pipeline;

    /** Creates a matching engine emitting events to the given logger. */
    MatchingEngine(EventLogger logger) {
        this.logger = logger;
        this.pipeline = new ExecutionPipeline(seq, risk, liveOrders, logger);
    }

    /** Handles RISK command to configure an account's maximum open notional. */
    void onRisk(String account, long maxNotional) {
        risk.setLimit(account, maxNotional);
    }

    /** Handles BOOK command to emit aggregated L2 visible depth. */
    void onBook(String symbol, long depth) {
        OrderBook book = books.get(symbol);
        if (book == null || depth <= 0L) {
            logger.book(symbol, "NONE", "NONE");
            return;
        }
        logger.book(symbol, book.bids.renderDepth(depth), book.asks.renderDepth(depth));
    }

    /** Handles STATS command to emit symbol trading and book metrics. */
    void onStats(String symbol) {
        OrderBook book = books.get(symbol);
        if (book == null) {
            logger.stats(symbol, new MarketStats(), 0, 0);
            return;
        }
        logger.stats(symbol, book.stats, book.openCount(), book.stops.totalStops);
    }

    /** Handles CANCEL command for active resting orders and pending stop orders. */
    void onCancel(long orderId) {
        OrderEntry entry = liveOrders.remove(orderId);
        if (entry == null) {
            logger.error(orderId, "NOT_FOUND");
            return;
        }
        OrderBook book = books.get(entry.header.symbol());
        if (entry.status == OrderStatus.PENDING_STOP) {
            book.stops.unregister(entry);
        } else {
            book.half(entry.header.side()).remove(entry);
        }
        risk.adjustExposure(entry.header.account(), -entry.openNotional());
        entry.status = OrderStatus.INACTIVE;
        logger.cancelled(orderId, "USER");
    }

    /** Handles PLACE command across all supported order types. */
    void onPlace(PlaceRequest req) {
        if (req.exceedsRisk(risk)) {
            logger.rejected(req.orderId(), "RISK_LIMIT");
            return;
        }
        OrderBook book = books.computeIfAbsent(req.symbol(), OrderBook::new);
        if (req.type() == OrderType.STOP_LIMIT) {
            submitPendingStop(book, req);
            return;
        }
        if (req.type() == OrderType.FOK
                && !FokInspector.isFillable(req, book.half(req.side().opposite()))) {
            logger.rejected(req.orderId(), "FOK_UNFILLABLE");
            return;
        }
        OrderEntry order = new OrderEntry(req, seq.nextPriority(), OrderStatus.INACTIVE);
        pipeline.processAggressive(book, order, req.qty());
    }

    /** Handles MODIFY command for resting LIMIT and ICEBERG orders. */
    void onModify(long orderId, long newPrice, long newQty) {
        OrderEntry entry = liveOrders.get(orderId);
        if (entry == null || entry.status != OrderStatus.RESTING) {
            logger.error(orderId, "NOT_MODIFIABLE");
            return;
        }
        long oldNotional = entry.openNotional();
        long newNotional = newQty * newPrice;
        if (!risk.canReplace(entry.header.account(), oldNotional, newNotional)) {
            logger.rejected(orderId, "RISK_LIMIT");
            return;
        }
        applyModify(entry, oldNotional, newPrice, newQty);
    }

    private void applyModify(OrderEntry entry, long oldNotional, long newPrice, long newQty) {
        logger.modified(entry.header.id());
        risk.adjustExposure(entry.header.account(), -oldNotional);
        if (newPrice == entry.price && newQty <= entry.qty.total()) {
            entry.node.queue.visibleSum -= entry.qty.reduceInPlace(entry.workingType, newQty);
            risk.adjustExposure(entry.header.account(), newQty * newPrice);
            return;
        }
        reenterModifiedOrder(entry, newPrice, newQty);
    }

    private void submitPendingStop(OrderBook book, PlaceRequest req) {
        OrderEntry stop = new OrderEntry(req, seq.nextPriority(), OrderStatus.PENDING_STOP);
        book.stops.register(stop);
        liveOrders.put(stop.header.id(), stop);
        risk.adjustExposure(req.account(), req.notional());
    }

    private void reenterModifiedOrder(OrderEntry entry, long newPrice, long newQty) {
        OrderBook book = books.get(entry.header.symbol());
        book.half(entry.header.side()).remove(entry);
        liveOrders.remove(entry.header.id());
        entry.resetForMatch(entry.workingType, newPrice, newQty, seq.nextPriority());
        pipeline.processAggressive(book, entry, newQty);
    }
}

/** Parses whitespace-delimited protocol lines and dispatches them to the matching engine. */
final class ProtocolReader {
    private final MatchingEngine engine;

    /** Creates a protocol reader dispatching commands into the given engine. */
    ProtocolReader(MatchingEngine engine) {
        this.engine = engine;
    }

    /** Processes one input line; returns false when END is encountered. */
    boolean processLine(String line) {
        StringTokenizer tok = new StringTokenizer(line);
        if (!tok.hasMoreTokens()) {
            return true;
        }
        String verb = tok.nextToken();
        if ("END".equals(verb)) {
            return false;
        }
        dispatchVerb(verb, tok);
        return true;
    }

    private void dispatchVerb(String verb, StringTokenizer tok) {
        switch (verb) {
            case "PLACE" -> engine.onPlace(PlaceRequest.parse(tok));
            case "CANCEL" -> engine.onCancel(Long.parseLong(tok.nextToken()));
            case "MODIFY" -> engine.onModify(
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()),
                    Long.parseLong(tok.nextToken()));
            case "RISK" -> engine.onRisk(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "BOOK" -> engine.onBook(tok.nextToken(), Long.parseLong(tok.nextToken()));
            case "STATS" -> engine.onStats(tok.nextToken());
            default -> throw new IllegalArgumentException("Unknown command: " + verb);
        }
    }
}
