import { readFileSync } from "node:fs";

type Side = "BUY" | "SELL";
type OrderType = "LIMIT" | "MARKET" | "IOC" | "FOK" | "ICEBERG" | "STOP_LIMIT";
type StpMode = "NONE" | "CANCEL_NEWEST" | "CANCEL_OLDEST";

interface OrderCore {
  readonly orderId: bigint;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly stp: StpMode;
}

interface PlaceOrderInput {
  readonly core: OrderCore;
  readonly orderType: OrderType;
  readonly price: bigint;
  readonly qty: bigint;
  readonly extra: bigint;
}

interface ActiveOrder {
  readonly core: OrderCore;
  readonly orderType: OrderType;
  readonly price: bigint;
  rem: bigint;
  readonly displayQty: bigint;
  prio: bigint;
}

interface RestOrderSpec {
  readonly core: OrderCore;
  readonly isIceberg: boolean;
  readonly price: bigint;
  readonly visibleQty: bigint;
  readonly hiddenQty: bigint;
  readonly displayQty: bigint;
  readonly prio: bigint;
}

interface StopOrderSpec {
  readonly price: bigint;
  readonly qty: bigint;
  readonly stopPrice: bigint;
  readonly submissionPrio: bigint;
}

interface PriceLevel {
  readonly sortKey: bigint;
  readonly price: bigint;
  readonly heapPrio: number;
  left: PriceLevel | null;
  right: PriceLevel | null;
  head: RestingOrder | null;
  tail: RestingOrder | null;
  visibleTotal: bigint;
  orderCount: number;
}

interface RestingOrder {
  readonly state: "RESTING";
  readonly core: OrderCore;
  readonly isIceberg: boolean;
  readonly price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  readonly displayQty: bigint;
  prio: bigint;
  readonly level: PriceLevel;
  readonly sideBook: BookSide;
  prev: RestingOrder | null;
  next: RestingOrder | null;
}

interface PendingStopOrder {
  readonly state: "STOP";
  readonly core: OrderCore;
  readonly price: bigint;
  readonly qty: bigint;
  readonly stopPrice: bigint;
  readonly triggerKey: bigint;
  readonly submissionPrio: bigint;
  readonly market: SymbolMarket;
  cancelled: boolean;
}

type TrackedOrder = RestingOrder | PendingStopOrder;

interface SymbolStats {
  tradeCount: bigint;
  totalVol: bigint;
  totalNotional: bigint;
  lastPrice: bigint | null;
}

interface TradeRange {
  minPrice: bigint;
  maxPrice: bigint;
}

interface MatchState {
  range: TradeRange | null;
  aborted: boolean;
}

interface ClearingContext {
  readonly risk: RiskLedger;
  readonly orders: Map<bigint, TrackedOrder>;
  readonly output: string[];
  tradeSeq: bigint;
  prioSeq: bigint;
}

/** Computes a deterministic 32-bit unsigned priority hash for Treap balancing. */
function hashTreapSeed(seed: number): number {
  let h = Math.imul(seed ^ (seed >>> 16), 0x85ebca6b);
  h = Math.imul(h ^ (h >>> 13), 0xc2b2ae35);
  return (h ^ (h >>> 16)) >>> 0;
}

/** Merges two key-partitioned Treap subtrees where all left keys precede right keys. */
function mergeLevels(left: PriceLevel | null, right: PriceLevel | null): PriceLevel | null {
  if (left === null || right === null) return left ?? right;
  if (left.heapPrio > right.heapPrio) {
    left.right = mergeLevels(left.right, right);
    return left;
  }
  right.left = mergeLevels(left, right.left);
  return right;
}

/** Splits a Treap into levels strictly below sortKey and levels at or above sortKey. */
function splitLevels(
  root: PriceLevel | null,
  sortKey: bigint,
): readonly [PriceLevel | null, PriceLevel | null] {
  if (root === null) return [null, null];
  if (root.sortKey < sortKey) {
    const [mid, right] = splitLevels(root.right, sortKey);
    root.right = mid;
    return [root, right];
  }
  const [left, mid] = splitLevels(root.left, sortKey);
  root.left = mid;
  return [left, root];
}

/** Removes a price level matching sortKey from a Treap. */
function deleteLevel(root: PriceLevel | null, sortKey: bigint): PriceLevel | null {
  if (root === null) return null;
  if (sortKey === root.sortKey) return mergeLevels(root.left, root.right);
  if (sortKey < root.sortKey) {
    root.left = deleteLevel(root.left, sortKey);
  } else {
    root.right = deleteLevel(root.right, sortKey);
  }
  return root;
}

/** Visits Treap price levels in ascending sortKey order until visit returns false. */
function traverseLevels(root: PriceLevel | null, visit: (level: PriceLevel) => boolean): boolean {
  if (root === null) return true;
  if (!traverseLevels(root.left, visit)) return false;
  return visit(root) && traverseLevels(root.right, visit);
}

/** Appends a resting order to the back of its price level FIFO list. */
function appendToLevel(level: PriceLevel, order: RestingOrder): void {
  order.prev = level.tail;
  order.next = null;
  if (level.tail !== null) {
    level.tail.next = order;
  } else {
    level.head = order;
  }
  level.tail = order;
  level.visibleTotal += order.visibleQty;
  level.orderCount += 1;
}

/** Unlinks a resting order from its price level FIFO list. */
function unlinkFromLevel(level: PriceLevel, order: RestingOrder): void {
  if (order.prev !== null) {
    order.prev.next = order.next;
  } else {
    level.head = order.next;
  }
  if (order.next !== null) {
    order.next.prev = order.prev;
  } else {
    level.tail = order.prev;
  }
  order.prev = null;
  order.next = null;
  level.visibleTotal -= order.visibleQty;
  level.orderCount -= 1;
}

/** Simulates FOK matching across one price level with exact iceberg FIFO and STP rules. */
function simulateLevelFok(
  level: PriceLevel,
  account: string,
  rem: bigint,
  stp: StpMode,
): bigint | null {
  let firstPassQty = 0n;
  let fullLevelQty = 0n;
  for (let ord = level.head; ord !== null; ord = ord.next) {
    if (ord.core.account === account && stp !== "NONE") {
      if (stp === "CANCEL_NEWEST") return null;
      continue;
    }
    firstPassQty += ord.visibleQty;
    fullLevelQty += ord.visibleQty + ord.hiddenQty;
    if (firstPassQty >= rem) return 0n;
  }
  return rem - fullLevelQty;
}

/** Replenishes an exhausted iceberg order or removes a fully filled resting order. */
function settleExhaustedMaker(ctx: ClearingContext, resting: RestingOrder): void {
  if (resting.hiddenQty > 0n) {
    const slice = resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
    unlinkFromLevel(resting.level, resting);
    resting.visibleQty = slice;
    resting.hiddenQty -= slice;
    resting.prio = ++ctx.prioSeq;
    appendToLevel(resting.level, resting);
    return;
  }
  resting.sideBook.removeOrder(resting);
  ctx.orders.delete(resting.core.orderId);
}

/** Executes a single trade slice between an incoming order and the front maker order. */
function executeMakerFill(
  ctx: ClearingContext,
  market: SymbolMarket,
  incoming: ActiveOrder,
  resting: RestingOrder,
): bigint {
  const fillQty = incoming.rem < resting.visibleQty ? incoming.rem : resting.visibleQty;
  const execPrice = resting.price;
  const seq = ++ctx.tradeSeq;
  const [buyId, sellId] =
    incoming.core.side === "BUY"
      ? [incoming.core.orderId, resting.core.orderId]
      : [resting.core.orderId, incoming.core.orderId];
  ctx.output.push(`TRADE ${seq} ${market.symbol} ${buyId} ${sellId} ${execPrice} ${fillQty}`);
  incoming.rem -= fillQty;
  resting.visibleQty -= fillQty;
  resting.level.visibleTotal -= fillQty;
  ctx.risk.adjustExposure(resting.core.account, -(fillQty * execPrice));
  if (resting.visibleQty === 0n) {
    settleExhaustedMaker(ctx, resting);
  }
  return fillQty;
}

/** Handles post-match unfilled quantity according to order type semantics. */
function restUnfilledOrder(
  ctx: ClearingContext,
  market: SymbolMarket,
  order: ActiveOrder,
): void {
  if (order.orderType === "IOC") {
    ctx.output.push(`CANCELLED ${order.core.orderId} IOC`);
    return;
  }
  if (order.orderType === "MARKET") {
    ctx.output.push(`CANCELLED ${order.core.orderId} MARKET_UNFILLED`);
    return;
  }
  const isIceberg = order.orderType === "ICEBERG";
  const vis = isIceberg && order.displayQty < order.rem ? order.displayQty : order.rem;
  const resting = market.sideFor(order.core.side).addOrder({
    core: order.core,
    isIceberg,
    price: order.price,
    visibleQty: vis,
    hiddenQty: order.rem - vis,
    displayQty: order.displayQty,
    prio: order.prio,
  });
  ctx.orders.set(order.core.orderId, resting);
  ctx.risk.adjustExposure(order.core.account, order.rem * order.price);
}

/** Tracks per-account notional risk caps and active open notional exposure. */
class RiskLedger {
  private readonly limits = new Map<string, bigint>();
  private readonly exposures = new Map<string, bigint>();

  /** Configures or updates the maximum open notional cap for an account. */
  public setLimit(account: string, maxNotional: bigint): void {
    this.limits.set(account, maxNotional);
  }

  /** Checks pre-trade risk limit for resting-eligible order types (LIMIT, ICEBERG, STOP_LIMIT). */
  public exceedsPlacementLimit(account: string, orderType: OrderType, notional: bigint): boolean {
    if (orderType === "MARKET" || orderType === "IOC" || orderType === "FOK") return false;
    return this.exceedsLimit(account, notional);
  }

  /** Returns true when adding deltaNotional would breach the account's configured risk cap. */
  public exceedsLimit(account: string, deltaNotional: bigint): boolean {
    const limit = this.limits.get(account);
    if (limit === undefined) return false;
    const current = this.exposures.get(account) ?? 0n;
    return current + deltaNotional > limit;
  }

  /** Adjusts an account's open notional exposure by a signed delta. */
  public adjustExposure(account: string, deltaNotional: bigint): void {
    const next = (this.exposures.get(account) ?? 0n) + deltaNotional;
    if (next === 0n) {
      this.exposures.delete(account);
    } else {
      this.exposures.set(account, next);
    }
  }
}

/** Binary min-heap of pending STOP_LIMIT orders keyed by signed trigger price. */
class StopHeap {
  private readonly items: PendingStopOrder[] = [];
  public activeCount: number = 0;

  /** Inserts a newly submitted pending stop order into the heap. */
  public push(order: PendingStopOrder): void {
    this.items.push(order);
    this.activeCount += 1;
    this.siftUp(this.items.length - 1);
  }

  /** Marks a pending stop order inactive for lazy heap removal. */
  public cancel(order: PendingStopOrder): void {
    order.cancelled = true;
    this.activeCount -= 1;
  }

  /** Pops all active stop orders whose triggerKey is at or below thresholdKey. */
  public popTriggered(thresholdKey: bigint, out: PendingStopOrder[]): void {
    while (this.items.length > 0) {
      const top = this.items[0];
      if (top.cancelled) {
        this.popRoot();
        continue;
      }
      if (top.triggerKey > thresholdKey) break;
      this.popRoot();
      this.activeCount -= 1;
      out.push(top);
    }
  }

  private popRoot(): void {
    const last = this.items.pop();
    if (last !== undefined && this.items.length > 0) {
      this.items[0] = last;
      this.siftDown(0);
    }
  }

  private siftUp(startIdx: number): void {
    let idx = startIdx;
    const moving = this.items[idx];
    while (idx > 0) {
      const parentIdx = (idx - 1) >> 1;
      if (moving.triggerKey >= this.items[parentIdx].triggerKey) break;
      this.items[idx] = this.items[parentIdx];
      idx = parentIdx;
    }
    this.items[idx] = moving;
  }

  private siftDown(startIdx: number): void {
    let idx = startIdx;
    const half = this.items.length >> 1;
    const moving = this.items[idx];
    while (idx < half) {
      const left = (idx << 1) + 1;
      const right = left + 1;
      const bestChild =
        right < this.items.length && this.items[right].triggerKey < this.items[left].triggerKey
          ? right
          : left;
      if (moving.triggerKey <= this.items[bestChild].triggerKey) break;
      this.items[idx] = this.items[bestChild];
      idx = bestChild;
    }
    this.items[idx] = moving;
  }
}

/** Represents one side (BIDS or ASKS) of an order book using a price-level Treap and FIFO lists. */
class BookSide {
  private readonly sign: bigint;
  private readonly levels = new Map<bigint, PriceLevel>();
  private root: PriceLevel | null = null;
  private best: PriceLevel | null = null;
  private seed: number = 1;
  public count: number = 0;

  /** Creates a book side with sign -1n for descending BIDS or 1n for ascending ASKS. */
  public constructor(sign: bigint) {
    this.sign = sign;
  }

  /** Returns the front resting order if its price crosses the incoming order's limit price. */
  public peekCrossingOrder(limitPrice: bigint, isMarket: boolean): RestingOrder | null {
    if (this.best === null) return null;
    if (!isMarket && this.best.sortKey > limitPrice * this.sign) return null;
    return this.best.head;
  }

  /** Adds a resting order at its limit price level and returns the linked order record. */
  public addOrder(spec: RestOrderSpec): RestingOrder {
    const level = this.getOrCreateLevel(spec.price);
    const resting: RestingOrder = {
      state: "RESTING",
      core: spec.core,
      isIceberg: spec.isIceberg,
      price: spec.price,
      visibleQty: spec.visibleQty,
      hiddenQty: spec.hiddenQty,
      displayQty: spec.displayQty,
      prio: spec.prio,
      level,
      sideBook: this,
      prev: null,
      next: null,
    };
    appendToLevel(level, resting);
    this.count += 1;
    return resting;
  }

  /** Removes a resting order from its price level and prunes empty levels. */
  public removeOrder(order: RestingOrder): void {
    const level = order.level;
    unlinkFromLevel(level, order);
    this.count -= 1;
    if (level.orderCount === 0) {
      this.levels.delete(level.price);
      this.root = deleteLevel(this.root, level.sortKey);
      if (this.best === level) {
        this.best = this.findMinLevel();
      }
    }
  }

  /** Simulates whether an incoming FOK order can fill its full quantity on this side. */
  public canFillFok(account: string, limitPrice: bigint, qty: bigint, stp: StpMode): boolean {
    const maxSortKey = limitPrice * this.sign;
    let rem = qty;
    traverseLevels(this.root, (level: PriceLevel): boolean => {
      if (level.sortKey > maxSortKey) return false;
      const nextRem = simulateLevelFok(level, account, rem, stp);
      if (nextRem !== null) rem = nextRem;
      return nextRem !== null && rem > 0n;
    });
    return rem <= 0n;
  }

  /** Formats aggregated visible liquidity up to depth price levels. */
  public formatDepth(depth: bigint): string {
    if (depth <= 0n || this.root === null) return "NONE";
    const parts: string[] = [];
    let count = 0n;
    traverseLevels(this.root, (level: PriceLevel): boolean => {
      parts.push(`${level.price}:${level.visibleTotal}`);
      count += 1n;
      return count < depth;
    });
    return parts.length > 0 ? parts.join(",") : "NONE";
  }

  private getOrCreateLevel(price: bigint): PriceLevel {
    const existing = this.levels.get(price);
    if (existing !== undefined) return existing;
    const sortKey = price * this.sign;
    const level: PriceLevel = {
      sortKey,
      price,
      heapPrio: hashTreapSeed(this.seed++),
      left: null,
      right: null,
      head: null,
      tail: null,
      visibleTotal: 0n,
      orderCount: 0,
    };
    this.levels.set(price, level);
    const [left, right] = splitLevels(this.root, sortKey);
    this.root = mergeLevels(mergeLevels(left, level), right);
    if (this.best === null || sortKey < this.best.sortKey) {
      this.best = level;
    }
    return level;
  }

  private findMinLevel(): PriceLevel | null {
    let curr = this.root;
    while (curr !== null && curr.left !== null) {
      curr = curr.left;
    }
    return curr;
  }
}

/** Holds resting sides, pending stop heaps, and cumulative trade metrics for one symbol. */
class SymbolMarket {
  public readonly symbol: string;
  public readonly bids = new BookSide(-1n);
  public readonly asks = new BookSide(1n);
  private readonly buyStops = new StopHeap();
  private readonly sellStops = new StopHeap();
  private readonly stats: SymbolStats = {
    tradeCount: 0n,
    totalVol: 0n,
    totalNotional: 0n,
    lastPrice: null,
  };

  /** Creates a market state container for the given symbol. */
  public constructor(symbol: string) {
    this.symbol = symbol;
  }

  /** Returns the resting book side corresponding to side. */
  public sideFor(side: Side): BookSide {
    return side === "BUY" ? this.bids : this.asks;
  }

  /** Returns the opposite resting book side for matching an incoming side. */
  public oppositeSide(side: Side): BookSide {
    return side === "BUY" ? this.asks : this.bids;
  }

  /** Stores a pending STOP_LIMIT order in the symbol's stop heap. */
  public addStop(core: OrderCore, spec: StopOrderSpec): PendingStopOrder {
    const isBuy = core.side === "BUY";
    const stop: PendingStopOrder = {
      state: "STOP",
      core,
      price: spec.price,
      qty: spec.qty,
      stopPrice: spec.stopPrice,
      triggerKey: isBuy ? spec.stopPrice : -spec.stopPrice,
      submissionPrio: spec.submissionPrio,
      market: this,
      cancelled: false,
    };
    (isBuy ? this.buyStops : this.sellStops).push(stop);
    return stop;
  }

  /** Marks a pending STOP_LIMIT order cancelled on its side's stop heap. */
  public cancelStop(stop: PendingStopOrder): void {
    (stop.core.side === "BUY" ? this.buyStops : this.sellStops).cancel(stop);
  }

  /** Pops and sorts newly triggered pending stops for a trade price range. */
  public popTriggeredStops(range: TradeRange): PendingStopOrder[] {
    const batch: PendingStopOrder[] = [];
    this.buyStops.popTriggered(range.maxPrice, batch);
    this.sellStops.popTriggered(-range.minPrice, batch);
    if (batch.length > 1) {
      batch.sort((a, b) => (a.submissionPrio < b.submissionPrio ? -1 : 1));
    }
    return batch;
  }

  /** Checks whether an incoming FOK order can completely fill against the opposite book side. */
  public canFillFok(req: PlaceOrderInput): boolean {
    return this.oppositeSide(req.core.side).canFillFok(req.core.account, req.price, req.qty, req.core.stp);
  }

  /** Updates symbol trade statistics and expands the current matching step's trade range. */
  public recordTrade(execPrice: bigint, fillQty: bigint, prevRange: TradeRange | null): TradeRange {
    this.stats.tradeCount += 1n;
    this.stats.totalVol += fillQty;
    this.stats.totalNotional += fillQty * execPrice;
    this.stats.lastPrice = execPrice;
    if (prevRange === null) {
      return { minPrice: execPrice, maxPrice: execPrice };
    }
    if (execPrice < prevRange.minPrice) prevRange.minPrice = execPrice;
    if (execPrice > prevRange.maxPrice) prevRange.maxPrice = execPrice;
    return prevRange;
  }

  /** Formats the BOOK query response line for this symbol. */
  public formatBook(depth: bigint): string {
    return `BOOK ${this.symbol} BIDS ${this.bids.formatDepth(depth)} ASKS ${this.asks.formatDepth(depth)}`;
  }

  /** Formats the STATS query response line for this symbol. */
  public formatStats(): string {
    const lastStr = this.stats.lastPrice === null ? "NONE" : this.stats.lastPrice.toString();
    const openCount = this.bids.count + this.asks.count;
    const stopCount = this.buyStops.activeCount + this.sellStops.activeCount;
    return `STATS ${this.symbol} TRADES ${this.stats.tradeCount} VOL ${this.stats.totalVol} NOTIONAL ${this.stats.totalNotional} LAST ${lastStr} OPEN ${openCount} STOPS ${stopCount}`;
  }
}

/** Executes continuous price-time matching, order modifications, and BFS stop cascades. */
class OrderMatcher {
  private readonly ctx: ClearingContext;

  /** Creates an order matcher bound to the shared clearing context. */
  public constructor(ctx: ClearingContext) {
    this.ctx = ctx;
  }

  /** Submits a validated STOP_LIMIT order into pending stops and records notional exposure. */
  public submitStop(market: SymbolMarket, req: PlaceOrderInput): void {
    const stop = market.addStop(req.core, {
      price: req.price,
      qty: req.qty,
      stopPrice: req.extra,
      submissionPrio: ++this.ctx.prioSeq,
    });
    this.ctx.orders.set(req.core.orderId, stop);
    this.ctx.risk.adjustExposure(req.core.account, req.qty * req.price);
  }

  /** Applies an accepted MODIFY either in-place (preserving priority) or via aggressive rematch. */
  public applyModify(
    market: SymbolMarket,
    resting: RestingOrder,
    newPrice: bigint,
    newQty: bigint,
  ): void {
    const oldTotal = resting.visibleQty + resting.hiddenQty;
    if (newPrice === resting.price && newQty <= oldTotal) {
      const newVis = resting.isIceberg && resting.visibleQty < newQty ? resting.visibleQty : newQty;
      resting.level.visibleTotal += newVis - resting.visibleQty;
      resting.visibleQty = newVis;
      resting.hiddenQty = newQty - newVis;
      this.ctx.risk.adjustExposure(resting.core.account, newQty * newPrice);
      return;
    }
    resting.sideBook.removeOrder(resting);
    this.ctx.orders.delete(resting.core.orderId);
    this.processWithCascade(market, {
      core: resting.core,
      orderType: resting.isIceberg ? "ICEBERG" : "LIMIT",
      price: newPrice,
      rem: newQty,
      displayQty: resting.displayQty,
      prio: 0n,
    });
  }

  /** Matches an active order, rests any remainder, and runs BFS STOP_LIMIT cascades. */
  public processWithCascade(market: SymbolMarket, order: ActiveOrder): void {
    const initialRange = this.matchAndRest(market, order);
    if (initialRange === null) return;
    const queue: PendingStopOrder[] = [];
    this.enqueueTriggeredStops(market, initialRange, queue);
    for (let head = 0; head < queue.length; head += 1) {
      const nextRange = this.activateStop(market, queue[head]);
      if (nextRange !== null) {
        this.enqueueTriggeredStops(market, nextRange, queue);
      }
    }
  }

  private enqueueTriggeredStops(
    market: SymbolMarket,
    range: TradeRange,
    queue: PendingStopOrder[],
  ): void {
    for (const stop of market.popTriggeredStops(range)) {
      this.ctx.orders.delete(stop.core.orderId);
      queue.push(stop);
    }
  }

  private activateStop(market: SymbolMarket, stop: PendingStopOrder): TradeRange | null {
    this.ctx.output.push(`TRIGGERED ${stop.core.orderId}`);
    this.ctx.risk.adjustExposure(stop.core.account, -(stop.qty * stop.price));
    return this.matchAndRest(market, {
      core: stop.core,
      orderType: "LIMIT",
      price: stop.price,
      rem: stop.qty,
      displayQty: 0n,
      prio: 0n,
    });
  }

  private matchAndRest(market: SymbolMarket, order: ActiveOrder): TradeRange | null {
    order.prio = ++this.ctx.prioSeq;
    const oppSide = market.oppositeSide(order.core.side);
    const state: MatchState = { range: null, aborted: false };
    while (order.rem > 0n) {
      if (!this.stepMatch(market, oppSide, order, state)) break;
    }
    if (order.rem > 0n && !state.aborted) {
      restUnfilledOrder(this.ctx, market, order);
    }
    return state.range;
  }

  private stepMatch(
    market: SymbolMarket,
    oppSide: BookSide,
    order: ActiveOrder,
    state: MatchState,
  ): boolean {
    const resting = oppSide.peekCrossingOrder(order.price, order.orderType === "MARKET");
    if (resting === null) return false;
    if (resting.core.account === order.core.account && order.core.stp !== "NONE") {
      state.aborted = this.resolveStp(order, resting);
      return !state.aborted;
    }
    const execPrice = resting.price;
    const fillQty = executeMakerFill(this.ctx, market, order, resting);
    state.range = market.recordTrade(execPrice, fillQty, state.range);
    return true;
  }

  private resolveStp(incoming: ActiveOrder, resting: RestingOrder): boolean {
    if (incoming.core.stp === "CANCEL_NEWEST") {
      this.ctx.output.push(`CANCELLED ${incoming.core.orderId} STP`);
      incoming.rem = 0n;
      return true;
    }
    const released = (resting.visibleQty + resting.hiddenQty) * resting.price;
    resting.sideBook.removeOrder(resting);
    this.ctx.orders.delete(resting.core.orderId);
    this.ctx.risk.adjustExposure(resting.core.account, -released);
    this.ctx.output.push(`CANCELLED ${resting.core.orderId} STP`);
    return false;
  }
}

/** Coordinates multi-symbol markets, pre-trade risk gates, order lifecycle, and output flushing. */
class ExchangeEngine {
  private readonly ctx: ClearingContext;
  private readonly matcher: OrderMatcher;
  private readonly markets = new Map<string, SymbolMarket>();

  /** Creates an exchange engine with empty books, risk ledger, and global sequence counters. */
  public constructor() {
    this.ctx = {
      risk: new RiskLedger(),
      orders: new Map<bigint, TrackedOrder>(),
      output: [],
      tradeSeq: 0n,
      prioSeq: 0n,
    };
    this.matcher = new OrderMatcher(this.ctx);
  }

  /** Updates an account's open notional exposure limit. */
  public setRisk(account: string, maxNotional: bigint): void {
    this.ctx.risk.setLimit(account, maxNotional);
  }

  /** Evaluates risk and FOK gates, then submits or matches a newly placed order. */
  public placeOrder(req: PlaceOrderInput): void {
    if (this.ctx.risk.exceedsPlacementLimit(req.core.account, req.orderType, req.qty * req.price)) {
      this.ctx.output.push(`REJECTED ${req.core.orderId} RISK_LIMIT`);
      return;
    }
    if (req.orderType === "FOK" && !this.canFillSymbolFok(req)) {
      this.ctx.output.push(`REJECTED ${req.core.orderId} FOK_UNFILLABLE`);
      return;
    }
    const market = this.getOrCreateMarket(req.core.symbol);
    if (req.orderType === "STOP_LIMIT") {
      this.matcher.submitStop(market, req);
      return;
    }
    this.matcher.processWithCascade(market, {
      core: req.core,
      orderType: req.orderType,
      price: req.price,
      rem: req.qty,
      displayQty: req.orderType === "ICEBERG" ? req.extra : 0n,
      prio: 0n,
    });
  }

  /** Cancels an active resting order or pending STOP_LIMIT order by ID. */
  public cancelOrder(orderId: bigint): void {
    const tracked = this.ctx.orders.get(orderId);
    if (tracked === undefined) {
      this.ctx.output.push(`ERR ${orderId} NOT_FOUND`);
      return;
    }
    this.ctx.orders.delete(orderId);
    if (tracked.state === "STOP") {
      tracked.market.cancelStop(tracked);
      this.ctx.risk.adjustExposure(tracked.core.account, -(tracked.qty * tracked.price));
    } else {
      const released = (tracked.visibleQty + tracked.hiddenQty) * tracked.price;
      tracked.sideBook.removeOrder(tracked);
      this.ctx.risk.adjustExposure(tracked.core.account, -released);
    }
    this.ctx.output.push(`CANCELLED ${orderId} USER`);
  }

  /** Modifies price and/or quantity of an active resting LIMIT or ICEBERG order. */
  public modifyOrder(orderId: bigint, newPrice: bigint, newQty: bigint): void {
    const resting = this.findModifiableOrder(orderId, newPrice, newQty);
    if (resting === null) {
      this.ctx.output.push(`ERR ${orderId} NOT_MODIFIABLE`);
      return;
    }
    const oldNotional = (resting.visibleQty + resting.hiddenQty) * resting.price;
    const newNotional = newQty * newPrice;
    if (this.ctx.risk.exceedsLimit(resting.core.account, newNotional - oldNotional)) {
      this.ctx.output.push(`REJECTED ${orderId} RISK_LIMIT`);
      return;
    }
    this.ctx.output.push(`MODIFIED ${orderId}`);
    this.ctx.risk.adjustExposure(resting.core.account, -oldNotional);
    const market = this.getOrCreateMarket(resting.core.symbol);
    this.matcher.applyModify(market, resting, newPrice, newQty);
  }

  /** Appends a read-only L2 BOOK snapshot for symbol without mutating market state. */
  public writeBook(symbol: string, depth: bigint): void {
    const market = depth > 0n ? this.markets.get(symbol) : undefined;
    const line =
      market !== undefined ? market.formatBook(depth) : `BOOK ${symbol} BIDS NONE ASKS NONE`;
    this.ctx.output.push(line);
  }

  /** Appends a read-only STATS snapshot for symbol without mutating market state. */
  public writeStats(symbol: string): void {
    const market = this.markets.get(symbol);
    const line =
      market !== undefined
        ? market.formatStats()
        : `STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`;
    this.ctx.output.push(line);
  }

  /** Flushes buffered output lines to stdout when exceeding minBatchSize. */
  public flushOutput(minBatchSize: number): void {
    if (this.ctx.output.length === 0 || this.ctx.output.length < minBatchSize) return;
    process.stdout.write(`${this.ctx.output.join("\n")}\n`);
    this.ctx.output.length = 0;
  }

  private canFillSymbolFok(req: PlaceOrderInput): boolean {
    const market = this.markets.get(req.core.symbol);
    return market !== undefined && market.canFillFok(req);
  }

  private findModifiableOrder(orderId: bigint, newPrice: bigint, newQty: bigint): RestingOrder | null {
    if (newPrice < 1n || newQty < 1n) return null;
    const tracked = this.ctx.orders.get(orderId);
    if (tracked === undefined || tracked.state !== "RESTING") return null;
    return tracked;
  }

  private getOrCreateMarket(symbol: string): SymbolMarket {
    const existing = this.markets.get(symbol);
    if (existing !== undefined) return existing;
    const created = new SymbolMarket(symbol);
    this.markets.set(symbol, created);
    return created;
  }
}

/** Dispatches mutating order/risk commands (RISK, PLACE, CANCEL, MODIFY) to ExchangeEngine. */
function dispatchOrderMutation(engine: ExchangeEngine, cmd: string, tokens: readonly string[]): void {
  if (cmd === "PLACE") {
    engine.placeOrder({
      core: {
        orderId: BigInt(tokens[1]),
        account: tokens[2],
        symbol: tokens[3],
        side: tokens[4] as Side,
        stp: tokens[9] as StpMode,
      },
      orderType: tokens[5] as OrderType,
      price: BigInt(tokens[6]),
      qty: BigInt(tokens[7]),
      extra: BigInt(tokens[8]),
    });
    return;
  }
  if (cmd === "CANCEL") {
    engine.cancelOrder(BigInt(tokens[1]));
    return;
  }
  if (cmd === "MODIFY") {
    engine.modifyOrder(BigInt(tokens[1]), BigInt(tokens[2]), BigInt(tokens[3]));
    return;
  }
  if (cmd === "RISK") {
    engine.setRisk(tokens[1], BigInt(tokens[2]));
  }
}

/** Routes a tokenized command line; returns false when END is encountered. */
function dispatchCommandLine(engine: ExchangeEngine, tokens: readonly string[]): boolean {
  const cmd = tokens[0];
  if (cmd === "END") return false;
  if (cmd === "BOOK") {
    engine.writeBook(tokens[1], BigInt(tokens[2]));
    return true;
  }
  if (cmd === "STATS") {
    engine.writeStats(tokens[1]);
    return true;
  }
  dispatchOrderMutation(engine, cmd, tokens);
  return true;
}

/** Streams stdin command lines through ExchangeEngine until END or EOF. */
function runCli(): void {
  const raw = readFileSync(0, "utf8");
  const engine = new ExchangeEngine();
  let cursor = 0;
  while (cursor < raw.length) {
    const nl = raw.indexOf("\n", cursor);
    const end = nl === -1 ? raw.length : nl;
    const trimmed = raw.slice(cursor, end).trim();
    cursor = end + 1;
    if (trimmed.length === 0) continue;
    if (!dispatchCommandLine(engine, trimmed.split(/\s+/))) break;
    engine.flushOutput(4096);
  }
  engine.flushOutput(1);
}

runCli();
