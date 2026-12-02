# Blinded Neutral 3rd-Party Judging Packet

## Model: `gemini-carbon-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3104.4 ms | **Stress Time:** 376.7 ms
- **Single-File Compliant:** True

```typescript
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
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2796.2 ms | **Stress Time:** 398.8 ms
- **Single-File Compliant:** True

```typescript
import * as fs from 'node:fs';

type Side = 'BUY' | 'SELL';
type OrderType = 'LIMIT' | 'MARKET' | 'IOC' | 'FOK' | 'ICEBERG' | 'STOP_LIMIT';
type StpMode = 'NONE' | 'CANCEL_NEWEST' | 'CANCEL_OLDEST';
type OrderState = 'RESTING' | 'PENDING_STOP' | 'CLOSED';

interface Order {
  orderId: bigint;
  account: string;
  symbol: string;
  side: Side;
  type: OrderType;
  price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  displayQty: bigint;
  stopPrice: bigint;
  stp: StpMode;
  prio: bigint;
  state: OrderState;
  prev: Order | null;
  next: Order | null;
}

class PriceLevel {
  price: bigint;
  totalVisibleQty: bigint = 0n;
  head: Order | null = null;
  tail: Order | null = null;

  constructor(price: bigint) {
    this.price = price;
  }

  pushBack(order: Order): void {
    order.prev = this.tail;
    order.next = null;
    if (this.tail !== null) {
      this.tail.next = order;
    } else {
      this.head = order;
    }
    this.tail = order;
    this.totalVisibleQty += order.visibleQty;
  }

  remove(order: Order): void {
    if (order.prev !== null) {
      order.prev.next = order.next;
    } else {
      this.head = order.next;
    }
    if (order.next !== null) {
      order.next.prev = order.prev;
    } else {
      this.tail = order.prev;
    }
    order.prev = null;
    order.next = null;
    this.totalVisibleQty -= order.visibleQty;
  }

  isEmpty(): boolean {
    return this.head === null;
  }
}

class BinaryHeap<T> {
  private items: T[] = [];
  private compare: (a: T, b: T) => number;

  constructor(compare: (a: T, b: T) => number) {
    this.compare = compare;
  }

  push(item: T): void {
    this.items.push(item);
    this.siftUp(this.items.length - 1);
  }

  peek(): T | undefined {
    return this.items[0];
  }

  pop(): T | undefined {
    const n = this.items.length;
    if (n === 0) return undefined;
    const top = this.items[0];
    const last = this.items.pop()!;
    if (n > 1) {
      this.items[0] = last;
      this.siftDown(0);
    }
    return top;
  }

  size(): number {
    return this.items.length;
  }

  private siftUp(idx: number): void {
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      if (this.compare(this.items[idx], this.items[parent]) < 0) {
        const tmp = this.items[idx];
        this.items[idx] = this.items[parent];
        this.items[parent] = tmp;
        idx = parent;
      } else {
        break;
      }
    }
  }

  private siftDown(idx: number): void {
    const n = this.items.length;
    while (true) {
      let smallest = idx;
      const left = (idx << 1) + 1;
      const right = left + 1;
      if (left < n && this.compare(this.items[left], this.items[smallest]) < 0) {
        smallest = left;
      }
      if (right < n && this.compare(this.items[right], this.items[smallest]) < 0) {
        smallest = right;
      }
      if (smallest !== idx) {
        const tmp = this.items[idx];
        this.items[idx] = this.items[smallest];
        this.items[smallest] = tmp;
        idx = smallest;
      } else {
        break;
      }
    }
  }
}

class BookSide {
  isBuy: boolean;
  levels: Map<bigint, PriceLevel> = new Map();
  inHeap: Set<bigint> = new Set();
  heap: BinaryHeap<bigint>;

  constructor(isBuy: boolean) {
    this.isBuy = isBuy;
    if (isBuy) {
      this.heap = new BinaryHeap<bigint>((a, b) => (a > b ? -1 : a < b ? 1 : 0));
    } else {
      this.heap = new BinaryHeap<bigint>((a, b) => (a < b ? -1 : a > b ? 1 : 0));
    }
  }

  addOrder(order: Order): void {
    let level = this.levels.get(order.price);
    if (level === undefined) {
      level = new PriceLevel(order.price);
      this.levels.set(order.price, level);
    }
    level.pushBack(order);
    if (!this.inHeap.has(order.price)) {
      this.inHeap.add(order.price);
      this.heap.push(order.price);
    }
  }

  removeOrder(order: Order): void {
    const level = this.levels.get(order.price);
    if (level !== undefined) {
      level.remove(order);
      if (level.isEmpty()) {
        this.levels.delete(order.price);
      }
    }
  }

  bestLevel(): PriceLevel | undefined {
    while (this.heap.size() > 0) {
      const topPrice = this.heap.peek()!;
      const level = this.levels.get(topPrice);
      if (level !== undefined && !level.isEmpty()) {
        return level;
      }
      this.heap.pop();
      this.inHeap.delete(topPrice);
    }
    return undefined;
  }

  topLevels(depth: number): PriceLevel[] {
    if (depth <= 0) return [];
    const popped: bigint[] = [];
    const result: PriceLevel[] = [];
    while (result.length < depth && this.heap.size() > 0) {
      const topPrice = this.heap.pop()!;
      this.inHeap.delete(topPrice);
      const level = this.levels.get(topPrice);
      if (level !== undefined && !level.isEmpty()) {
        result.push(level);
        popped.push(topPrice);
      }
    }
    for (let i = 0; i < popped.length; i++) {
      const px = popped[i];
      this.inHeap.add(px);
      this.heap.push(px);
    }
    return result;
  }
}

class SymbolBook {
  symbol: string;
  bids: BookSide = new BookSide(true);
  asks: BookSide = new BookSide(false);

  // BUY stops trigger iff stop_price <= max_px -> min-heap by stop_price
  buyStops: BinaryHeap<Order> = new BinaryHeap<Order>((a, b) =>
    a.stopPrice < b.stopPrice ? -1 : a.stopPrice > b.stopPrice ? 1 : a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0
  );
  // SELL stops trigger iff stop_price >= min_px -> max-heap by stop_price
  sellStops: BinaryHeap<Order> = new BinaryHeap<Order>((a, b) =>
    a.stopPrice > b.stopPrice ? -1 : a.stopPrice < b.stopPrice ? 1 : a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0
  );

  tradeCount: bigint = 0n;
  totalVol: bigint = 0n;
  totalNotional: bigint = 0n;
  lastTradePrice: bigint | null = null;
  restingCount: number = 0;
  pendingStopCount: number = 0;

  constructor(symbol: string) {
    this.symbol = symbol;
  }
}

interface AccountRisk {
  maxNotional: bigint | null;
  openNotional: bigint;
}

interface MatchResult {
  traded: boolean;
  minPx: bigint;
  maxPx: bigint;
  cancelledByStpNewest: boolean;
  rem: bigint;
}

class MatchingEngine {
  private tradeSeq: bigint = 0n;
  private prioSeq: bigint = 0n;
  private accounts: Map<string, AccountRisk> = new Map();
  private books: Map<string, SymbolBook> = new Map();
  private orders: Map<bigint, Order> = new Map();
  private out: string[] = [];

  private flushIfNeeded(): void {
    if (this.out.length >= 4096) {
      process.stdout.write(this.out.join('\n') + '\n');
      this.out.length = 0;
    }
  }

  public flushAll(): void {
    if (this.out.length > 0) {
      process.stdout.write(this.out.join('\n') + '\n');
      this.out.length = 0;
    }
  }

  private emit(line: string): void {
    this.out.push(line);
    this.flushIfNeeded();
  }

  private nextPrio(): bigint {
    this.prioSeq += 1n;
    return this.prioSeq;
  }

  private nextTradeSeq(): bigint {
    this.tradeSeq += 1n;
    return this.tradeSeq;
  }

  private getAccount(account: string): AccountRisk {
    let acc = this.accounts.get(account);
    if (acc === undefined) {
      acc = { maxNotional: null, openNotional: 0n };
      this.accounts.set(account, acc);
    }
    return acc;
  }

  private getBook(symbol: string): SymbolBook {
    let book = this.books.get(symbol);
    if (book === undefined) {
      book = new SymbolBook(symbol);
      this.books.set(symbol, book);
    }
    return book;
  }

  public handleRisk(account: string, maxNotional: bigint): void {
    const acc = this.getAccount(account);
    acc.maxNotional = maxNotional;
  }

  public handlePlace(
    orderId: bigint,
    account: string,
    symbol: string,
    side: Side,
    type: OrderType,
    price: bigint,
    qty: bigint,
    extra: bigint,
    stp: StpMode
  ): void {
    const acc = this.getAccount(account);

    // Step A: Risk Check (LIMIT, ICEBERG, STOP_LIMIT only)
    if (type === 'LIMIT' || type === 'ICEBERG' || type === 'STOP_LIMIT') {
      if (acc.maxNotional !== null) {
        if (acc.openNotional + qty * price > acc.maxNotional) {
          this.emit(`REJECTED ${orderId} RISK_LIMIT`);
          return;
        }
      }
    }

    const book = this.getBook(symbol);

    // Step B: STOP_LIMIT Submission
    if (type === 'STOP_LIMIT') {
      const prio = this.nextPrio();
      const order: Order = {
        orderId,
        account,
        symbol,
        side,
        type: 'STOP_LIMIT',
        price,
        visibleQty: qty,
        hiddenQty: 0n,
        displayQty: 0n,
        stopPrice: extra,
        stp,
        prio,
        state: 'PENDING_STOP',
        prev: null,
        next: null,
      };
      this.orders.set(orderId, order);
      acc.openNotional += qty * price;
      book.pendingStopCount += 1;
      if (side === 'BUY') {
        book.buyStops.push(order);
      } else {
        book.sellStops.push(order);
      }
      return;
    }

    // Step C: FOK Atomicity Check
    if (type === 'FOK') {
      if (!this.canFillFok(book, account, side, price, qty, stp)) {
        this.emit(`REJECTED ${orderId} FOK_UNFILLABLE`);
        return;
      }
    }

    // Step D: Price-Time Priority Matching
    const prio = this.nextPrio();
    const matchRes = this.executeMatching(book, orderId, account, side, type, price, qty, stp);

    // Step E: Post-Match Remainder Handling
    if (matchRes.rem > 0n && !matchRes.cancelledByStpNewest) {
      if (type === 'LIMIT') {
        const order: Order = {
          orderId,
          account,
          symbol,
          side,
          type: 'LIMIT',
          price,
          visibleQty: matchRes.rem,
          hiddenQty: 0n,
          displayQty: 0n,
          stopPrice: 0n,
          stp,
          prio,
          state: 'RESTING',
          prev: null,
          next: null,
        };
        this.orders.set(orderId, order);
        acc.openNotional += matchRes.rem * price;
        this.restOrderOnBook(book, order);
      } else if (type === 'ICEBERG') {
        const vis = extra < matchRes.rem ? extra : matchRes.rem;
        const hid = matchRes.rem - vis;
        const order: Order = {
          orderId,
          account,
          symbol,
          side,
          type: 'ICEBERG',
          price,
          visibleQty: vis,
          hiddenQty: hid,
          displayQty: extra,
          stopPrice: 0n,
          stp,
          prio,
          state: 'RESTING',
          prev: null,
          next: null,
        };
        this.orders.set(orderId, order);
        acc.openNotional += matchRes.rem * price;
        this.restOrderOnBook(book, order);
      } else if (type === 'IOC') {
        this.emit(`CANCELLED ${orderId} IOC`);
      } else if (type === 'MARKET') {
        this.emit(`CANCELLED ${orderId} MARKET_UNFILLED`);
      }
    }

    // Step F: STOP_LIMIT Trigger Cascade (BFS)
    if (matchRes.traded) {
      this.runStopCascade(book, matchRes.minPx, matchRes.maxPx);
    }
  }

  private restOrderOnBook(book: SymbolBook, order: Order): void {
    if (order.side === 'BUY') {
      book.bids.addOrder(order);
    } else {
      book.asks.addOrder(order);
    }
    book.restingCount += 1;
  }

  private removeRestingOrderFromBook(book: SymbolBook, order: Order): void {
    if (order.side === 'BUY') {
      book.bids.removeOrder(order);
    } else {
      book.asks.removeOrder(order);
    }
    book.restingCount -= 1;
  }

  private canFillFok(
    book: SymbolBook,
    account: string,
    side: Side,
    limitPrice: bigint,
    qty: bigint,
    stp: StpMode
  ): boolean {
    const oppSide = side === 'BUY' ? book.asks : book.bids;
    let needed = qty;

    // Inspect levels in best-price order without mutating book state.
    const poppedPrices: bigint[] = [];
    let fillable = false;

    while (needed > 0n && oppSide.heap.size() > 0) {
      const topPrice = oppSide.heap.peek()!;
      const level = oppSide.levels.get(topPrice);
      if (level === undefined || level.isEmpty()) {
        oppSide.heap.pop();
        oppSide.inHeap.delete(topPrice);
        continue;
      }

      const crosses = side === 'BUY' ? topPrice <= limitPrice : topPrice >= limitPrice;
      if (!crosses) {
        break;
      }

      // Pop this price temporarily to iterate to next level if exhausted
      oppSide.heap.pop();
      oppSide.inHeap.delete(topPrice);
      poppedPrices.push(topPrice);

      // Simulate FIFO + iceberg replenishment at this price level!
      // Because all orders in `level` have the exact same `price`, iceberg replenishment moves an order
      // to the back of `level` (still ahead of worse price levels).
      // Wait: what if `CANCEL_NEWEST` triggers AFTER an iceberg replenished and came back around?
      // Let's simulate the exact FIFO queue at this price level!
      const simQueue: { account: string; vis: bigint; hid: bigint; disp: bigint }[] = [];
      let curr = level.head;
      while (curr !== null) {
        simQueue.push({
          account: curr.account,
          vis: curr.visibleQty,
          hid: curr.hiddenQty,
          disp: curr.displayQty,
        });
        curr = curr.next;
      }

      let headIdx = 0;
      let abortedNewest = false;
      while (needed > 0n && headIdx < simQueue.length) {
        const r = simQueue[headIdx];
        if (r.account === account && stp !== 'NONE') {
          if (stp === 'CANCEL_NEWEST') {
            abortedNewest = true;
            break;
          } else {
            // CANCEL_OLDEST: skip resting order completely (including hidden reserve)
            headIdx += 1;
            continue;
          }
        }
        const fill = needed < r.vis ? needed : r.vis;
        needed -= fill;
        r.vis -= fill;
        if (r.vis === 0n) {
          headIdx += 1;
          if (r.hid > 0n) {
            const rep = r.disp < r.hid ? r.disp : r.hid;
            r.vis = rep;
            r.hid -= rep;
            simQueue.push(r);
          }
        }
      }

      if (abortedNewest) {
        break;
      }
      if (needed === 0n) {
        fillable = true;
        break;
      }
    }

    for (let i = 0; i < poppedPrices.length; i++) {
      const px = poppedPrices[i];
      oppSide.inHeap.add(px);
      oppSide.heap.push(px);
    }

    return needed === 0n || fillable;
  }

  private executeMatching(
    book: SymbolBook,
    incomingId: bigint,
    incomingAccount: string,
    side: Side,
    type: OrderType,
    incomingPrice: bigint,
    initialQty: bigint,
    stp: StpMode
  ): MatchResult {
    let rem = initialQty;
    let traded = false;
    let minPx = 0n;
    let maxPx = 0n;
    let cancelledByStpNewest = false;

    const oppSide = side === 'BUY' ? book.asks : book.bids;

    while (rem > 0n) {
      const level = oppSide.bestLevel();
      if (level === undefined) {
        break;
      }

      const crosses =
        type === 'MARKET'
          ? true
          : side === 'BUY'
            ? level.price <= incomingPrice
            : level.price >= incomingPrice;

      if (!crosses) {
        break;
      }

      const resting = level.head!;

      // STP check
      if (incomingAccount === resting.account && stp !== 'NONE') {
        if (stp === 'CANCEL_NEWEST') {
          this.emit(`CANCELLED ${incomingId} STP`);
          rem = 0n;
          cancelledByStpNewest = true;
          break;
        } else {
          // CANCEL_OLDEST
          const restingTotalRem = resting.visibleQty + resting.hiddenQty;
          const restingAcc = this.getAccount(resting.account);
          restingAcc.openNotional -= restingTotalRem * resting.price;
          this.removeRestingOrderFromBook(book, resting);
          resting.visibleQty = 0n;
          resting.hiddenQty = 0n;
          resting.state = 'CLOSED';
          this.orders.delete(resting.orderId);
          this.emit(`CANCELLED ${resting.orderId} STP`);
          continue;
        }
      }

      // Fill execution
      const fillQty = rem < resting.visibleQty ? rem : resting.visibleQty;
      const execPrice = resting.price;
      const tSeq = this.nextTradeSeq();
      const buyOrderId = side === 'BUY' ? incomingId : resting.orderId;
      const sellOrderId = side === 'SELL' ? incomingId : resting.orderId;

      this.emit(`TRADE ${tSeq} ${book.symbol} ${buyOrderId} ${sellOrderId} ${execPrice} ${fillQty}`);

      book.tradeCount += 1n;
      book.totalVol += fillQty;
      book.totalNotional += fillQty * execPrice;
      book.lastTradePrice = execPrice;

      if (!traded) {
        traded = true;
        minPx = execPrice;
        maxPx = execPrice;
      } else {
        if (execPrice < minPx) minPx = execPrice;
        if (execPrice > maxPx) maxPx = execPrice;
      }

      rem -= fillQty;
      resting.visibleQty -= fillQty;
      level.totalVisibleQty -= fillQty;

      const restingAcc = this.getAccount(resting.account);
      restingAcc.openNotional -= fillQty * resting.price;

      if (resting.visibleQty === 0n) {
        if (resting.hiddenQty > 0n) {
          // Replenish iceberg
          level.remove(resting); // note: visibleQty is already 0, so totalVisibleQty -= 0
          const replenish = resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
          resting.visibleQty = replenish;
          resting.hiddenQty -= replenish;
          resting.prio = this.nextPrio();
          level.pushBack(resting);
        } else {
          this.removeRestingOrderFromBook(book, resting);
          resting.state = 'CLOSED';
          this.orders.delete(resting.orderId);
        }
      }
    }

    return {
      traded,
      minPx,
      maxPx,
      cancelledByStpNewest,
      rem,
    };
  }

  private collectTriggeredStops(book: SymbolBook, minPx: bigint, maxPx: bigint): Order[] {
    const triggered: Order[] = [];

    // BUY stops: stop_price <= maxPx
    while (book.buyStops.size() > 0) {
      const top = book.buyStops.peek()!;
      if (top.state !== 'PENDING_STOP') {
        book.buyStops.pop();
        continue;
      }
      if (top.stopPrice <= maxPx) {
        book.buyStops.pop();
        top.state = 'CLOSED'; // removed from pending stops
        book.pendingStopCount -= 1;
        triggered.push(top);
      } else {
        break;
      }
    }

    // SELL stops: stop_price >= minPx
    while (book.sellStops.size() > 0) {
      const top = book.sellStops.peek()!;
      if (top.state !== 'PENDING_STOP') {
        book.sellStops.pop();
        continue;
      }
      if (top.stopPrice >= minPx) {
        book.sellStops.pop();
        top.state = 'CLOSED'; // removed from pending stops
        book.pendingStopCount -= 1;
        triggered.push(top);
      } else {
        break;
      }
    }

    if (triggered.length > 1) {
      triggered.sort((a, b) => (a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0));
    }
    return triggered;
  }

  private runStopCascade(book: SymbolBook, initialMinPx: bigint, initialMaxPx: bigint): void {
    const queue: Order[] = this.collectTriggeredStops(book, initialMinPx, initialMaxPx);
    let qHead = 0;

    while (qHead < queue.length) {
      const s = queue[qHead++];
      this.emit(`TRIGGERED ${s.orderId}`);

      // s's full qty * s.price is currently in openNotional(s.account).
      // Remove s from orders map while matching, or update it if it rests.
      this.orders.delete(s.orderId);
      const sAcc = this.getAccount(s.account);
      const initialQty = s.visibleQty; // pending stop stores its qty in visibleQty
      // Release full qty * price upfront, then re-add resting remainder (same net effect on openNotional,
      // and during matching STP CANCEL_OLDEST only touches other resting orders' openNotional, never checks maxNotional).
      sAcc.openNotional -= initialQty * s.price;

      const freshPrio = this.nextPrio();
      const matchRes = this.executeMatching(
        book,
        s.orderId,
        s.account,
        s.side,
        'LIMIT',
        s.price,
        initialQty,
        s.stp
      );

      if (matchRes.rem > 0n && !matchRes.cancelledByStpNewest) {
        s.type = 'LIMIT';
        s.visibleQty = matchRes.rem;
        s.hiddenQty = 0n;
        s.displayQty = 0n;
        s.prio = freshPrio;
        s.state = 'RESTING';
        s.prev = null;
        s.next = null;
        this.orders.set(s.orderId, s);
        sAcc.openNotional += matchRes.rem * s.price;
        this.restOrderOnBook(book, s);
      }

      if (matchRes.traded) {
        const newlyTriggered = this.collectTriggeredStops(book, matchRes.minPx, matchRes.maxPx);
        for (let i = 0; i < newlyTriggered.length; i++) {
          queue.push(newlyTriggered[i]);
        }
      }
    }
  }

  public handleCancel(orderId: bigint): void {
    const order = this.orders.get(orderId);
    if (order === undefined || (order.state !== 'RESTING' && order.state !== 'PENDING_STOP')) {
      this.emit(`ERR ${orderId} NOT_FOUND`);
      return;
    }

    const acc = this.getAccount(order.account);
    const book = this.getBook(order.symbol);
    const totalRem = order.visibleQty + order.hiddenQty;
    acc.openNotional -= totalRem * order.price;

    if (order.state === 'RESTING') {
      this.removeRestingOrderFromBook(book, order);
    } else {
      // PENDING_STOP: lazy deletion in stop heap
      book.pendingStopCount -= 1;
    }

    order.visibleQty = 0n;
    order.hiddenQty = 0n;
    order.state = 'CLOSED';
    this.orders.delete(orderId);

    this.emit(`CANCELLED ${orderId} USER`);
  }

  public handleModify(orderId: bigint, newPrice: bigint, newQty: bigint): void {
    if (newPrice < 1n || newQty < 1n) {
      this.emit(`ERR ${orderId} NOT_MODIFIABLE`);
      return;
    }

    const order = this.orders.get(orderId);
    if (
      order === undefined ||
      order.state !== 'RESTING' ||
      (order.type !== 'LIMIT' && order.type !== 'ICEBERG')
    ) {
      this.emit(`ERR ${orderId} NOT_MODIFIABLE`);
      return;
    }

    const acc = this.getAccount(order.account);
    const oldTotalQty = order.visibleQty + order.hiddenQty;
    const oldPrice = order.price;

    if (acc.maxNotional !== null) {
      const projected = acc.openNotional - oldTotalQty * oldPrice + newQty * newPrice;
      if (projected > acc.maxNotional) {
        this.emit(`REJECTED ${orderId} RISK_LIMIT`);
        return;
      }
    }

    this.emit(`MODIFIED ${orderId}`);
    acc.openNotional -= oldTotalQty * oldPrice;

    const book = this.getBook(order.symbol);

    // Case 1: Priority Preserved
    if (newPrice === oldPrice && newQty <= oldTotalQty) {
      const sideBook = order.side === 'BUY' ? book.bids : book.asks;
      const level = sideBook.levels.get(order.price)!;

      if (order.type === 'LIMIT') {
        const diffVis = order.visibleQty - newQty;
        order.visibleQty = newQty;
        level.totalVisibleQty -= diffVis;
      } else {
        // ICEBERG: shrink hidden reserve first, then visible slice if necessary
        const newVis = order.visibleQty < newQty ? order.visibleQty : newQty;
        const diffVis = order.visibleQty - newVis;
        order.visibleQty = newVis;
        order.hiddenQty = newQty - newVis;
        level.totalVisibleQty -= diffVis;
      }
      acc.openNotional += newQty * newPrice;
      return;
    }

    // Case 2: Priority Reset & Re-Match
    this.removeRestingOrderFromBook(book, order);
    this.orders.delete(orderId);
    order.state = 'CLOSED';

    const origType = order.type;
    const origDisplayQty = order.displayQty;
    const origStp = order.stp;
    const origSide = order.side;
    const origAccount = order.account;

    const freshPrio = this.nextPrio();
    const matchRes = this.executeMatching(
      book,
      orderId,
      origAccount,
      origSide,
      origType,
      newPrice,
      newQty,
      origStp
    );

    if (matchRes.rem > 0n && !matchRes.cancelledByStpNewest) {
      order.price = newPrice;
      order.prio = freshPrio;
      order.state = 'RESTING';
      order.prev = null;
      order.next = null;
      if (origType === 'LIMIT') {
        order.visibleQty = matchRes.rem;
        order.hiddenQty = 0n;
      } else {
        const vis = origDisplayQty < matchRes.rem ? origDisplayQty : matchRes.rem;
        order.visibleQty = vis;
        order.hiddenQty = matchRes.rem - vis;
      }
      this.orders.set(orderId, order);
      acc.openNotional += matchRes.rem * newPrice;
      this.restOrderOnBook(book, order);
    }

    if (matchRes.traded) {
      this.runStopCascade(book, matchRes.minPx, matchRes.maxPx);
    }
  }

  public handleBook(symbol: string, depth: number): void {
    const book = this.books.get(symbol);
    if (book === undefined || depth <= 0) {
      this.emit(`BOOK ${symbol} BIDS NONE ASKS NONE`);
      return;
    }

    const bidLevels = book.bids.topLevels(depth);
    const askLevels = book.asks.topLevels(depth);

    let bidsStr = 'NONE';
    if (bidLevels.length > 0) {
      const parts: string[] = [];
      for (let i = 0; i < bidLevels.length; i++) {
        parts.push(`${bidLevels[i].price}:${bidLevels[i].totalVisibleQty}`);
      }
      bidsStr = parts.join(',');
    }

    let asksStr = 'NONE';
    if (askLevels.length > 0) {
      const parts: string[] = [];
      for (let i = 0; i < askLevels.length; i++) {
        parts.push(`${askLevels[i].price}:${askLevels[i].totalVisibleQty}`);
      }
      asksStr = parts.join(',');
    }

    this.emit(`BOOK ${symbol} BIDS ${bidsStr} ASKS ${asksStr}`);
  }

  public handleStats(symbol: string): void {
    const book = this.books.get(symbol);
    if (book === undefined) {
      this.emit(`STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`);
      return;
    }
    const lastStr = book.lastTradePrice === null ? 'NONE' : book.lastTradePrice.toString();
    this.emit(
      `STATS ${symbol} TRADES ${book.tradeCount} VOL ${book.totalVol} NOTIONAL ${book.totalNotional} LAST ${lastStr} OPEN ${book.restingCount} STOPS ${book.pendingStopCount}`
    );
  }
}

function main(): void {
  const input = fs.readFileSync(0, 'utf8');
  const engine = new MatchingEngine();

  const len = input.length;
  let pos = 0;

  while (pos < len) {
    let lineEnd = input.indexOf('\n', pos);
    if (lineEnd === -1) {
      lineEnd = len;
    }
    const line = input.slice(pos, lineEnd).trim();
    pos = lineEnd + 1;

    if (line.length === 0) {
      continue;
    }

    const tokens = line.split(/\s+/);
    const cmd = tokens[0];

    if (cmd === 'END') {
      break;
    } else if (cmd === 'RISK') {
      engine.handleRisk(tokens[1], BigInt(tokens[2]));
    } else if (cmd === 'PLACE') {
      engine.handlePlace(
        BigInt(tokens[1]),
        tokens[2],
        tokens[3],
        tokens[4] as Side,
        tokens[5] as OrderType,
        BigInt(tokens[6]),
        BigInt(tokens[7]),
        BigInt(tokens[8]),
        tokens[9] as StpMode
      );
    } else if (cmd === 'CANCEL') {
      engine.handleCancel(BigInt(tokens[1]));
    } else if (cmd === 'MODIFY') {
      engine.handleModify(BigInt(tokens[1]), BigInt(tokens[2]), BigInt(tokens[3]));
    } else if (cmd === 'BOOK') {
      const depthVal = BigInt(tokens[2]);
      const depth = depthVal > 1000000n ? 1000000 : Number(depthVal);
      engine.handleBook(tokens[1], depth);
    } else if (cmd === 'STATS') {
      engine.handleStats(tokens[1]);
    }
  }

  engine.flushAll();
}

main();
```

## Model: `gemini-hydrogen-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2731.8 ms | **Stress Time:** 365.8 ms
- **Single-File Compliant:** True

```typescript
import * as fs from "node:fs";

type Side = "BUY" | "SELL";
type OrderType = "LIMIT" | "MARKET" | "IOC" | "FOK" | "ICEBERG" | "STOP_LIMIT";
type StpMode = "NONE" | "CANCEL_NEWEST" | "CANCEL_OLDEST";

interface Order {
  id: bigint;
  account: string;
  symbol: string;
  side: Side;
  type: "LIMIT" | "ICEBERG";
  price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  displayQty: bigint;
  stp: StpMode;
  prio: bigint;
  active: boolean;
}

interface StopOrder {
  id: bigint;
  account: string;
  symbol: string;
  side: Side;
  price: bigint;
  qty: bigint;
  stopPrice: bigint;
  stp: StpMode;
  prio: bigint;
  active: boolean;
}

class Heap<T> {
  private data: T[] = [];
  private cmp: (a: T, b: T) => number;

  constructor(cmp: (a: T, b: T) => number) {
    this.cmp = cmp;
  }

  get size(): number {
    return this.data.length;
  }

  peek(): T | undefined {
    return this.data[0];
  }

  push(val: T): void {
    this.data.push(val);
    this.siftUp(this.data.length - 1);
  }

  pop(): T | undefined {
    const n = this.data.length;
    if (n === 0) return undefined;
    const top = this.data[0];
    const last = this.data.pop()!;
    if (n > 1) {
      this.data[0] = last;
      this.siftDown(0);
    }
    return top;
  }

  private siftUp(idx: number): void {
    const { data, cmp } = this;
    const item = data[idx];
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      if (cmp(item, data[parent]) < 0) {
        data[idx] = data[parent];
        idx = parent;
      } else {
        break;
      }
    }
    data[idx] = item;
  }

  private siftDown(idx: number): void {
    const { data, cmp } = this;
    const n = data.length;
    const item = data[idx];
    while (true) {
      const left = (idx << 1) + 1;
      if (left >= n) break;
      const right = left + 1;
      let best = left;
      if (right < n && cmp(data[right], data[left]) < 0) {
        best = right;
      }
      if (cmp(data[best], item) < 0) {
        data[idx] = data[best];
        idx = best;
      } else {
        break;
      }
    }
    data[idx] = item;
  }
}

function cmpBidOrder(a: Order, b: Order): number {
  if (a.price !== b.price) return a.price > b.price ? -1 : 1;
  return a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0;
}

function cmpAskOrder(a: Order, b: Order): number {
  if (a.price !== b.price) return a.price < b.price ? -1 : 1;
  return a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0;
}

function cmpBidPrice(a: bigint, b: bigint): number {
  return a > b ? -1 : a < b ? 1 : 0;
}

function cmpAskPrice(a: bigint, b: bigint): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

interface SymbolBook {
  bids: Heap<Order>;
  asks: Heap<Order>;
  bidLevels: Map<bigint, bigint>;
  askLevels: Map<bigint, bigint>;
  bidPrices: Heap<bigint>;
  askPrices: Heap<bigint>;
  pendingStops: Map<bigint, StopOrder>;
  openCount: number;
  tradeCount: bigint;
  totalVol: bigint;
  totalNotional: bigint;
  lastTradePrice: bigint | null;
}

function createSymbolBook(): SymbolBook {
  return {
    bids: new Heap<Order>(cmpBidOrder),
    asks: new Heap<Order>(cmpAskOrder),
    bidLevels: new Map<bigint, bigint>(),
    askLevels: new Map<bigint, bigint>(),
    bidPrices: new Heap<bigint>(cmpBidPrice),
    askPrices: new Heap<bigint>(cmpAskPrice),
    pendingStops: new Map<bigint, StopOrder>(),
    openCount: 0,
    tradeCount: 0n,
    totalVol: 0n,
    totalNotional: 0n,
    lastTradePrice: null,
  };
}

class MatchingEngine {
  private tradeSeq = 0n;
  private nextPrio = 1n;
  private books = new Map<string, SymbolBook>();
  private restingById = new Map<bigint, Order>();
  private stopsById = new Map<bigint, StopOrder>();
  private maxNotional = new Map<string, bigint>();
  private openNotional = new Map<string, bigint>();
  private out: string[] = [];

  private getBook(symbol: string): SymbolBook {
    let book = this.books.get(symbol);
    if (!book) {
      book = createSymbolBook();
      this.books.set(symbol, book);
    }
    return book;
  }

  private getOpenNotional(account: string): bigint {
    return this.openNotional.get(account) ?? 0n;
  }

  private addOpenNotional(account: string, delta: bigint): void {
    const cur = this.getOpenNotional(account);
    this.openNotional.set(account, cur + delta);
  }

  private adjustLevel(book: SymbolBook, side: Side, price: bigint, delta: bigint): void {
    const levels = side === "BUY" ? book.bidLevels : book.askLevels;
    const prices = side === "BUY" ? book.bidPrices : book.askPrices;
    const prev = levels.get(price) ?? 0n;
    const next = prev + delta;
    if (next <= 0n) {
      levels.delete(price);
    } else {
      levels.set(price, next);
      if (prev === 0n) {
        prices.push(price);
      }
    }
  }

  private addRestingOrder(book: SymbolBook, order: Order): void {
    order.active = true;
    this.restingById.set(order.id, order);
    book.openCount++;
    if (order.side === "BUY") {
      book.bids.push(order);
    } else {
      book.asks.push(order);
    }
    this.adjustLevel(book, order.side, order.price, order.visibleQty);
    const totalQty = order.visibleQty + order.hiddenQty;
    this.addOpenNotional(order.account, totalQty * order.price);
  }

  private removeRestingOrder(book: SymbolBook, order: Order): void {
    if (!order.active) return;
    order.active = false;
    this.restingById.delete(order.id);
    book.openCount--;
    this.adjustLevel(book, order.side, order.price, -order.visibleQty);
    const totalQty = order.visibleQty + order.hiddenQty;
    this.addOpenNotional(order.account, -(totalQty * order.price));
  }

  private peekBestOpposite(book: SymbolBook, side: Side): Order | undefined {
    const heap = side === "BUY" ? book.asks : book.bids;
    while (heap.size > 0) {
      const top = heap.peek()!;
      if (top.active) return top;
      heap.pop();
    }
    return undefined;
  }

  private simulateFok(
    book: SymbolBook,
    account: string,
    side: Side,
    price: bigint,
    qty: bigint,
    stp: StpMode
  ): boolean {
    const oppHeap = side === "BUY" ? book.asks : book.bids;
    const cmp = side === "BUY" ? cmpAskOrder : cmpBidOrder;
    const simHeap = new Heap<Order>(cmp);
    const popped: Order[] = [];
    let simPrio = this.nextPrio + 1n;
    let rem = qty;

    while (rem > 0n) {
      while (oppHeap.size > 0 && !oppHeap.peek()!.active) {
        oppHeap.pop();
      }
      const topOpp = oppHeap.peek();
      const topSim = simHeap.peek();
      let best: Order | undefined;
      let fromSim = false;

      if (topOpp && topSim) {
        if (cmp(topSim, topOpp) < 0) {
          best = topSim;
          fromSim = true;
        } else {
          best = topOpp;
        }
      } else if (topOpp) {
        best = topOpp;
      } else if (topSim) {
        best = topSim;
        fromSim = true;
      } else {
        break;
      }

      if (side === "BUY" ? best.price > price : best.price < price) {
        break;
      }

      if (fromSim) {
        simHeap.pop();
      } else {
        oppHeap.pop();
        popped.push(best);
      }

      if (account === best.account && stp !== "NONE") {
        if (stp === "CANCEL_NEWEST") {
          for (const o of popped) oppHeap.push(o);
          return false;
        }
        // CANCEL_OLDEST: skip this order
        continue;
      }

      const fill = rem < best.visibleQty ? rem : best.visibleQty;
      rem -= fill;
      const remVis = best.visibleQty - fill;
      if (remVis === 0n && best.hiddenQty > 0n) {
        const newVis = best.displayQty < best.hiddenQty ? best.displayQty : best.hiddenQty;
        const newHid = best.hiddenQty - newVis;
        simHeap.push({
          ...best,
          visibleQty: newVis,
          hiddenQty: newHid,
          prio: simPrio++,
        });
      }
    }

    for (const o of popped) {
      oppHeap.push(o);
    }
    return rem === 0n;
  }

  private matchOrder(
    book: SymbolBook,
    id: bigint,
    account: string,
    symbol: string,
    side: Side,
    type: "LIMIT" | "MARKET" | "IOC" | "FOK" | "ICEBERG",
    price: bigint,
    qty: bigint,
    displayQty: bigint,
    stp: StpMode
  ): { minPx: bigint | null; maxPx: bigint | null } {
    this.nextPrio++; // Assign fresh prio to incoming order
    let rem = qty;
    let terminatedByStp = false;
    let minPx: bigint | null = null;
    let maxPx: bigint | null = null;

    while (rem > 0n) {
      const resting = this.peekBestOpposite(book, side);
      if (!resting) break;

      if (type !== "MARKET") {
        if (side === "BUY" ? resting.price > price : resting.price < price) {
          break;
        }
      }

      if (account === resting.account && stp !== "NONE") {
        if (stp === "CANCEL_NEWEST") {
          this.out.push(`CANCELLED ${id} STP`);
          terminatedByStp = true;
          break;
        } else {
          // CANCEL_OLDEST
          this.removeRestingOrder(book, resting);
          this.out.push(`CANCELLED ${resting.id} STP`);
          continue;
        }
      }

      const fill = rem < resting.visibleQty ? rem : resting.visibleQty;
      const execPrice = resting.price;
      this.tradeSeq++;

      const buyId = side === "BUY" ? id : resting.id;
      const sellId = side === "SELL" ? id : resting.id;
      this.out.push(`TRADE ${this.tradeSeq} ${symbol} ${buyId} ${sellId} ${execPrice} ${fill}`);

      book.tradeCount++;
      book.totalVol += fill;
      book.totalNotional += fill * execPrice;
      book.lastTradePrice = execPrice;

      if (minPx === null || execPrice < minPx) minPx = execPrice;
      if (maxPx === null || execPrice > maxPx) maxPx = execPrice;

      rem -= fill;
      resting.visibleQty -= fill;
      this.adjustLevel(book, resting.side, resting.price, -fill);
      this.addOpenNotional(resting.account, -(fill * resting.price));

      if (resting.visibleQty === 0n) {
        if (resting.hiddenQty > 0n) {
          const newVis =
            resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
          const newHid = resting.hiddenQty - newVis;
          // Move to back of price level FIFO queue with fresh prio
          resting.active = false;
          const replenished: Order = {
            ...resting,
            visibleQty: newVis,
            hiddenQty: newHid,
            prio: this.nextPrio++,
            active: true,
          };
          this.restingById.set(replenished.id, replenished);
          if (replenished.side === "BUY") {
            book.bids.push(replenished);
          } else {
            book.asks.push(replenished);
          }
          this.adjustLevel(book, replenished.side, replenished.price, newVis);
        } else {
          resting.active = false;
          this.restingById.delete(resting.id);
          book.openCount--;
        }
      }
    }

    if (rem > 0n && !terminatedByStp) {
      if (type === "LIMIT") {
        const order: Order = {
          id,
          account,
          symbol,
          side,
          type: "LIMIT",
          price,
          visibleQty: rem,
          hiddenQty: 0n,
          displayQty: 0n,
          stp,
          prio: this.nextPrio - 1n,
          active: true,
        };
        this.addRestingOrder(book, order);
      } else if (type === "ICEBERG") {
        const vis = displayQty < rem ? displayQty : rem;
        const hid = rem - vis;
        const order: Order = {
          id,
          account,
          symbol,
          side,
          type: "ICEBERG",
          price,
          visibleQty: vis,
          hiddenQty: hid,
          displayQty,
          stp,
          prio: this.nextPrio - 1n,
          active: true,
        };
        this.addRestingOrder(book, order);
      } else if (type === "IOC") {
        this.out.push(`CANCELLED ${id} IOC`);
      } else if (type === "MARKET") {
        this.out.push(`CANCELLED ${id} MARKET_UNFILLED`);
      }
    }

    return { minPx, maxPx };
  }

  private triggerStops(book: SymbolBook, minPx: bigint | null, maxPx: bigint | null): void {
    if (minPx === null || maxPx === null || book.pendingStops.size === 0) return;

    const collectTriggered = (lo: bigint, hi: bigint): StopOrder[] => {
      const triggered: StopOrder[] = [];
      for (const s of book.pendingStops.values()) {
        if (s.side === "BUY" ? s.stopPrice <= hi : s.stopPrice >= lo) {
          triggered.push(s);
        }
      }
      triggered.sort((a, b) => (a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0));
      for (const s of triggered) {
        book.pendingStops.delete(s.id);
        this.stopsById.delete(s.id);
        s.active = false;
      }
      return triggered;
    };

    const queue = collectTriggered(minPx, maxPx);
    let head = 0;
    while (head < queue.length) {
      const s = queue[head++];
      this.out.push(`TRIGGERED ${s.id}`);
      // Release stop's pre-reserved notional; matchOrder will re-add any resting remainder
      this.addOpenNotional(s.account, -(s.qty * s.price));
      const res = this.matchOrder(
        book,
        s.id,
        s.account,
        s.symbol,
        s.side,
        "LIMIT",
        s.price,
        s.qty,
        0n,
        s.stp
      );
      if (res.minPx !== null && res.maxPx !== null && book.pendingStops.size > 0) {
        const more = collectTriggered(res.minPx, res.maxPx);
        for (const m of more) queue.push(m);
      }
    }
  }

  processLine(line: string): boolean {
    const trimmed = line.trim();
    if (trimmed.length === 0) return true;
    const parts = trimmed.split(/\s+/);
    const cmd = parts[0];

    if (cmd === "END") return false;

    if (cmd === "RISK") {
      const account = parts[1];
      const maxNotional = BigInt(parts[2]);
      this.maxNotional.set(account, maxNotional);
      return true;
    }

    if (cmd === "PLACE") {
      const id = BigInt(parts[1]);
      const account = parts[2];
      const symbol = parts[3];
      const side = parts[4] as Side;
      const type = parts[5] as OrderType;
      const price = BigInt(parts[6]);
      const qty = BigInt(parts[7]);
      const extra = BigInt(parts[8]);
      const stp = parts[9] as StpMode;

      if (type === "LIMIT" || type === "ICEBERG" || type === "STOP_LIMIT") {
        const cap = this.maxNotional.get(account);
        if (cap !== undefined) {
          if (this.getOpenNotional(account) + qty * price > cap) {
            this.out.push(`REJECTED ${id} RISK_LIMIT`);
            return true;
          }
        }
      }

      const book = this.getBook(symbol);

      if (type === "STOP_LIMIT") {
        const stopOrder: StopOrder = {
          id,
          account,
          symbol,
          side,
          price,
          qty,
          stopPrice: extra,
          stp,
          prio: this.nextPrio++,
          active: true,
        };
        book.pendingStops.set(id, stopOrder);
        this.stopsById.set(id, stopOrder);
        this.addOpenNotional(account, qty * price);
        return true;
      }

      if (type === "FOK") {
        if (!this.simulateFok(book, account, side, price, qty, stp)) {
          this.out.push(`REJECTED ${id} FOK_UNFILLABLE`);
          return true;
        }
      }

      const res = this.matchOrder(book, id, account, symbol, side, type, price, qty, extra, stp);
      this.triggerStops(book, res.minPx, res.maxPx);
      return true;
    }

    if (cmd === "CANCEL") {
      const id = BigInt(parts[1]);
      const resting = this.restingById.get(id);
      if (resting && resting.active) {
        const book = this.getBook(resting.symbol);
        this.removeRestingOrder(book, resting);
        this.out.push(`CANCELLED ${id} USER`);
        return true;
      }
      const stop = this.stopsById.get(id);
      if (stop && stop.active) {
        const book = this.getBook(stop.symbol);
        stop.active = false;
        book.pendingStops.delete(id);
        this.stopsById.delete(id);
        this.addOpenNotional(stop.account, -(stop.qty * stop.price));
        this.out.push(`CANCELLED ${id} USER`);
        return true;
      }
      this.out.push(`ERR ${id} NOT_FOUND`);
      return true;
    }

    if (cmd === "MODIFY") {
      const id = BigInt(parts[1]);
      const newPrice = BigInt(parts[2]);
      const newQty = BigInt(parts[3]);

      const order = this.restingById.get(id);
      if (!order || !order.active) {
        this.out.push(`ERR ${id} NOT_MODIFIABLE`);
        return true;
      }

      const oldTotalQty = order.visibleQty + order.hiddenQty;
      const oldNotional = oldTotalQty * order.price;
      const newNotional = newQty * newPrice;
      const cap = this.maxNotional.get(order.account);
      if (cap !== undefined) {
        if (this.getOpenNotional(order.account) - oldNotional + newNotional > cap) {
          this.out.push(`REJECTED ${id} RISK_LIMIT`);
          return true;
        }
      }

      this.out.push(`MODIFIED ${id}`);
      const book = this.getBook(order.symbol);

      if (newPrice === order.price && newQty <= oldTotalQty) {
        // Case 1: Priority Preserved
        this.addOpenNotional(order.account, newNotional - oldNotional);
        const oldVis = order.visibleQty;
        if (order.type === "LIMIT") {
          order.visibleQty = newQty;
        } else {
          order.visibleQty = oldVis < newQty ? oldVis : newQty;
          order.hiddenQty = newQty - order.visibleQty;
        }
        this.adjustLevel(book, order.side, order.price, order.visibleQty - oldVis);
      } else {
        // Case 2: Priority Reset & Re-Match
        this.removeRestingOrder(book, order);
        const res = this.matchOrder(
          book,
          order.id,
          order.account,
          order.symbol,
          order.side,
          order.type,
          newPrice,
          newQty,
          order.displayQty,
          order.stp
        );
        this.triggerStops(book, res.minPx, res.maxPx);
      }
      return true;
    }

    if (cmd === "BOOK") {
      const symbol = parts[1];
      const depth = Number(parts[2]);
      const book = this.books.get(symbol);
      if (!book || depth <= 0) {
        this.out.push(`BOOK ${symbol} BIDS NONE ASKS NONE`);
        return true;
      }

      const formatSide = (prices: Heap<bigint>, levels: Map<bigint, bigint>): string => {
        if (levels.size === 0) return "NONE";
        const collected: bigint[] = [];
        const entries: string[] = [];
        let lastSeen: bigint | null = null;
        while (prices.size > 0 && entries.length < depth) {
          const p = prices.pop()!;
          if (lastSeen !== null && p === lastSeen) continue;
          lastSeen = p;
          const q = levels.get(p);
          if (q !== undefined && q > 0n) {
            collected.push(p);
            entries.push(`${p}:${q}`);
          }
        }
        for (const p of collected) prices.push(p);
        return entries.length > 0 ? entries.join(",") : "NONE";
      };

      const bidsStr = formatSide(book.bidPrices, book.bidLevels);
      const asksStr = formatSide(book.askPrices, book.askLevels);
      this.out.push(`BOOK ${symbol} BIDS ${bidsStr} ASKS ${asksStr}`);
      return true;
    }

    if (cmd === "STATS") {
      const symbol = parts[1];
      const book = this.books.get(symbol);
      if (!book) {
        this.out.push(`STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`);
        return true;
      }
      const last = book.lastTradePrice === null ? "NONE" : book.lastTradePrice.toString();
      this.out.push(
        `STATS ${symbol} TRADES ${book.tradeCount} VOL ${book.totalVol} NOTIONAL ${book.totalNotional} LAST ${last} OPEN ${book.openCount} STOPS ${book.pendingStops.size}`
      );
      return true;
    }

    return true;
  }

  flush(): string {
    return this.out.join("\n") + (this.out.length > 0 ? "\n" : "");
  }
}

function main(): void {
  const input = fs.readFileSync(0, "utf8");
  const engine = new MatchingEngine();
  const lines = input.split(/\r?\n/);
  for (let i = 0; i < lines.length; i++) {
    if (!engine.processLine(lines[i])) break;
  }
  process.stdout.write(engine.flush());
}

main();
```

### Candidate Beta
- **Black-Box Tests:** 11/12 passed
- **Total Time:** 3059.7 ms | **Stress Time:** 409.0 ms
- **Single-File Compliant:** True

```typescript
import * as fs from "node:fs";

type Side = "BUY" | "SELL";
type OrderType = "LIMIT" | "MARKET" | "IOC" | "FOK" | "ICEBERG" | "STOP_LIMIT";
type StpMode = "NONE" | "CANCEL_NEWEST" | "CANCEL_OLDEST";

interface RestingOrder {
  readonly id: bigint;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly isIceberg: boolean;
  price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  readonly displayQty: bigint;
  prio: number;
  readonly stp: StpMode;
  active: boolean;
}

interface PendingStop {
  readonly id: bigint;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly price: bigint;
  readonly qty: bigint;
  readonly stopPrice: bigint;
  readonly prio: number;
  readonly stp: StpMode;
  active: boolean;
}

type TrackedOrder =
  | { readonly kind: "RESTING"; readonly order: RestingOrder }
  | { readonly kind: "STOP"; readonly order: PendingStop };

interface PriceLevel {
  readonly price: bigint;
  totalVisible: bigint;
  readonly queue: RestingOrder[];
  head: number;
}

interface SymbolStats {
  openCount: number;
  tradeCount: number;
  totalVol: bigint;
  totalNotional: bigint;
  lastTradePrice: bigint | null;
}

interface MatchParams {
  readonly id: bigint;
  readonly account: string;
  readonly side: Side;
  readonly isMarket: boolean;
  readonly price: bigint;
  readonly rem: bigint;
  readonly stp: StpMode;
  readonly releaseIncomingOnFill: boolean;
}

interface RemainderParams {
  readonly id: bigint;
  readonly account: string;
  readonly side: Side;
  readonly type: OrderType;
  readonly price: bigint;
  readonly rem: bigint;
  readonly displayQty: bigint;
  readonly prio: number;
  readonly stp: StpMode;
  readonly cancelledNewest: boolean;
  readonly addToRisk: boolean;
}

interface MatchResult {
  traded: boolean;
  minPx: bigint;
  maxPx: bigint;
  cancelledNewest: boolean;
  rem: bigint;
}

/**
 * Generic binary heap with custom comparator.
 */
class BinaryHeap<T> {
  private readonly data: T[] = [];
  private readonly cmp: (a: T, b: T) => number;

  constructor(cmp: (a: T, b: T) => number) {
    this.cmp = cmp;
  }

  /** Returns the number of elements in the heap. */
  public size(): number {
    return this.data.length;
  }

  /** Returns the top element without removing it. */
  public peek(): T | undefined {
    return this.data[0];
  }

  /** Pushes an element onto the heap. */
  public push(item: T): void {
    this.data.push(item);
    this.siftUp(this.data.length - 1);
  }

  /** Pops and returns the top element, or undefined if empty. */
  public pop(): T | undefined {
    const n = this.data.length;
    if (n === 0) return undefined;
    const top = this.data[0];
    const last = this.data.pop() as T;
    if (n > 1) {
      this.data[0] = last;
      this.siftDown(0);
    }
    return top;
  }

  private swap(i: number, j: number): void {
    const tmp = this.data[i];
    this.data[i] = this.data[j];
    this.data[j] = tmp;
  }

  private siftUp(idx: number): void {
    let i = idx;
    while (i > 0) {
      const parent = (i - 1) >> 1;
      if (this.cmp(this.data[i], this.data[parent]) >= 0) break;
      this.swap(i, parent);
      i = parent;
    }
  }

  private siftDown(idx: number): void {
    let i = idx;
    const n = this.data.length;
    while (true) {
      let best = i;
      const left = 2 * i + 1;
      const right = 2 * i + 2;
      if (left < n && this.cmp(this.data[left], this.data[best]) < 0) best = left;
      if (right < n && this.cmp(this.data[right], this.data[best]) < 0) best = right;
      if (best === i) break;
      this.swap(i, best);
      i = best;
    }
  }
}

/**
 * Tracks per-account open notional and max notional risk limits.
 */
class RiskManager {
  private readonly limits = new Map<string, bigint>();
  private readonly openNotional = new Map<string, bigint>();

  /** Sets or updates the max_notional limit for an account. */
  public setLimit(account: string, maxNotional: bigint): void {
    this.limits.set(account, maxNotional);
  }

  /** Returns true if adding deltaNotional would exceed the account's limit. */
  public wouldExceed(account: string, deltaNotional: bigint): boolean {
    const cap = this.limits.get(account);
    if (cap === undefined) return false;
    const cur = this.openNotional.get(account) ?? 0n;
    return cur + deltaNotional > cap;
  }

  /** Adjusts an account's open notional by delta (positive or negative). */
  public adjust(account: string, delta: bigint): void {
    if (delta === 0n) return;
    const cur = this.openNotional.get(account) ?? 0n;
    this.openNotional.set(account, cur + delta);
  }
}

/**
 * Per-symbol order book, pending stops, and cumulative statistics.
 */
class SymbolBook {
  public readonly symbol: string;
  public readonly bidsMap = new Map<bigint, PriceLevel>();
  public readonly asksMap = new Map<bigint, PriceLevel>();
  public readonly bidsHeap = new BinaryHeap<PriceLevel>((a, b) =>
    a.price > b.price ? -1 : a.price < b.price ? 1 : 0,
  );
  public readonly asksHeap = new BinaryHeap<PriceLevel>((a, b) =>
    a.price < b.price ? -1 : a.price > b.price ? 1 : 0,
  );
  public readonly pendingStops = new Map<bigint, PendingStop>();
  public readonly stats: SymbolStats = {
    openCount: 0,
    tradeCount: 0,
    totalVol: 0n,
    totalNotional: 0n,
    lastTradePrice: null,
  };

  constructor(symbol: string) {
    this.symbol = symbol;
  }

  /** Adds a resting order to the appropriate side's price level. */
  public addResting(order: RestingOrder): void {
    const map = order.side === "BUY" ? this.bidsMap : this.asksMap;
    const heap = order.side === "BUY" ? this.bidsHeap : this.asksHeap;
    let level = map.get(order.price);
    if (!level) {
      level = { price: order.price, totalVisible: 0n, queue: [], head: 0 };
      map.set(order.price, level);
      heap.push(level);
    }
    level.queue.push(order);
    level.totalVisible += order.visibleQty;
    this.stats.openCount += 1;
  }

  /** Removes a resting order from its price level (lazy queue removal). */
  public removeResting(order: RestingOrder): void {
    if (!order.active) return;
    order.active = false;
    const map = order.side === "BUY" ? this.bidsMap : this.asksMap;
    const level = map.get(order.price);
    if (level) {
      level.totalVisible -= order.visibleQty;
      if (level.totalVisible === 0n) map.delete(order.price);
    }
    order.visibleQty = 0n;
    order.hiddenQty = 0n;
    this.stats.openCount -= 1;
  }

  /** Returns the best active price level on the given side, or undefined. */
  public bestLevel(side: Side): PriceLevel | undefined {
    const heap = side === "BUY" ? this.bidsHeap : this.asksHeap;
    while (heap.size() > 0) {
      const top = heap.peek() as PriceLevel;
      if (top.totalVisible > 0n) return top;
      heap.pop();
    }
    return undefined;
  }

  /** Advances the level's head cursor past inactive or empty orders. */
  public frontOrder(level: PriceLevel): RestingOrder | undefined {
    while (level.head < level.queue.length) {
      const ord = level.queue[level.head];
      if (ord.active && ord.visibleQty > 0n) return ord;
      level.head += 1;
    }
    return undefined;
  }
}

/**
 * Checks whether an incoming FOK order can be completely filled without mutating state.
 */
function canFillFok(
  book: SymbolBook,
  side: Side,
  price: bigint,
  qty: bigint,
  account: string,
  stp: StpMode,
): boolean {
  const oppHeap = side === "BUY" ? book.asksHeap : book.bidsHeap;
  const popped: PriceLevel[] = [];
  let rem = qty;
  let cancelled = false;

  while (rem > 0n && oppHeap.size() > 0 && !cancelled) {
    const level = oppHeap.pop() as PriceLevel;
    if (level.totalVisible === 0n) continue;
    popped.push(level);
    const crosses = side === "BUY" ? level.price <= price : level.price >= price;
    if (!crosses) break;
    const res = scanLevelForFok(level, rem, account, stp);
    rem = res.rem;
    cancelled = res.cancelled;
  }

  for (const p of popped) oppHeap.push(p);
  return !cancelled && rem === 0n;
}

function scanLevelForFok(
  level: PriceLevel,
  initRem: bigint,
  account: string,
  stp: StpMode,
): { rem: bigint; cancelled: boolean } {
  let rem = initRem;
  for (let i = level.head; i < level.queue.length; i++) {
    if (rem <= 0n) break;
    const ord = level.queue[i];
    if (!ord.active || ord.visibleQty === 0n) continue;
    if (stp !== "NONE" && ord.account === account) {
      if (stp === "CANCEL_NEWEST") return { rem, cancelled: true };
      continue;
    }
    const avail = ord.visibleQty + ord.hiddenQty;
    rem -= rem < avail ? rem : avail;
  }
  return { rem, cancelled: false };
}

/**
 * Collects and removes triggered pending stops for a symbol sorted by submission prio.
 */
function collectTriggeredStops(book: SymbolBook, minPx: bigint, maxPx: bigint): PendingStop[] {
  const triggered: PendingStop[] = [];
  for (const stop of book.pendingStops.values()) {
    const hit = stop.side === "BUY" ? stop.stopPrice <= maxPx : stop.stopPrice >= minPx;
    if (hit) triggered.push(stop);
  }
  triggered.sort((a, b) => a.prio - b.prio);
  for (const stop of triggered) {
    stop.active = false;
    book.pendingStops.delete(stop.id);
  }
  return triggered;
}

/**
 * Formats up to `depth` visible price levels from a side's heap without mutating it.
 */
function formatSideLevels(heap: BinaryHeap<PriceLevel>, depth: number): string {
  const popped: PriceLevel[] = [];
  const parts: string[] = [];
  while (parts.length < depth && heap.size() > 0) {
    const level = heap.pop() as PriceLevel;
    if (level.totalVisible === 0n) continue;
    popped.push(level);
    parts.push(`${level.price}:${level.totalVisible}`);
  }
  for (const p of popped) heap.push(p);
  return parts.length > 0 ? parts.join(",") : "NONE";
}

/**
 * Formats a BOOK query response line for a symbol.
 */
function formatBookLine(book: SymbolBook | undefined, symbol: string, depth: number): string {
  if (!book || depth <= 0) return `BOOK ${symbol} BIDS NONE ASKS NONE`;
  const bidsStr = formatSideLevels(book.bidsHeap, depth);
  const asksStr = formatSideLevels(book.asksHeap, depth);
  return `BOOK ${symbol} BIDS ${bidsStr} ASKS ${asksStr}`;
}

/**
 * Formats a STATS query response line for a symbol.
 */
function formatStatsLine(book: SymbolBook | undefined, symbol: string): string {
  if (!book) return `STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`;
  const s = book.stats;
  const last = s.lastTradePrice === null ? "NONE" : String(s.lastTradePrice);
  return (
    `STATS ${symbol} TRADES ${s.tradeCount} VOL ${s.totalVol} ` +
    `NOTIONAL ${s.totalNotional} LAST ${last} OPEN ${s.openCount} STOPS ${book.pendingStops.size}`
  );
}

/**
 * Coordinates order matching, STP, iceberg replenishment, and stop cascades.
 */
class MatchingCoordinator {
  private readonly orders: Map<bigint, TrackedOrder>;
  private readonly risk: RiskManager;
  private readonly out: string[];
  private tradeSeq = 0;
  private prioSeq = 0;

  constructor(orders: Map<bigint, TrackedOrder>, risk: RiskManager, out: string[]) {
    this.orders = orders;
    this.risk = risk;
    this.out = out;
  }

  /** Allocates the next global priority sequence number. */
  public nextPrio(): number {
    this.prioSeq += 1;
    return this.prioSeq;
  }

  /** Executes matching, remainder handling, and any triggered stop cascade. */
  public executeAndFinalize(
    book: SymbolBook,
    matchParams: MatchParams,
    remTemplate: Omit<RemainderParams, "rem" | "cancelledNewest">,
  ): void {
    const res = this.matchOrder(book, matchParams);
    this.finalizeRemainder(book, {
      ...remTemplate,
      rem: res.rem,
      cancelledNewest: res.cancelledNewest,
    });
    if (res.traded) {
      this.runStopCascade(book, res.minPx, res.maxPx);
    }
  }

  private matchOrder(book: SymbolBook, params: MatchParams): MatchResult {
    const oppSide: Side = params.side === "BUY" ? "SELL" : "BUY";
    const res: MatchResult = {
      traded: false, minPx: 0n, maxPx: 0n, cancelledNewest: false, rem: params.rem,
    };

    while (res.rem > 0n) {
      const level = book.bestLevel(oppSide);
      if (!level || !this.priceCrosses(params, level.price)) break;
      const resting = book.frontOrder(level);
      if (!resting) continue;
      if (params.stp !== "NONE" && resting.account === params.account) {
        if (this.handleStp(book, resting, params)) {
          res.cancelledNewest = true;
          break;
        }
        continue;
      }
      this.executeFill(book, level, resting, params, res);
    }
    return res;
  }

  private priceCrosses(params: MatchParams, levelPx: bigint): boolean {
    if (params.isMarket) return true;
    return params.side === "BUY" ? levelPx <= params.price : levelPx >= params.price;
  }

  private handleStp(book: SymbolBook, resting: RestingOrder, params: MatchParams): boolean {
    if (params.stp === "CANCEL_NEWEST") {
      this.out.push(`CANCELLED ${params.id} STP`);
      return true;
    }
    const totalRem = resting.visibleQty + resting.hiddenQty;
    this.risk.adjust(resting.account, -(totalRem * resting.price));
    book.removeResting(resting);
    this.orders.delete(resting.id);
    this.out.push(`CANCELLED ${resting.id} STP`);
    return false;
  }

  private executeFill(
    book: SymbolBook,
    level: PriceLevel,
    resting: RestingOrder,
    params: MatchParams,
    res: MatchResult,
  ): void {
    const fillQty = res.rem < resting.visibleQty ? res.rem : resting.visibleQty;
    const execPx = resting.price;
    this.recordTrade(book, params, resting, execPx, fillQty, res);

    res.rem -= fillQty;
    if (params.releaseIncomingOnFill) {
      this.risk.adjust(params.account, -(fillQty * params.price));
    }
    resting.visibleQty -= fillQty;
    level.totalVisible -= fillQty;
    this.risk.adjust(resting.account, -(fillQty * resting.price));

    if (resting.visibleQty === 0n) {
      this.handleDepletedResting(book, level, resting);
    }
  }

  private recordTrade(
    book: SymbolBook,
    params: MatchParams,
    resting: RestingOrder,
    execPx: bigint,
    fillQty: bigint,
    res: MatchResult,
  ): void {
    this.tradeSeq += 1;
    const buyId = params.side === "BUY" ? params.id : resting.id;
    const sellId = params.side === "SELL" ? params.id : resting.id;
    this.out.push(`TRADE ${this.tradeSeq} ${book.symbol} ${buyId} ${sellId} ${execPx} ${fillQty}`);

    book.stats.tradeCount += 1;
    book.stats.totalVol += fillQty;
    book.stats.totalNotional += fillQty * execPx;
    book.stats.lastTradePrice = execPx;
    if (!res.traded) {
      res.traded = true;
      res.minPx = execPx;
      res.maxPx = execPx;
    } else {
      if (execPx < res.minPx) res.minPx = execPx;
      if (execPx > res.maxPx) res.maxPx = execPx;
    }
  }

  private handleDepletedResting(book: SymbolBook, level: PriceLevel, resting: RestingOrder): void {
    if (resting.hiddenQty > 0n) {
      const slice = resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
      resting.visibleQty = slice;
      resting.hiddenQty -= slice;
      resting.prio = this.nextPrio();
      level.totalVisible += slice;
      level.head += 1;
      level.queue.push(resting);
      return;
    }
    if (level.totalVisible === 0n) {
      const map = resting.side === "BUY" ? book.bidsMap : book.asksMap;
      map.delete(level.price);
    }
    resting.active = false;
    book.stats.openCount -= 1;
    this.orders.delete(resting.id);
  }

  private finalizeRemainder(book: SymbolBook, params: RemainderParams): void {
    if (params.rem === 0n || params.cancelledNewest) return;
    if (params.type === "IOC") {
      this.out.push(`CANCELLED ${params.id} IOC`);
      return;
    }
    if (params.type === "MARKET") {
      this.out.push(`CANCELLED ${params.id} MARKET_UNFILLED`);
      return;
    }
    const isIceberg = params.type === "ICEBERG";
    const visibleQty = isIceberg && params.displayQty < params.rem ? params.displayQty : params.rem;
    const resting: RestingOrder = {
      id: params.id, account: params.account, symbol: book.symbol, side: params.side,
      isIceberg, price: params.price, visibleQty, hiddenQty: params.rem - visibleQty,
      displayQty: params.displayQty, prio: params.prio, stp: params.stp, active: true,
    };
    book.addResting(resting);
    this.orders.set(params.id, { kind: "RESTING", order: resting });
    if (params.addToRisk) {
      this.risk.adjust(params.account, params.rem * params.price);
    }
  }

  private runStopCascade(book: SymbolBook, initMinPx: bigint, initMaxPx: bigint): void {
    const queue = collectTriggeredStops(book, initMinPx, initMaxPx);
    let head = 0;
    while (head < queue.length) {
      const stop = queue[head++];
      this.out.push(`TRIGGERED ${stop.id}`);
      const prio = this.nextPrio();
      const res = this.matchOrder(book, {
        id: stop.id, account: stop.account, side: stop.side, isMarket: false,
        price: stop.price, rem: stop.qty, stp: stop.stp, releaseIncomingOnFill: true,
      });
      this.finalizeTriggeredStop(book, stop, prio, res);
      if (res.traded) {
        const more = collectTriggeredStops(book, res.minPx, res.maxPx);
        for (const s of more) queue.push(s);
      }
    }
  }

  private finalizeTriggeredStop(
    book: SymbolBook,
    stop: PendingStop,
    prio: number,
    res: MatchResult,
  ): void {
    if (res.cancelledNewest) {
      this.risk.adjust(stop.account, -(res.rem * stop.price));
      this.orders.delete(stop.id);
      return;
    }
    if (res.rem === 0n) {
      this.orders.delete(stop.id);
      return;
    }
    this.finalizeRemainder(book, {
      id: stop.id, account: stop.account, side: stop.side, type: "LIMIT",
      price: stop.price, rem: res.rem, displayQty: 0n, prio, stp: stop.stp,
      cancelledNewest: false, addToRisk: false,
    });
  }
}

/**
 * Aegis Limit Order Book and Continuous Clearing Engine.
 */
class ClearingEngine {
  private readonly books = new Map<string, SymbolBook>();
  private readonly orders = new Map<bigint, TrackedOrder>();
  private readonly risk = new RiskManager();
  private readonly out: string[] = [];
  private readonly matcher: MatchingCoordinator;

  constructor() {
    this.matcher = new MatchingCoordinator(this.orders, this.risk, this.out);
  }

  private getOrCreateBook(symbol: string): SymbolBook {
    let book = this.books.get(symbol);
    if (!book) {
      book = new SymbolBook(symbol);
      this.books.set(symbol, book);
    }
    return book;
  }

  /** Executes a single command line; returns false on END. */
  public processLine(line: string): boolean {
    const parts = line.trim().split(/\s+/);
    if (parts.length === 0 || parts[0] === "") return true;
    const cmd = parts[0];
    if (cmd === "END") return false;
    if (cmd === "RISK") this.risk.setLimit(parts[1], BigInt(parts[2]));
    else if (cmd === "PLACE") this.handlePlace(parts);
    else if (cmd === "CANCEL") this.handleCancel(BigInt(parts[1]));
    else if (cmd === "MODIFY") this.handleModify(BigInt(parts[1]), BigInt(parts[2]), BigInt(parts[3]));
    else if (cmd === "BOOK") this.handleBook(parts[1], Number(parts[2]));
    else if (cmd === "STATS") this.handleStats(parts[1]);
    return true;
  }

  /** Returns all accumulated output lines joined by newline. */
  public getOutput(): string {
    return this.out.length > 0 ? this.out.join("\n") + "\n" : "";
  }

  private handlePlace(parts: readonly string[]): void {
    const id = BigInt(parts[1]);
    const account = parts[2];
    const symbol = parts[3];
    const side = parts[4] as Side;
    const type = parts[5] as OrderType;
    const price = BigInt(parts[6]);
    const qty = BigInt(parts[7]);
    const extra = BigInt(parts[8]);
    const stp = parts[9] as StpMode;

    if ((type === "LIMIT" || type === "ICEBERG" || type === "STOP_LIMIT") &&
        this.risk.wouldExceed(account, qty * price)) {
      this.out.push(`REJECTED ${id} RISK_LIMIT`);
      return;
    }
    const book = this.getOrCreateBook(symbol);
    if (type === "STOP_LIMIT") {
      this.submitStopLimit(book, {
        id, account, symbol, side, price, qty, stopPrice: extra,
        prio: this.matcher.nextPrio(), stp, active: true,
      });
      return;
    }
    if (type === "FOK" && !canFillFok(book, side, price, qty, account, stp)) {
      this.out.push(`REJECTED ${id} FOK_UNFILLABLE`);
      return;
    }
    const prio = this.matcher.nextPrio();
    this.matcher.executeAndFinalize(
      book,
      { id, account, side, isMarket: type === "MARKET", price, rem: qty, stp, releaseIncomingOnFill: false },
      { id, account, side, type, price, displayQty: extra, prio, stp, addToRisk: true },
    );
  }

  private submitStopLimit(book: SymbolBook, stop: PendingStop): void {
    book.pendingStops.set(stop.id, stop);
    this.orders.set(stop.id, { kind: "STOP", order: stop });
    this.risk.adjust(stop.account, stop.qty * stop.price);
  }

  private handleCancel(id: bigint): void {
    const tracked = this.orders.get(id);
    if (!tracked) {
      this.out.push(`ERR ${id} NOT_FOUND`);
      return;
    }
    this.orders.delete(id);
    if (tracked.kind === "STOP") {
      const stop = tracked.order;
      stop.active = false;
      this.books.get(stop.symbol)?.pendingStops.delete(id);
      this.risk.adjust(stop.account, -(stop.qty * stop.price));
    } else {
      const ord = tracked.order;
      this.risk.adjust(ord.account, -((ord.visibleQty + ord.hiddenQty) * ord.price));
      this.books.get(ord.symbol)?.removeResting(ord);
    }
    this.out.push(`CANCELLED ${id} USER`);
  }

  private handleModify(id: bigint, newPrice: bigint, newQty: bigint): void {
    const tracked = this.orders.get(id);
    if (!tracked || tracked.kind !== "RESTING") {
      this.out.push(`ERR ${id} NOT_MODIFIABLE`);
      return;
    }
    const ord = tracked.order;
    const oldTotal = ord.visibleQty + ord.hiddenQty;
    const oldNotional = oldTotal * ord.price;
    const newNotional = newQty * newPrice;
    if (this.risk.wouldExceed(ord.account, newNotional - oldNotional)) {
      this.out.push(`REJECTED ${id} RISK_LIMIT`);
      return;
    }
    this.out.push(`MODIFIED ${id}`);
    this.risk.adjust(ord.account, -oldNotional);
    const book = this.books.get(ord.symbol) as SymbolBook;

    if (newPrice === ord.price && newQty <= oldTotal) {
      this.shrinkInPlace(book, ord, newQty, newNotional);
      return;
    }
    this.replaceAndRematch(book, ord, newPrice, newQty);
  }

  private shrinkInPlace(book: SymbolBook, ord: RestingOrder, newQty: bigint, newNotional: bigint): void {
    const map = ord.side === "BUY" ? book.bidsMap : book.asksMap;
    const level = map.get(ord.price);
    const newVis = ord.isIceberg && ord.visibleQty < newQty ? ord.visibleQty : newQty;
    if (level) level.totalVisible += newVis - ord.visibleQty;
    ord.visibleQty = newVis;
    ord.hiddenQty = newQty - newVis;
    this.risk.adjust(ord.account, newNotional);
  }

  private replaceAndRematch(book: SymbolBook, ord: RestingOrder, newPrice: bigint, newQty: bigint): void {
    const { id, account, side, isIceberg, displayQty, stp } = ord;
    book.removeResting(ord);
    this.orders.delete(id);
    const prio = this.matcher.nextPrio();
    this.matcher.executeAndFinalize(
      book,
      { id, account, side, isMarket: false, price: newPrice, rem: newQty, stp, releaseIncomingOnFill: false },
      { id, account, side, type: isIceberg ? "ICEBERG" : "LIMIT", price: newPrice, displayQty, prio, stp, addToRisk: true },
    );
  }

  private handleBook(symbol: string, depth: number): void {
    this.out.push(formatBookLine(this.books.get(symbol), symbol, depth));
  }

  private handleStats(symbol: string): void {
    this.out.push(formatStatsLine(this.books.get(symbol), symbol));
  }
}

/**
 * Reads commands from stdin and writes engine output to stdout.
 */
function main(): void {
  const input = fs.readFileSync(0, "utf8");
  const engine = new ClearingEngine();
  const lines = input.split(/\r?\n/);
  for (const line of lines) {
    if (!engine.processLine(line)) break;
  }
  const output = engine.getOutput();
  if (output.length > 0) {
    process.stdout.write(output);
  }
}

main();
```

## Model: `gemini-hydrogen-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2762.5 ms | **Stress Time:** 415.1 ms
- **Single-File Compliant:** True

```typescript
import * as fs from 'node:fs';

type Side = 'BUY' | 'SELL';
type OrderType = 'LIMIT' | 'MARKET' | 'IOC' | 'FOK' | 'ICEBERG' | 'STOP_LIMIT';
type StpMode = 'NONE' | 'CANCEL_NEWEST' | 'CANCEL_OLDEST';
type OrderStatus = 'RESTING' | 'PENDING_STOP';

interface Account {
  maxNotional: bigint | null;
  openNotional: bigint;
}

interface Order {
  id: bigint;
  account: string;
  symbol: string;
  side: Side;
  type: OrderType;
  price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  displayQty: bigint;
  stopPrice: bigint;
  stp: StpMode;
  prio: bigint;
  status: OrderStatus;
  level: PriceLevel | null;
  prev: Order | null;
  next: Order | null;
}

class PriceLevel {
  price: bigint;
  head: Order | null;
  tail: Order | null;
  totalVisibleQty: bigint;
  totalAllQty: bigint;
  accountQty: Map<string, bigint>;

  constructor(price: bigint) {
    this.price = price;
    this.head = null;
    this.tail = null;
    this.totalVisibleQty = 0n;
    this.totalAllQty = 0n;
    this.accountQty = new Map();
  }

  pushBack(order: Order): void {
    order.level = this;
    order.prev = this.tail;
    order.next = null;
    if (this.tail !== null) {
      this.tail.next = order;
    } else {
      this.head = order;
    }
    this.tail = order;
    this.totalVisibleQty += order.visibleQty;
    const total = order.visibleQty + order.hiddenQty;
    this.totalAllQty += total;
    this.accountQty.set(order.account, (this.accountQty.get(order.account) ?? 0n) + total);
  }

  remove(order: Order): void {
    if (order.prev !== null) {
      order.prev.next = order.next;
    } else {
      this.head = order.next;
    }
    if (order.next !== null) {
      order.next.prev = order.prev;
    } else {
      this.tail = order.prev;
    }
    order.prev = null;
    order.next = null;
    order.level = null;

    this.totalVisibleQty -= order.visibleQty;
    const total = order.visibleQty + order.hiddenQty;
    this.totalAllQty -= total;
    const prevAcc = this.accountQty.get(order.account) ?? 0n;
    const nextAcc = prevAcc - total;
    if (nextAcc <= 0n) {
      this.accountQty.delete(order.account);
    } else {
      this.accountQty.set(order.account, nextAcc);
    }
  }

  isEmpty(): boolean {
    return this.head === null;
  }
}

class Heap<T> {
  private data: T[];
  private cmp: (a: T, b: T) => number;

  constructor(cmp: (a: T, b: T) => number) {
    this.data = [];
    this.cmp = cmp;
  }

  get size(): number {
    return this.data.length;
  }

  peek(): T | undefined {
    return this.data[0];
  }

  push(val: T): void {
    this.data.push(val);
    this.siftUp(this.data.length - 1);
  }

  pop(): T | undefined {
    const n = this.data.length;
    if (n === 0) return undefined;
    const top = this.data[0];
    const last = this.data.pop()!;
    if (n > 1) {
      this.data[0] = last;
      this.siftDown(0);
    }
    return top;
  }

  private siftUp(idx: number): void {
    const item = this.data[idx];
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      const pItem = this.data[parent];
      if (this.cmp(item, pItem) >= 0) break;
      this.data[idx] = pItem;
      idx = parent;
    }
    this.data[idx] = item;
  }

  private siftDown(idx: number): void {
    const n = this.data.length;
    const item = this.data[idx];
    const half = n >> 1;
    while (idx < half) {
      let child = (idx << 1) + 1;
      let cItem = this.data[child];
      const right = child + 1;
      if (right < n && this.cmp(this.data[right], cItem) < 0) {
        child = right;
        cItem = this.data[right];
      }
      if (this.cmp(item, cItem) <= 0) break;
      this.data[idx] = cItem;
      idx = child;
    }
    this.data[idx] = item;
  }
}

class BookSide {
  levels: Map<bigint, PriceLevel>;
  heap: Heap<bigint>;
  inHeap: Set<bigint>;

  constructor(isBid: boolean) {
    this.levels = new Map();
    this.inHeap = new Set();
    this.heap = new Heap(
      isBid
        ? (a, b) => (a > b ? -1 : a < b ? 1 : 0)
        : (a, b) => (a < b ? -1 : a > b ? 1 : 0)
    );
  }

  getBestLevel(): PriceLevel | null {
    while (this.heap.size > 0) {
      const p = this.heap.peek()!;
      const lvl = this.levels.get(p);
      if (lvl !== undefined && !lvl.isEmpty()) {
        return lvl;
      }
      this.heap.pop();
      this.inHeap.delete(p);
    }
    return null;
  }

  getOrCreateLevel(price: bigint): PriceLevel {
    let lvl = this.levels.get(price);
    if (lvl === undefined) {
      lvl = new PriceLevel(price);
      this.levels.set(price, lvl);
      if (!this.inHeap.has(price)) {
        this.inHeap.add(price);
        this.heap.push(price);
      }
    }
    return lvl;
  }

  deleteLevelIfEmpty(lvl: PriceLevel): void {
    if (lvl.isEmpty()) {
      this.levels.delete(lvl.price);
    }
  }

  topLevels(depth: bigint): Array<{ price: bigint; qty: bigint }> {
    const res: Array<{ price: bigint; qty: bigint }> = [];
    if (depth <= 0n || this.levels.size === 0) return res;
    const popped: bigint[] = [];
    const target = depth < BigInt(this.levels.size) ? Number(depth) : this.levels.size;
    while (res.length < target && this.heap.size > 0) {
      const p = this.heap.pop()!;
      this.inHeap.delete(p);
      const lvl = this.levels.get(p);
      if (lvl !== undefined && !lvl.isEmpty()) {
        res.push({ price: p, qty: lvl.totalVisibleQty });
        popped.push(p);
      }
    }
    for (let i = 0; i < popped.length; i++) {
      const p = popped[i];
      if (!this.inHeap.has(p)) {
        this.inHeap.add(p);
        this.heap.push(p);
      }
    }
    return res;
  }
}

interface SymbolBook {
  symbol: string;
  bids: BookSide;
  asks: BookSide;
  buyStops: Heap<Order>;
  sellStops: Heap<Order>;
  pendingStopIds: Set<bigint>;
  tradeCount: bigint;
  totalVol: bigint;
  totalNotional: bigint;
  lastTradePrice: bigint | null;
  openCount: bigint;
  stopsCount: bigint;
}

class MatchingEngine {
  private accounts: Map<string, Account> = new Map();
  private symbols: Map<string, SymbolBook> = new Map();
  private orders: Map<bigint, Order> = new Map();
  private tradeSeq = 0n;
  private nextPrio = 0n;
  private out: string[] = [];

  private getAccount(name: string): Account {
    let acc = this.accounts.get(name);
    if (acc === undefined) {
      acc = { maxNotional: null, openNotional: 0n };
      this.accounts.set(name, acc);
    }
    return acc;
  }

  private getSymbol(name: string): SymbolBook {
    let sb = this.symbols.get(name);
    if (sb === undefined) {
      sb = {
        symbol: name,
        bids: new BookSide(true),
        asks: new BookSide(false),
        buyStops: new Heap((a, b) =>
          a.stopPrice < b.stopPrice ? -1 : a.stopPrice > b.stopPrice ? 1 : a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0
        ),
        sellStops: new Heap((a, b) =>
          a.stopPrice > b.stopPrice ? -1 : a.stopPrice < b.stopPrice ? 1 : a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0
        ),
        pendingStopIds: new Set(),
        tradeCount: 0n,
        totalVol: 0n,
        totalNotional: 0n,
        lastTradePrice: null,
        openCount: 0n,
        stopsCount: 0n,
      };
      this.symbols.set(name, sb);
    }
    return sb;
  }

  private emit(line: string): void {
    this.out.push(line);
  }

  flushOutput(): string {
    return this.out.length === 0 ? '' : this.out.join('\n') + '\n';
  }

  handleRisk(accountName: string, maxNotional: bigint): void {
    const acc = this.getAccount(accountName);
    acc.maxNotional = maxNotional;
  }

  handlePlace(
    id: bigint,
    accountName: string,
    symbolName: string,
    side: Side,
    type: OrderType,
    price: bigint,
    qty: bigint,
    extra: bigint,
    stp: StpMode
  ): void {
    const acc = this.getAccount(accountName);

    if (type === 'LIMIT' || type === 'ICEBERG' || type === 'STOP_LIMIT') {
      if (acc.maxNotional !== null && acc.openNotional + qty * price > acc.maxNotional) {
        this.emit(`REJECTED ${id} RISK_LIMIT`);
        return;
      }
    }

    const sb = this.getSymbol(symbolName);

    if (type === 'STOP_LIMIT') {
      const prio = ++this.nextPrio;
      const order: Order = {
        id,
        account: accountName,
        symbol: symbolName,
        side,
        type,
        price,
        visibleQty: qty,
        hiddenQty: 0n,
        displayQty: 0n,
        stopPrice: extra,
        stp,
        prio,
        status: 'PENDING_STOP',
        level: null,
        prev: null,
        next: null,
      };
      acc.openNotional += qty * price;
      this.orders.set(id, order);
      sb.pendingStopIds.add(id);
      sb.stopsCount += 1n;
      if (side === 'BUY') {
        sb.buyStops.push(order);
      } else {
        sb.sellStops.push(order);
      }
      return;
    }

    if (type === 'FOK') {
      if (!this.simulateFok(sb, side, price, qty, accountName, stp)) {
        this.emit(`REJECTED ${id} FOK_UNFILLABLE`);
        return;
      }
    }

    const prio = ++this.nextPrio;
    const displayQty = type === 'ICEBERG' ? extra : 0n;
    const order: Order = {
      id,
      account: accountName,
      symbol: symbolName,
      side,
      type,
      price,
      visibleQty: qty,
      hiddenQty: 0n,
      displayQty,
      stopPrice: 0n,
      stp,
      prio,
      status: 'RESTING',
      level: null,
      prev: null,
      next: null,
    };

    const tradeRange = this.matchAndRest(sb, order, qty, false);
    if (tradeRange !== null) {
      this.runStopCascade(sb, tradeRange.minPx, tradeRange.maxPx);
    }
  }

  private simulateFok(
    sb: SymbolBook,
    side: Side,
    price: bigint,
    qty: bigint,
    account: string,
    stp: StpMode
  ): boolean {
    const oppSide = side === 'BUY' ? sb.asks : sb.bids;
    let rem = qty;
    const popped: bigint[] = [];
    let fillable = false;

    while (rem > 0n && oppSide.heap.size > 0) {
      const lvlPrice = oppSide.heap.pop()!;
      oppSide.inHeap.delete(lvlPrice);
      const lvl = oppSide.levels.get(lvlPrice);
      if (lvl === undefined || lvl.isEmpty()) {
        continue;
      }
      popped.push(lvlPrice);

      const crosses = side === 'BUY' ? lvlPrice <= price : lvlPrice >= price;
      if (!crosses) {
        break;
      }

      if (stp === 'NONE') {
        if (rem <= lvl.totalAllQty) {
          rem = 0n;
          fillable = true;
          break;
        }
        rem -= lvl.totalAllQty;
      } else if (stp === 'CANCEL_OLDEST') {
        const selfQty = lvl.accountQty.get(account) ?? 0n;
        const avail = lvl.totalAllQty - selfQty;
        if (rem <= avail) {
          rem = 0n;
          fillable = true;
          break;
        }
        rem -= avail;
      } else {
        // CANCEL_NEWEST: exact FIFO simulation within this price level
        const q: Array<{ account: string; vis: bigint; hid: bigint; disp: bigint }> = [];
        let cur = lvl.head;
        while (cur !== null) {
          q.push({
            account: cur.account,
            vis: cur.visibleQty,
            hid: cur.hiddenQty,
            disp: cur.displayQty,
          });
          cur = cur.next;
        }
        let h = 0;
        let hitStp = false;
        while (h < q.length && rem > 0n) {
          const o = q[h++];
          if (o.account === account) {
            hitStp = true;
            break;
          }
          const take = rem < o.vis ? rem : o.vis;
          rem -= take;
          o.vis -= take;
          if (o.vis === 0n && o.hid > 0n) {
            const rep = o.disp < o.hid ? o.disp : o.hid;
            o.vis = rep;
            o.hid -= rep;
            q.push(o);
          }
        }
        if (hitStp) {
          break;
        }
        if (rem === 0n) {
          fillable = true;
          break;
        }
      }
    }

    for (let i = 0; i < popped.length; i++) {
      const p = popped[i];
      if (!oppSide.inHeap.has(p)) {
        oppSide.inHeap.add(p);
        oppSide.heap.push(p);
      }
    }
    return fillable;
  }

  private matchAndRest(
    sb: SymbolBook,
    incoming: Order,
    initialQty: bigint,
    alreadyInOpenNotional: boolean
  ): { minPx: bigint; maxPx: bigint } | null {
    const oppSide = incoming.side === 'BUY' ? sb.asks : sb.bids;
    const ownSide = incoming.side === 'BUY' ? sb.bids : sb.asks;
    const incAcc = this.getAccount(incoming.account);

    let rem = initialQty;
    let terminatedByStp = false;
    let minPx: bigint | null = null;
    let maxPx: bigint | null = null;

    while (rem > 0n) {
      const bestLevel = oppSide.getBestLevel();
      if (bestLevel === null) break;

      const crosses =
        incoming.type === 'MARKET' ||
        (incoming.side === 'BUY' ? bestLevel.price <= incoming.price : bestLevel.price >= incoming.price);
      if (!crosses) break;

      const resting = bestLevel.head!;
      if (incoming.account === resting.account && incoming.stp !== 'NONE') {
        if (incoming.stp === 'CANCEL_NEWEST') {
          this.emit(`CANCELLED ${incoming.id} STP`);
          if (alreadyInOpenNotional) {
            incAcc.openNotional -= rem * incoming.price;
          }
          rem = 0n;
          terminatedByStp = true;
          break;
        } else {
          // CANCEL_OLDEST
          const restTotal = resting.visibleQty + resting.hiddenQty;
          const restAcc = this.getAccount(resting.account);
          restAcc.openNotional -= restTotal * resting.price;
          bestLevel.remove(resting);
          oppSide.deleteLevelIfEmpty(bestLevel);
          this.orders.delete(resting.id);
          sb.openCount -= 1n;
          this.emit(`CANCELLED ${resting.id} STP`);
          continue;
        }
      }

      const fillQty = rem < resting.visibleQty ? rem : resting.visibleQty;
      const execPrice = resting.price;
      this.tradeSeq += 1n;
      const buyId = incoming.side === 'BUY' ? incoming.id : resting.id;
      const sellId = incoming.side === 'SELL' ? incoming.id : resting.id;
      this.emit(`TRADE ${this.tradeSeq} ${sb.symbol} ${buyId} ${sellId} ${execPrice} ${fillQty}`);

      sb.tradeCount += 1n;
      sb.totalVol += fillQty;
      sb.totalNotional += fillQty * execPrice;
      sb.lastTradePrice = execPrice;

      if (minPx === null || execPrice < minPx) minPx = execPrice;
      if (maxPx === null || execPrice > maxPx) maxPx = execPrice;

      rem -= fillQty;
      resting.visibleQty -= fillQty;
      bestLevel.totalVisibleQty -= fillQty;
      bestLevel.totalAllQty -= fillQty;
      const prevAccQty = bestLevel.accountQty.get(resting.account) ?? 0n;
      const nextAccQty = prevAccQty - fillQty;
      if (nextAccQty <= 0n) {
        bestLevel.accountQty.delete(resting.account);
      } else {
        bestLevel.accountQty.set(resting.account, nextAccQty);
      }

      const restAcc = this.getAccount(resting.account);
      restAcc.openNotional -= fillQty * resting.price;

      if (alreadyInOpenNotional) {
        incAcc.openNotional -= fillQty * incoming.price;
      }

      if (resting.visibleQty === 0n) {
        if (resting.hiddenQty > 0n) {
          const rep = resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
          resting.visibleQty = rep;
          resting.hiddenQty -= rep;
          resting.prio = ++this.nextPrio;
          // Move to back of FIFO queue at same price level
          bestLevel.totalVisibleQty += rep;
          if (bestLevel.head !== bestLevel.tail) {
            bestLevel.head = resting.next;
            if (bestLevel.head !== null) {
              bestLevel.head.prev = null;
            }
            resting.prev = bestLevel.tail;
            resting.next = null;
            bestLevel.tail!.next = resting;
            bestLevel.tail = resting;
          }
        } else {
          bestLevel.remove(resting);
          oppSide.deleteLevelIfEmpty(bestLevel);
          this.orders.delete(resting.id);
          sb.openCount -= 1n;
        }
      }
    }

    if (rem > 0n && !terminatedByStp) {
      if (incoming.type === 'LIMIT') {
        incoming.visibleQty = rem;
        incoming.hiddenQty = 0n;
        incoming.status = 'RESTING';
        const lvl = ownSide.getOrCreateLevel(incoming.price);
        lvl.pushBack(incoming);
        this.orders.set(incoming.id, incoming);
        sb.openCount += 1n;
        if (!alreadyInOpenNotional) {
          incAcc.openNotional += rem * incoming.price;
        }
      } else if (incoming.type === 'ICEBERG') {
        const vis = incoming.displayQty < rem ? incoming.displayQty : rem;
        incoming.visibleQty = vis;
        incoming.hiddenQty = rem - vis;
        incoming.status = 'RESTING';
        const lvl = ownSide.getOrCreateLevel(incoming.price);
        lvl.pushBack(incoming);
        this.orders.set(incoming.id, incoming);
        sb.openCount += 1n;
        if (!alreadyInOpenNotional) {
          incAcc.openNotional += rem * incoming.price;
        }
      } else if (incoming.type === 'IOC') {
        this.emit(`CANCELLED ${incoming.id} IOC`);
      } else if (incoming.type === 'MARKET') {
        this.emit(`CANCELLED ${incoming.id} MARKET_UNFILLED`);
      }
    } else {
      this.orders.delete(incoming.id);
    }

    return minPx !== null && maxPx !== null ? { minPx, maxPx } : null;
  }

  private collectTriggeredStops(sb: SymbolBook, minPx: bigint, maxPx: bigint): Order[] {
    const triggered: Order[] = [];

    while (sb.buyStops.size > 0) {
      const top = sb.buyStops.peek()!;
      if (!sb.pendingStopIds.has(top.id)) {
        sb.buyStops.pop();
        continue;
      }
      if (top.stopPrice <= maxPx) {
        sb.buyStops.pop();
        sb.pendingStopIds.delete(top.id);
        sb.stopsCount -= 1n;
        triggered.push(top);
      } else {
        break;
      }
    }

    while (sb.sellStops.size > 0) {
      const top = sb.sellStops.peek()!;
      if (!sb.pendingStopIds.has(top.id)) {
        sb.sellStops.pop();
        continue;
      }
      if (top.stopPrice >= minPx) {
        sb.sellStops.pop();
        sb.pendingStopIds.delete(top.id);
        sb.stopsCount -= 1n;
        triggered.push(top);
      } else {
        break;
      }
    }

    triggered.sort((a, b) => (a.prio < b.prio ? -1 : a.prio > b.prio ? 1 : 0));
    return triggered;
  }

  private runStopCascade(sb: SymbolBook, initialMinPx: bigint, initialMaxPx: bigint): void {
    const queue = this.collectTriggeredStops(sb, initialMinPx, initialMaxPx);
    let qIdx = 0;

    while (qIdx < queue.length) {
      const s = queue[qIdx++];
      this.emit(`TRIGGERED ${s.id}`);
      s.prio = ++this.nextPrio;
      s.type = 'LIMIT';
      const qty = s.visibleQty;
      const tradeRange = this.matchAndRest(sb, s, qty, true);
      if (tradeRange !== null) {
        const more = this.collectTriggeredStops(sb, tradeRange.minPx, tradeRange.maxPx);
        for (let i = 0; i < more.length; i++) {
          queue.push(more[i]);
        }
      }
    }
  }

  handleCancel(id: bigint): void {
    const order = this.orders.get(id);
    if (order === undefined) {
      this.emit(`ERR ${id} NOT_FOUND`);
      return;
    }

    const sb = this.getSymbol(order.symbol);
    const acc = this.getAccount(order.account);

    if (order.status === 'PENDING_STOP') {
      sb.pendingStopIds.delete(id);
      sb.stopsCount -= 1n;
      acc.openNotional -= order.visibleQty * order.price;
      this.orders.delete(id);
      this.emit(`CANCELLED ${id} USER`);
      return;
    }

    // RESTING
    const totalQty = order.visibleQty + order.hiddenQty;
    acc.openNotional -= totalQty * order.price;
    const lvl = order.level!;
    lvl.remove(order);
    const sideBook = order.side === 'BUY' ? sb.bids : sb.asks;
    sideBook.deleteLevelIfEmpty(lvl);
    sb.openCount -= 1n;
    this.orders.delete(id);
    this.emit(`CANCELLED ${id} USER`);
  }

  handleModify(id: bigint, newPrice: bigint, newQty: bigint): void {
    const order = this.orders.get(id);
    if (order === undefined || order.status !== 'RESTING') {
      this.emit(`ERR ${id} NOT_MODIFIABLE`);
      return;
    }

    const acc = this.getAccount(order.account);
    const oldTotalQty = order.visibleQty + order.hiddenQty;
    const oldPrice = order.price;

    if (
      acc.maxNotional !== null &&
      acc.openNotional - oldTotalQty * oldPrice + newQty * newPrice > acc.maxNotional
    ) {
      this.emit(`REJECTED ${id} RISK_LIMIT`);
      return;
    }

    this.emit(`MODIFIED ${id}`);
    acc.openNotional -= oldTotalQty * oldPrice;

    const lvl = order.level!;
    const sb = this.getSymbol(order.symbol);

    if (newPrice === oldPrice && newQty <= oldTotalQty) {
      // Case 1: Priority preserved
      const oldVis = order.visibleQty;
      let newVis: bigint;
      let newHid: bigint;
      if (order.type === 'LIMIT') {
        newVis = newQty;
        newHid = 0n;
      } else {
        newVis = oldVis < newQty ? oldVis : newQty;
        newHid = newQty - newVis;
      }

      lvl.totalVisibleQty += newVis - oldVis;
      lvl.totalAllQty += newQty - oldTotalQty;
      const prevAcc = lvl.accountQty.get(order.account) ?? 0n;
      const nextAcc = prevAcc + (newQty - oldTotalQty);
      if (nextAcc <= 0n) {
        lvl.accountQty.delete(order.account);
      } else {
        lvl.accountQty.set(order.account, nextAcc);
      }

      order.visibleQty = newVis;
      order.hiddenQty = newHid;
      acc.openNotional += newQty * newPrice;
    } else {
      // Case 2: Priority reset & re-match
      lvl.remove(order);
      const sideBook = order.side === 'BUY' ? sb.bids : sb.asks;
      sideBook.deleteLevelIfEmpty(lvl);
      sb.openCount -= 1n;

      order.price = newPrice;
      order.prio = ++this.nextPrio;
      const tradeRange = this.matchAndRest(sb, order, newQty, false);
      if (tradeRange !== null) {
        this.runStopCascade(sb, tradeRange.minPx, tradeRange.maxPx);
      }
    }
  }

  handleBook(symbolName: string, depth: bigint): void {
    const sb = this.symbols.get(symbolName);
    if (sb === undefined || depth <= 0n) {
      this.emit(`BOOK ${symbolName} BIDS NONE ASKS NONE`);
      return;
    }
    const bids = sb.bids.topLevels(depth);
    const asks = sb.asks.topLevels(depth);
    const bidsStr = bids.length === 0 ? 'NONE' : bids.map((x) => `${x.price}:${x.qty}`).join(',');
    const asksStr = asks.length === 0 ? 'NONE' : asks.map((x) => `${x.price}:${x.qty}`).join(',');
    this.emit(`BOOK ${symbolName} BIDS ${bidsStr} ASKS ${asksStr}`);
  }

  handleStats(symbolName: string): void {
    const sb = this.symbols.get(symbolName);
    if (sb === undefined) {
      this.emit(`STATS ${symbolName} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`);
      return;
    }
    const lastStr = sb.lastTradePrice === null ? 'NONE' : sb.lastTradePrice.toString();
    this.emit(
      `STATS ${symbolName} TRADES ${sb.tradeCount} VOL ${sb.totalVol} NOTIONAL ${sb.totalNotional} LAST ${lastStr} OPEN ${sb.openCount} STOPS ${sb.stopsCount}`
    );
  }
}

function main(): void {
  const input = fs.readFileSync(0, 'utf8');
  const lines = input.split(/\r?\n/);
  const engine = new MatchingEngine();

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (line.length === 0) continue;
    const tokens = line.split(/\s+/);
    const cmd = tokens[0];
    if (cmd === 'END') break;

    if (cmd === 'RISK') {
      engine.handleRisk(tokens[1], BigInt(tokens[2]));
    } else if (cmd === 'PLACE') {
      engine.handlePlace(
        BigInt(tokens[1]),
        tokens[2],
        tokens[3],
        tokens[4] as Side,
        tokens[5] as OrderType,
        BigInt(tokens[6]),
        BigInt(tokens[7]),
        BigInt(tokens[8]),
        tokens[9] as StpMode
      );
    } else if (cmd === 'CANCEL') {
      engine.handleCancel(BigInt(tokens[1]));
    } else if (cmd === 'MODIFY') {
      engine.handleModify(BigInt(tokens[1]), BigInt(tokens[2]), BigInt(tokens[3]));
    } else if (cmd === 'BOOK') {
      engine.handleBook(tokens[1], BigInt(tokens[2]));
    } else if (cmd === 'STATS') {
      engine.handleStats(tokens[1]);
    }
  }

  const output = engine.flushOutput();
  if (output.length > 0) {
    process.stdout.write(output);
  }
}

main();
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3047.5 ms | **Stress Time:** 382.0 ms
- **Single-File Compliant:** True

```typescript
import fs from "node:fs";

type Side = "BUY" | "SELL";
type OrderType = "LIMIT" | "MARKET" | "IOC" | "FOK" | "ICEBERG" | "STOP_LIMIT";
type StpMode = "NONE" | "CANCEL_NEWEST" | "CANCEL_OLDEST";

interface RestingOrder {
  readonly orderId: string;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly orderType: "LIMIT" | "ICEBERG";
  readonly price: number;
  visibleQty: number;
  hiddenQty: number;
  readonly displayQty: number;
  readonly prio: number;
  readonly stp: StpMode;
  active: boolean;
}

interface PendingStop {
  readonly orderId: string;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly price: number;
  readonly qty: number;
  readonly stopPrice: number;
  readonly prio: number;
  readonly stp: StpMode;
  active: boolean;
}

interface IncomingOrder {
  readonly orderId: string;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly orderType: Exclude<OrderType, "STOP_LIMIT">;
  readonly price: number;
  rem: number;
  readonly displayQty: number;
  readonly stp: StpMode;
}

interface MatchBounds {
  trades: number;
  minPx: number;
  maxPx: number;
  stoppedByNewest: boolean;
}

interface SymbolStats {
  tradeCount: number;
  totalVol: bigint;
  totalNotional: bigint;
  lastPrice: number | null;
  openCount: number;
  stopCount: number;
}

interface FifoSlice {
  visibleQty: number;
  hiddenQty: number;
  readonly displayQty: number;
}

/**
 * Generic binary heap ordered by a caller-supplied strict weak comparator.
 */
class BinaryHeap<T> {
  private readonly items: T[] = [];
  private readonly lessThan: (a: T, b: T) => boolean;

  /**
   * Create a binary heap with the given ordering predicate.
   */
  constructor(lessThan: (a: T, b: T) => boolean) {
    this.lessThan = lessThan;
  }

  /**
   * Number of elements currently stored in the heap.
   */
  get size(): number {
    return this.items.length;
  }

  /**
   * Return the highest-priority element without removing it.
   */
  peek(): T | undefined {
    return this.items[0];
  }

  /**
   * Insert an element into the heap.
   */
  push(item: T): void {
    this.items.push(item);
    this.siftUp(this.items.length - 1);
  }

  /**
   * Remove and return the highest-priority element, or undefined if empty.
   */
  pop(): T | undefined {
    const len = this.items.length;
    if (len === 0) return undefined;
    const top = this.items[0];
    const last = this.items.pop();
    if (len > 1 && last !== undefined) {
      this.items[0] = last;
      this.siftDown(0);
    }
    return top;
  }

  private swap(i: number, j: number): void {
    const tmp = this.items[i];
    this.items[i] = this.items[j];
    this.items[j] = tmp;
  }

  private siftUp(idx: number): void {
    let cur = idx;
    while (cur > 0) {
      const parent = (cur - 1) >> 1;
      if (!this.lessThan(this.items[cur], this.items[parent])) break;
      this.swap(cur, parent);
      cur = parent;
    }
  }

  private siftDown(idx: number): void {
    let cur = idx;
    const len = this.items.length;
    while (true) {
      const best = this.bestChild(cur, len);
      if (best === cur) break;
      this.swap(cur, best);
      cur = best;
    }
  }

  private bestChild(cur: number, len: number): number {
    const left = (cur << 1) + 1;
    if (left >= len) return cur;
    const right = left + 1;
    const child = right < len && this.lessThan(this.items[right], this.items[left]) ? right : left;
    return this.lessThan(this.items[child], this.items[cur]) ? child : cur;
  }
}

/**
 * Tracks per-account open notional exposure and pre-trade risk caps.
 */
class RiskLedger {
  private readonly maxNotionals: Map<string, bigint> = new Map();
  private readonly openNotionals: Map<string, bigint> = new Map();

  /**
   * Set or update an account's maximum open-notional cap.
   */
  setLimit(account: string, maxNotional: bigint): void {
    this.maxNotionals.set(account, maxNotional);
  }

  /**
   * Check whether adjusting open notional by `delta` stays within the account's cap.
   */
  canAdjust(account: string, delta: bigint): boolean {
    const cap = this.maxNotionals.get(account);
    if (cap === undefined) return true;
    const current = this.openNotionals.get(account) ?? 0n;
    return current + delta <= cap;
  }

  /**
   * Adjust open notional exposure for an account by `delta`.
   */
  adjustOpen(account: string, delta: bigint): void {
    if (delta === 0n) return;
    const current = this.openNotionals.get(account) ?? 0n;
    this.openNotionals.set(account, current + delta);
  }
}

/**
 * FIFO queue of resting orders at a single price level.
 */
class PriceLevel {
  readonly price: number;
  visibleQty: number = 0;
  inHeap: boolean = false;
  queue: RestingOrder[] = [];
  head: number = 0;

  /**
   * Create a price level for `price`.
   */
  constructor(price: number) {
    this.price = price;
  }

  /**
   * Append a resting order and update visible quantity.
   */
  enqueue(order: RestingOrder): void {
    this.visibleQty += order.visibleQty;
    this.queue.push(order);
  }

  /**
   * Return the next active resting order at the front of the queue.
   */
  peekFront(): RestingOrder | undefined {
    while (this.head < this.queue.length) {
      const order = this.queue[this.head];
      if (order.active && order.visibleQty > 0) return order;
      this.head += 1;
    }
    if (this.queue.length > 0) {
      this.queue.length = 0;
      this.head = 0;
    }
    return undefined;
  }

  /**
   * Advance past the front order and compact the queue when half-consumed.
   */
  consumeFront(): void {
    this.head += 1;
    if (this.head > 64 && this.head * 2 >= this.queue.length) {
      this.queue = this.queue.slice(this.head);
      this.head = 0;
    }
  }
}

/**
 * Simulate consuming `slice` against `rem`, enqueueing any iceberg replenishment.
 */
function consumeFokSlice(rem: number, slice: FifoSlice, replenished: FifoSlice[]): number {
  const fill = Math.min(rem, slice.visibleQty);
  const nextRem = rem - fill;
  if (fill === slice.visibleQty && slice.hiddenQty > 0 && nextRem > 0) {
    const nextVis = Math.min(slice.displayQty, slice.hiddenQty);
    replenished.push({
      visibleQty: nextVis,
      hiddenQty: slice.hiddenQty - nextVis,
      displayQty: slice.displayQty,
    });
  }
  return nextRem;
}

/**
 * Simulate filling an incoming FOK order across a single price level without mutating state.
 */
function simulateLevelFok(
  level: PriceLevel,
  incoming: IncomingOrder,
  initialRem: number,
): { rem: number; abortedByStp: boolean } {
  let rem = initialRem;
  const replenished: FifoSlice[] = [];

  for (let i = level.head; i < level.queue.length && rem > 0; i += 1) {
    const order = level.queue[i];
    if (!order.active || order.visibleQty <= 0) continue;
    if (order.account === incoming.account && incoming.stp !== "NONE") {
      if (incoming.stp === "CANCEL_NEWEST") return { rem, abortedByStp: true };
      continue;
    }
    rem = consumeFokSlice(rem, order, replenished);
  }

  let repHead = 0;
  while (rem > 0 && repHead < replenished.length) {
    rem = consumeFokSlice(rem, replenished[repHead++], replenished);
  }
  return { rem, abortedByStp: false };
}

/**
 * One side (bids or asks) of a symbol's limit order book with O(log P) best-price lookup.
 */
class SideBook {
  private readonly isBid: boolean;
  private readonly levels: Map<number, PriceLevel> = new Map();
  private readonly priceHeap: BinaryHeap<number>;

  /**
   * Construct a bid (max-price) or ask (min-price) book side.
   */
  constructor(isBid: boolean) {
    this.isBid = isBid;
    this.priceHeap = new BinaryHeap<number>((a: number, b: number): boolean =>
      isBid ? a > b : a < b,
    );
  }

  /**
   * Append a resting order to its price level FIFO queue.
   */
  addOrder(order: RestingOrder): void {
    let level = this.levels.get(order.price);
    if (level === undefined) {
      level = new PriceLevel(order.price);
      this.levels.set(order.price, level);
    }
    if (!level.inHeap) {
      level.inHeap = true;
      this.priceHeap.push(order.price);
    }
    level.enqueue(order);
  }

  /**
   * Adjust visible quantity at `price`.
   */
  adjustLevelVisible(price: number, deltaVisible: number): void {
    const level = this.levels.get(price);
    if (level !== undefined) {
      level.visibleQty += deltaVisible;
    }
  }

  /**
   * Return the best non-empty price level, lazily cleaning empty heap entries.
   */
  peekBestLevel(): PriceLevel | undefined {
    while (this.priceHeap.size > 0) {
      const price = this.priceHeap.peek();
      if (price === undefined) return undefined;
      const level = this.levels.get(price);
      if (level !== undefined && level.visibleQty > 0) return level;
      this.priceHeap.pop();
      this.cleanupEmptyLevel(price, level);
    }
    return undefined;
  }

  /**
   * Format the top `depth` visible price levels without mutating book state.
   */
  formatDepth(depth: number): string {
    if (depth <= 0) return "NONE";
    const popped: number[] = [];
    const parts: string[] = [];
    while (parts.length < depth) {
      const level = this.peekBestLevel();
      if (level === undefined) break;
      const price = this.priceHeap.pop();
      if (price === undefined) break;
      popped.push(price);
      parts.push(`${price}:${level.visibleQty}`);
    }
    this.restorePopped(popped);
    return parts.length === 0 ? "NONE" : parts.join(",");
  }

  /**
   * Simulate a FOK order against this opposite book side without mutating any state.
   */
  canFillFok(incoming: IncomingOrder): boolean {
    let rem = incoming.rem;
    const popped: number[] = [];
    let aborted = false;

    while (rem > 0) {
      const level = this.peekBestLevel();
      if (level === undefined || !this.priceCrosses(level.price, incoming.price)) break;
      const price = this.priceHeap.pop();
      if (price === undefined) break;
      popped.push(price);
      const outcome = simulateLevelFok(level, incoming, rem);
      rem = outcome.rem;
      if (outcome.abortedByStp) {
        aborted = true;
        break;
      }
    }

    this.restorePopped(popped);
    return !aborted && rem === 0;
  }

  private cleanupEmptyLevel(price: number, level: PriceLevel | undefined): void {
    if (level === undefined) return;
    level.inHeap = false;
    if (level.head >= level.queue.length) {
      this.levels.delete(price);
    }
  }

  private priceCrosses(restingPrice: number, incomingPrice: number): boolean {
    return this.isBid ? restingPrice >= incomingPrice : restingPrice <= incomingPrice;
  }

  private restorePopped(popped: number[]): void {
    for (let i = 0; i < popped.length; i += 1) {
      this.priceHeap.push(popped[i]);
    }
  }
}

/**
 * Per-symbol container holding bids, asks, indexed pending stops, and trade statistics.
 */
class SymbolBook {
  readonly symbol: string;
  readonly bids: SideBook = new SideBook(true);
  readonly asks: SideBook = new SideBook(false);
  readonly buyStops: BinaryHeap<PendingStop> = new BinaryHeap<PendingStop>(
    (a: PendingStop, b: PendingStop): boolean => a.stopPrice < b.stopPrice,
  );
  readonly sellStops: BinaryHeap<PendingStop> = new BinaryHeap<PendingStop>(
    (a: PendingStop, b: PendingStop): boolean => a.stopPrice > b.stopPrice,
  );
  readonly stats: SymbolStats = {
    tradeCount: 0,
    totalVol: 0n,
    totalNotional: 0n,
    lastPrice: null,
    openCount: 0,
    stopCount: 0,
  };

  /**
   * Create an empty order book for `symbol`.
   */
  constructor(symbol: string) {
    this.symbol = symbol;
  }

  /**
   * Return the book side matching `side`.
   */
  getSide(side: Side): SideBook {
    return side === "BUY" ? this.bids : this.asks;
  }

  /**
   * Return the opposite book side for matching an incoming order on `side`.
   */
  getOpposite(side: Side): SideBook {
    return side === "BUY" ? this.asks : this.bids;
  }

  /**
   * Index a pending STOP_LIMIT order into the appropriate stop heap.
   */
  addStop(stop: PendingStop): void {
    this.stats.stopCount += 1;
    if (stop.side === "BUY") {
      this.buyStops.push(stop);
    } else {
      this.sellStops.push(stop);
    }
  }

  /**
   * Drain and return all pending stops triggered by `[minPx, maxPx]`, sorted by original prio.
   */
  drainTriggeredStops(minPx: number, maxPx: number): PendingStop[] {
    const triggered: PendingStop[] = [];
    this.drainHeap(this.buyStops, (s: PendingStop): boolean => s.stopPrice <= maxPx, triggered);
    this.drainHeap(this.sellStops, (s: PendingStop): boolean => s.stopPrice >= minPx, triggered);
    triggered.sort((a: PendingStop, b: PendingStop): number => a.prio - b.prio);
    return triggered;
  }

  /**
   * Record a trade execution in cumulative symbol statistics.
   */
  recordTrade(execPrice: number, fillQty: number): void {
    this.stats.tradeCount += 1;
    this.stats.totalVol += BigInt(fillQty);
    this.stats.totalNotional += BigInt(fillQty) * BigInt(execPrice);
    this.stats.lastPrice = execPrice;
  }

  /**
   * Format the L2 BOOK line for this symbol.
   */
  formatBook(depth: number): string {
    return `BOOK ${this.symbol} BIDS ${this.bids.formatDepth(depth)} ASKS ${this.asks.formatDepth(depth)}`;
  }

  /**
   * Format the STATS line for this symbol.
   */
  formatStats(): string {
    const last = this.stats.lastPrice === null ? "NONE" : String(this.stats.lastPrice);
    const s = this.stats;
    return `STATS ${this.symbol} TRADES ${s.tradeCount} VOL ${s.totalVol} NOTIONAL ${s.totalNotional} LAST ${last} OPEN ${s.openCount} STOPS ${s.stopCount}`;
  }

  private drainHeap(
    heap: BinaryHeap<PendingStop>,
    shouldTrigger: (stop: PendingStop) => boolean,
    out: PendingStop[],
  ): void {
    while (heap.size > 0) {
      const top = heap.peek();
      if (top === undefined) break;
      if (!top.active) {
        heap.pop();
        continue;
      }
      if (!shouldTrigger(top)) break;
      heap.pop();
      top.active = false;
      this.stats.stopCount -= 1;
      out.push(top);
    }
  }
}

/**
 * Shared state store for symbols, resting orders, pending stops, risk, and output buffer.
 */
class BookRegistry {
  readonly symbols: Map<string, SymbolBook> = new Map();
  readonly restingOrders: Map<string, RestingOrder> = new Map();
  readonly pendingStops: Map<string, PendingStop> = new Map();
  readonly risk: RiskLedger = new RiskLedger();
  readonly out: string[] = [];

  /**
   * Return an existing SymbolBook or create one if absent.
   */
  getOrCreateSymbol(symbol: string): SymbolBook {
    let book = this.symbols.get(symbol);
    if (book === undefined) {
      book = new SymbolBook(symbol);
      this.symbols.set(symbol, book);
    }
    return book;
  }

  /**
   * Build and register a resting order on `book` with the given visible/hidden quantities.
   */
  registerResting(
    book: SymbolBook,
    template: Omit<RestingOrder, "visibleQty" | "hiddenQty" | "prio" | "active">,
    totalQty: number,
    visibleQty: number,
    prio: number,
  ): void {
    const order: RestingOrder = {
      ...template,
      visibleQty,
      hiddenQty: totalQty - visibleQty,
      prio,
      active: true,
    };
    this.restingOrders.set(order.orderId, order);
    book.getSide(order.side).addOrder(order);
    book.stats.openCount += 1;
  }

  /**
   * Deactivate and remove a resting order from the book without releasing risk.
   */
  unregisterResting(order: RestingOrder): void {
    order.active = false;
    this.restingOrders.delete(order.orderId);
    const book = this.symbols.get(order.symbol);
    if (book !== undefined) {
      book.getSide(order.side).adjustLevelVisible(order.price, -order.visibleQty);
      book.stats.openCount -= 1;
    }
  }

  /**
   * Drain and return all accumulated output lines as a single string.
   */
  flushOutput(): string {
    if (this.out.length === 0) return "";
    const text = `${this.out.join("\n")}\n`;
    this.out.length = 0;
    return text;
  }
}

/**
 * Executes price-time priority matching, iceberg replenishment, and stop-limit cascades.
 */
class MatchingEngine {
  private readonly reg: BookRegistry;
  private tradeSeq: number = 0;
  private nextPrio: number = 0;

  /**
   * Create a matching engine backed by `registry`.
   */
  constructor(registry: BookRegistry) {
    this.reg = registry;
  }

  /**
   * Allocate the next monotonic priority sequence number.
   */
  allocPrio(): number {
    this.nextPrio += 1;
    return this.nextPrio;
  }

  /**
   * Match an incoming order and trigger any resulting STOP_LIMIT cascade.
   */
  matchAndCascade(book: SymbolBook, incoming: IncomingOrder): void {
    const bounds = this.executeIncoming(book, incoming);
    if (bounds.trades > 0) {
      this.runStopCascade(book, bounds.minPx, bounds.maxPx);
    }
  }

  private executeIncoming(book: SymbolBook, incoming: IncomingOrder): MatchBounds {
    const prio = this.allocPrio();
    const bounds: MatchBounds = {
      trades: 0,
      minPx: Number.MAX_SAFE_INTEGER,
      maxPx: 0,
      stoppedByNewest: false,
    };
    const oppBook = book.getOpposite(incoming.side);

    while (incoming.rem > 0) {
      const level = oppBook.peekBestLevel();
      if (level === undefined || !this.doesCross(incoming, level.price)) break;
      const resting = level.peekFront();
      if (resting === undefined) continue;
      if (this.handleStp(oppBook, level, resting, incoming)) {
        if (incoming.stp === "CANCEL_NEWEST") {
          bounds.stoppedByNewest = true;
          break;
        }
        continue;
      }
      this.executeFill(book, level, resting, incoming, bounds);
    }

    if (incoming.rem > 0 && !bounds.stoppedByNewest) {
      this.handleUnfilledRemainder(book, incoming, prio);
    }
    return bounds;
  }

  private doesCross(incoming: IncomingOrder, restingPrice: number): boolean {
    if (incoming.orderType === "MARKET") return true;
    return incoming.side === "BUY"
      ? restingPrice <= incoming.price
      : restingPrice >= incoming.price;
  }

  private handleStp(
    oppBook: SideBook,
    level: PriceLevel,
    resting: RestingOrder,
    incoming: IncomingOrder,
  ): boolean {
    if (resting.account !== incoming.account || incoming.stp === "NONE") return false;
    if (incoming.stp === "CANCEL_NEWEST") {
      this.reg.out.push(`CANCELLED ${incoming.orderId} STP`);
      return true;
    }
    level.consumeFront();
    this.reg.unregisterResting(resting);
    const totalRem = resting.visibleQty + resting.hiddenQty;
    this.reg.risk.adjustOpen(resting.account, -(BigInt(totalRem) * BigInt(resting.price)));
    this.reg.out.push(`CANCELLED ${resting.orderId} STP`);
    return true;
  }

  private executeFill(
    book: SymbolBook,
    level: PriceLevel,
    resting: RestingOrder,
    incoming: IncomingOrder,
    bounds: MatchBounds,
  ): void {
    const fillQty = Math.min(incoming.rem, resting.visibleQty);
    const execPrice = resting.price;
    this.tradeSeq += 1;

    const buyId = incoming.side === "BUY" ? incoming.orderId : resting.orderId;
    const sellId = incoming.side === "SELL" ? incoming.orderId : resting.orderId;
    this.reg.out.push(`TRADE ${this.tradeSeq} ${book.symbol} ${buyId} ${sellId} ${execPrice} ${fillQty}`);

    book.recordTrade(execPrice, fillQty);
    bounds.trades += 1;
    if (execPrice < bounds.minPx) bounds.minPx = execPrice;
    if (execPrice > bounds.maxPx) bounds.maxPx = execPrice;

    incoming.rem -= fillQty;
    resting.visibleQty -= fillQty;
    level.visibleQty -= fillQty;
    this.reg.risk.adjustOpen(resting.account, -(BigInt(fillQty) * BigInt(resting.price)));

    if (resting.visibleQty === 0) {
      this.handleDepletedResting(book, level, resting);
    }
  }

  private handleDepletedResting(book: SymbolBook, level: PriceLevel, resting: RestingOrder): void {
    level.consumeFront();
    this.reg.unregisterResting(resting);
    if (resting.hiddenQty === 0) return;

    const nextVis = Math.min(resting.displayQty, resting.hiddenQty);
    this.reg.registerResting(book, resting, resting.hiddenQty, nextVis, this.allocPrio());
  }

  private handleUnfilledRemainder(book: SymbolBook, incoming: IncomingOrder, prio: number): void {
    if (incoming.orderType === "IOC") {
      this.reg.out.push(`CANCELLED ${incoming.orderId} IOC`);
      return;
    }
    if (incoming.orderType === "MARKET") {
      this.reg.out.push(`CANCELLED ${incoming.orderId} MARKET_UNFILLED`);
      return;
    }
    if (incoming.orderType !== "LIMIT" && incoming.orderType !== "ICEBERG") return;

    const vis = incoming.orderType === "ICEBERG"
      ? Math.min(incoming.displayQty, incoming.rem)
      : incoming.rem;
    const template = { ...incoming, orderType: incoming.orderType };
    this.reg.registerResting(book, template, incoming.rem, vis, prio);
    this.reg.risk.adjustOpen(incoming.account, BigInt(incoming.rem) * BigInt(incoming.price));
  }

  private runStopCascade(book: SymbolBook, initialMinPx: number, initialMaxPx: number): void {
    const queue = this.dequeueTriggeredStops(book, initialMinPx, initialMaxPx);
    let head = 0;
    while (head < queue.length) {
      const stop = queue[head++];
      this.reg.out.push(`TRIGGERED ${stop.orderId}`);
      this.reg.risk.adjustOpen(stop.account, -(BigInt(stop.qty) * BigInt(stop.price)));

      const bounds = this.executeIncoming(book, {
        orderId: stop.orderId,
        account: stop.account,
        symbol: stop.symbol,
        side: stop.side,
        orderType: "LIMIT",
        price: stop.price,
        rem: stop.qty,
        displayQty: stop.qty,
        stp: stop.stp,
      });

      if (bounds.trades > 0) {
        const more = this.dequeueTriggeredStops(book, bounds.minPx, bounds.maxPx);
        for (let i = 0; i < more.length; i += 1) {
          queue.push(more[i]);
        }
      }
    }
  }

  private dequeueTriggeredStops(book: SymbolBook, minPx: number, maxPx: number): PendingStop[] {
    const triggered = book.drainTriggeredStops(minPx, maxPx);
    for (let i = 0; i < triggered.length; i += 1) {
      this.reg.pendingStops.delete(triggered[i].orderId);
    }
    return triggered;
  }
}

/**
 * Parses and dispatches external commands into the registry and matching engine.
 */
class CommandDispatcher {
  private readonly reg: BookRegistry;
  private readonly matcher: MatchingEngine;
  private readonly handlers: Record<string, (tokens: string[]) => void>;

  /**
   * Create a command dispatcher over `registry` and `matcher`.
   */
  constructor(registry: BookRegistry, matcher: MatchingEngine) {
    this.reg = registry;
    this.matcher = matcher;
    this.handlers = {
      RISK: (t: string[]): void => this.reg.risk.setLimit(t[1], BigInt(t[2])),
      PLACE: (t: string[]): void => this.handlePlace(t),
      CANCEL: (t: string[]): void => this.handleCancel(t[1]),
      MODIFY: (t: string[]): void => this.handleModify(t[1], Number(t[2]), Number(t[3])),
      BOOK: (t: string[]): void => this.handleBook(t[1], Number(t[2])),
      STATS: (t: string[]): void => this.handleStats(t[1]),
    };
  }

  /**
   * Process a single non-empty command line; returns false on END.
   */
  processLine(line: string): boolean {
    const tokens = line.trim().split(/\s+/);
    const cmd = tokens[0];
    if (cmd === "END") return false;
    const handler = this.handlers[cmd];
    if (handler !== undefined) {
      handler(tokens);
    }
    return true;
  }

  private handlePlace(tokens: string[]): void {
    const orderType = tokens[5] as OrderType;
    const price = Number(tokens[6]);
    const qty = Number(tokens[7]);
    const extra = Number(tokens[8]);

    if (this.failsPlaceRisk(orderType, tokens[2], price, qty)) {
      this.reg.out.push(`REJECTED ${tokens[1]} RISK_LIMIT`);
      return;
    }
    if (orderType === "STOP_LIMIT") {
      this.submitStopLimit({
        orderId: tokens[1],
        account: tokens[2],
        symbol: tokens[3],
        side: tokens[4] as Side,
        price,
        qty,
        stopPrice: extra,
        prio: this.matcher.allocPrio(),
        stp: tokens[9] as StpMode,
        active: true,
      });
      return;
    }

    const incoming: IncomingOrder = {
      orderId: tokens[1],
      account: tokens[2],
      symbol: tokens[3],
      side: tokens[4] as Side,
      orderType,
      price,
      rem: qty,
      displayQty: orderType === "ICEBERG" ? extra : qty,
      stp: tokens[9] as StpMode,
    };
    if (orderType === "FOK" && !this.canFillFok(incoming)) {
      this.reg.out.push(`REJECTED ${incoming.orderId} FOK_UNFILLABLE`);
      return;
    }
    this.matcher.matchAndCascade(this.reg.getOrCreateSymbol(incoming.symbol), incoming);
  }

  private failsPlaceRisk(orderType: OrderType, account: string, price: number, qty: number): boolean {
    if (orderType !== "LIMIT" && orderType !== "ICEBERG" && orderType !== "STOP_LIMIT") {
      return false;
    }
    return !this.reg.risk.canAdjust(account, BigInt(qty) * BigInt(price));
  }

  private submitStopLimit(stop: PendingStop): void {
    const book = this.reg.getOrCreateSymbol(stop.symbol);
    this.reg.pendingStops.set(stop.orderId, stop);
    book.addStop(stop);
    this.reg.risk.adjustOpen(stop.account, BigInt(stop.qty) * BigInt(stop.price));
  }

  private canFillFok(incoming: IncomingOrder): boolean {
    const book = this.reg.symbols.get(incoming.symbol);
    return book !== undefined && book.getOpposite(incoming.side).canFillFok(incoming);
  }

  private handleCancel(orderId: string): void {
    const resting = this.reg.restingOrders.get(orderId);
    if (resting !== undefined) {
      this.reg.unregisterResting(resting);
      const totalQty = resting.visibleQty + resting.hiddenQty;
      this.reg.risk.adjustOpen(resting.account, -(BigInt(totalQty) * BigInt(resting.price)));
      this.reg.out.push(`CANCELLED ${orderId} USER`);
      return;
    }

    const stop = this.reg.pendingStops.get(orderId);
    if (stop !== undefined) {
      this.cancelPendingStop(stop);
      this.reg.out.push(`CANCELLED ${orderId} USER`);
      return;
    }

    this.reg.out.push(`ERR ${orderId} NOT_FOUND`);
  }

  private cancelPendingStop(stop: PendingStop): void {
    stop.active = false;
    this.reg.pendingStops.delete(stop.orderId);
    const book = this.reg.symbols.get(stop.symbol);
    if (book !== undefined) {
      book.stats.stopCount -= 1;
    }
    this.reg.risk.adjustOpen(stop.account, -(BigInt(stop.qty) * BigInt(stop.price)));
  }

  private handleModify(orderId: string, newPrice: number, newQty: number): void {
    const resting = this.reg.restingOrders.get(orderId);
    if (resting === undefined) {
      this.reg.out.push(`ERR ${orderId} NOT_MODIFIABLE`);
      return;
    }

    const oldTotalQty = resting.visibleQty + resting.hiddenQty;
    const oldNotional = BigInt(oldTotalQty) * BigInt(resting.price);
    const newNotional = BigInt(newQty) * BigInt(newPrice);
    if (!this.reg.risk.canAdjust(resting.account, newNotional - oldNotional)) {
      this.reg.out.push(`REJECTED ${orderId} RISK_LIMIT`);
      return;
    }

    this.reg.out.push(`MODIFIED ${orderId}`);
    this.reg.risk.adjustOpen(resting.account, -oldNotional);
    const book = this.reg.getOrCreateSymbol(resting.symbol);

    if (newPrice === resting.price && newQty <= oldTotalQty) {
      this.shrinkRestingInPlace(book, resting, newQty, newNotional);
      return;
    }

    this.reg.unregisterResting(resting);
    this.matcher.matchAndCascade(book, {
      orderId: resting.orderId,
      account: resting.account,
      symbol: resting.symbol,
      side: resting.side,
      orderType: resting.orderType,
      price: newPrice,
      rem: newQty,
      displayQty: resting.displayQty,
      stp: resting.stp,
    });
  }

  private shrinkRestingInPlace(
    book: SymbolBook,
    resting: RestingOrder,
    newQty: number,
    newNotional: bigint,
  ): void {
    const newVis = resting.orderType === "ICEBERG"
      ? Math.min(resting.visibleQty, newQty)
      : newQty;
    const deltaVis = newVis - resting.visibleQty;
    resting.visibleQty = newVis;
    resting.hiddenQty = newQty - newVis;
    book.getSide(resting.side).adjustLevelVisible(resting.price, deltaVis);
    this.reg.risk.adjustOpen(resting.account, newNotional);
  }

  private emitSymbolQuery(
    symbol: string,
    emptyText: string,
    format: (book: SymbolBook) => string,
  ): void {
    const book = this.reg.symbols.get(symbol);
    this.reg.out.push(book === undefined ? emptyText : format(book));
  }

  private handleBook(symbol: string, depth: number): void {
    this.emitSymbolQuery(
      symbol,
      `BOOK ${symbol} BIDS NONE ASKS NONE`,
      (book: SymbolBook): string => book.formatBook(depth),
    );
  }

  private handleStats(symbol: string): void {
    this.emitSymbolQuery(
      symbol,
      `STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`,
      (book: SymbolBook): string => book.formatStats(),
    );
  }
}

/**
 * Entry point: read commands from stdin, execute matching, and write output to stdout.
 */
function main(): void {
  const input = fs.readFileSync(0, "utf8");
  const registry = new BookRegistry();
  const dispatcher = new CommandDispatcher(registry, new MatchingEngine(registry));
  let start = 0;

  while (start < input.length) {
    let end = input.indexOf("\n", start);
    if (end === -1) end = input.length;
    const line = input.slice(start, end);
    start = end + 1;
    if (line.trim().length > 0 && !dispatcher.processLine(line)) break;
  }

  const output = registry.flushOutput();
  if (output.length > 0) {
    process.stdout.write(output);
  }
}

main();
```

## Model: `gemini-neon-low`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2656.8 ms | **Stress Time:** 360.5 ms
- **Single-File Compliant:** True

```typescript
import * as fs from 'node:fs';

type Side = 'BUY' | 'SELL';
type OrderType = 'LIMIT' | 'MARKET' | 'IOC' | 'FOK' | 'ICEBERG' | 'STOP_LIMIT';
type StpMode = 'NONE' | 'CANCEL_NEWEST' | 'CANCEL_OLDEST';
type OrderStatus = 'RESTING' | 'STOP_PENDING' | 'FILLED' | 'CANCELLED';

interface Order {
  id: bigint;
  account: string;
  symbol: string;
  side: Side;
  type: OrderType;
  price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  displayQty: bigint;
  stopPrice: bigint;
  stp: StpMode;
  prio: number;
  status: OrderStatus;
  prev: Order | null;
  next: Order | null;
}

interface PriceLevel {
  price: bigint;
  totalVisibleQty: bigint;
  count: number;
  head: Order | null;
  tail: Order | null;
}

class BinaryHeap<T> {
  private data: T[] = [];
  private cmp: (a: T, b: T) => number;

  constructor(cmp: (a: T, b: T) => number) {
    this.cmp = cmp;
  }

  get size(): number {
    return this.data.length;
  }

  peek(): T | undefined {
    return this.data[0];
  }

  push(val: T): void {
    const arr = this.data;
    arr.push(val);
    let i = arr.length - 1;
    while (i > 0) {
      const p = (i - 1) >> 1;
      if (this.cmp(arr[i], arr[p]) < 0) {
        const tmp = arr[i];
        arr[i] = arr[p];
        arr[p] = tmp;
        i = p;
      } else {
        break;
      }
    }
  }

  pop(): T | undefined {
    const arr = this.data;
    if (arr.length === 0) return undefined;
    const top = arr[0];
    const last = arr.pop()!;
    if (arr.length > 0) {
      arr[0] = last;
      let i = 0;
      const n = arr.length;
      while (true) {
        const l = (i << 1) + 1;
        const r = l + 1;
        let best = i;
        if (l < n && this.cmp(arr[l], arr[best]) < 0) best = l;
        if (r < n && this.cmp(arr[r], arr[best]) < 0) best = r;
        if (best !== i) {
          const tmp = arr[i];
          arr[i] = arr[best];
          arr[best] = tmp;
          i = best;
        } else {
          break;
        }
      }
    }
    return top;
  }
}

const cmpAscBigInt = (a: bigint, b: bigint): number => (a < b ? -1 : a > b ? 1 : 0);
const cmpDescBigInt = (a: bigint, b: bigint): number => (a > b ? -1 : a < b ? 1 : 0);

interface SymbolBook {
  symbol: string;
  bidLevels: Map<bigint, PriceLevel>;
  askLevels: Map<bigint, PriceLevel>;
  bidHeap: BinaryHeap<bigint>;
  askHeap: BinaryHeap<bigint>;
  buyStops: BinaryHeap<Order>;
  sellStops: BinaryHeap<Order>;
  openCount: number;
  stopCount: number;
  tradeCount: number;
  totalVol: bigint;
  totalNotional: bigint;
  lastTradePrice: bigint | null;
}

class MatchingEngine {
  private tradeSeq = 0;
  private prioSeq = 0;
  private books = new Map<string, SymbolBook>();
  private orders = new Map<bigint, Order>();
  private maxNotional = new Map<string, bigint>();
  private openNotional = new Map<string, bigint>();
  private out: string[] = [];

  private nextPrio(): number {
    this.prioSeq += 1;
    return this.prioSeq;
  }

  private getOpenNotional(account: string): bigint {
    return this.openNotional.get(account) ?? 0n;
  }

  private addOpenNotional(account: string, delta: bigint): void {
    const cur = this.openNotional.get(account) ?? 0n;
    this.openNotional.set(account, cur + delta);
  }

  private getBook(symbol: string): SymbolBook {
    let book = this.books.get(symbol);
    if (!book) {
      book = {
        symbol,
        bidLevels: new Map(),
        askLevels: new Map(),
        bidHeap: new BinaryHeap<bigint>(cmpDescBigInt),
        askHeap: new BinaryHeap<bigint>(cmpAscBigInt),
        buyStops: new BinaryHeap<Order>((a, b) => cmpAscBigInt(a.stopPrice, b.stopPrice)),
        sellStops: new BinaryHeap<Order>((a, b) => cmpDescBigInt(a.stopPrice, b.stopPrice)),
        openCount: 0,
        stopCount: 0,
        tradeCount: 0,
        totalVol: 0n,
        totalNotional: 0n,
        lastTradePrice: null,
      };
      this.books.set(symbol, book);
    }
    return book;
  }

  private appendToLevel(level: PriceLevel, order: Order): void {
    order.prev = level.tail;
    order.next = null;
    if (level.tail) {
      level.tail.next = order;
    } else {
      level.head = order;
    }
    level.tail = order;
    level.count += 1;
    level.totalVisibleQty += order.visibleQty;
  }

  private removeFromLevel(book: SymbolBook, level: PriceLevel, order: Order): void {
    if (order.prev) {
      order.prev.next = order.next;
    } else {
      level.head = order.next;
    }
    if (order.next) {
      order.next.prev = order.prev;
    } else {
      level.tail = order.prev;
    }
    order.prev = null;
    order.next = null;
    level.count -= 1;
    level.totalVisibleQty -= order.visibleQty;
    if (level.count === 0) {
      const levels = order.side === 'BUY' ? book.bidLevels : book.askLevels;
      levels.delete(level.price);
    }
  }

  private moveToBackOfLevel(level: PriceLevel, order: Order): void {
    if (level.tail === order) return;
    if (order.prev) {
      order.prev.next = order.next;
    } else {
      level.head = order.next;
    }
    if (order.next) {
      order.next.prev = order.prev;
    }
    order.prev = level.tail;
    order.next = null;
    if (level.tail) {
      level.tail.next = order;
    } else {
      level.head = order;
    }
    level.tail = order;
  }

  private addRestingOrder(book: SymbolBook, order: Order): void {
    const levels = order.side === 'BUY' ? book.bidLevels : book.askLevels;
    const heap = order.side === 'BUY' ? book.bidHeap : book.askHeap;
    let level = levels.get(order.price);
    if (!level) {
      level = {
        price: order.price,
        totalVisibleQty: 0n,
        count: 0,
        head: null,
        tail: null,
      };
      levels.set(order.price, level);
      heap.push(order.price);
    }
    order.status = 'RESTING';
    this.appendToLevel(level, order);
    book.openCount += 1;
    this.orders.set(order.id, order);
  }

  private getBestOppositeLevel(book: SymbolBook, incomingSide: Side): PriceLevel | null {
    const levels = incomingSide === 'BUY' ? book.askLevels : book.bidLevels;
    const heap = incomingSide === 'BUY' ? book.askHeap : book.bidHeap;
    while (heap.size > 0) {
      const price = heap.peek()!;
      const level = levels.get(price);
      if (!level || level.count === 0) {
        heap.pop();
        continue;
      }
      return level;
    }
    return null;
  }

  private priceCrosses(incomingSide: Side, incomingType: OrderType, incomingPrice: bigint, restingPrice: bigint): boolean {
    if (incomingType === 'MARKET') return true;
    return incomingSide === 'BUY' ? restingPrice <= incomingPrice : restingPrice >= incomingPrice;
  }

  private canFillFok(
    book: SymbolBook,
    account: string,
    side: Side,
    price: bigint,
    qty: bigint,
    stp: StpMode
  ): boolean {
    const levels = side === 'BUY' ? book.askLevels : book.bidLevels;
    const heap = side === 'BUY' ? book.askHeap : book.bidHeap;
    const popped: bigint[] = [];
    const seen = new Set<bigint>();
    let rem = qty;
    let cancelledNewest = false;

    while (rem > 0n && heap.size > 0) {
      const p = heap.pop()!;
      if (seen.has(p)) continue;
      const level = levels.get(p);
      if (!level || level.count === 0) continue;
      seen.add(p);
      popped.push(p);

      if (!this.priceCrosses(side, 'FOK', price, p)) {
        break;
      }

      if (stp !== 'CANCEL_NEWEST') {
        let cur = level.head;
        while (cur && rem > 0n) {
          if (stp === 'CANCEL_OLDEST' && cur.account === account) {
            cur = cur.next;
            continue;
          }
          const avail = cur.visibleQty + cur.hiddenQty;
          if (avail >= rem) {
            rem = 0n;
            break;
          }
          rem -= avail;
          cur = cur.next;
        }
      } else {
        const q: Array<{ account: string; vis: bigint; hid: bigint; disp: bigint }> = [];
        let cur = level.head;
        while (cur) {
          q.push({
            account: cur.account,
            vis: cur.visibleQty,
            hid: cur.hiddenQty,
            disp: cur.displayQty,
          });
          cur = cur.next;
        }
        let headIdx = 0;
        while (rem > 0n && headIdx < q.length) {
          const item = q[headIdx];
          if (item.account === account) {
            cancelledNewest = true;
            break;
          }
          const fill = rem < item.vis ? rem : item.vis;
          rem -= fill;
          item.vis -= fill;
          if (item.vis === 0n) {
            headIdx += 1;
            if (item.hid > 0n) {
              const rep = item.disp < item.hid ? item.disp : item.hid;
              item.vis = rep;
              item.hid -= rep;
              q.push(item);
            }
          }
        }
        if (cancelledNewest) break;
      }
    }

    for (let i = 0; i < popped.length; i++) {
      heap.push(popped[i]);
    }
    return rem === 0n && !cancelledNewest;
  }

  private matchAndRest(
    book: SymbolBook,
    order: Order,
    rem: bigint
  ): { minPx: bigint | null; maxPx: bigint | null } {
    let minPx: bigint | null = null;
    let maxPx: bigint | null = null;
    let terminatedByCancelNewest = false;

    while (rem > 0n) {
      const level = this.getBestOppositeLevel(book, order.side);
      if (!level) break;
      if (!this.priceCrosses(order.side, order.type, order.price, level.price)) break;

      const resting = level.head!;
      if (order.account === resting.account && order.stp !== 'NONE') {
        if (order.stp === 'CANCEL_NEWEST') {
          this.out.push(`CANCELLED ${order.id} STP`);
          terminatedByCancelNewest = true;
          rem = 0n;
          break;
        } else {
          const restingTotal = resting.visibleQty + resting.hiddenQty;
          this.removeFromLevel(book, level, resting);
          book.openCount -= 1;
          resting.status = 'CANCELLED';
          this.addOpenNotional(resting.account, -(restingTotal * resting.price));
          this.out.push(`CANCELLED ${resting.id} STP`);
          continue;
        }
      }

      const fillQty = rem < resting.visibleQty ? rem : resting.visibleQty;
      const execPrice = resting.price;
      this.tradeSeq += 1;
      const buyId = order.side === 'BUY' ? order.id : resting.id;
      const sellId = order.side === 'SELL' ? order.id : resting.id;
      this.out.push(`TRADE ${this.tradeSeq} ${book.symbol} ${buyId} ${sellId} ${execPrice} ${fillQty}`);

      book.tradeCount += 1;
      book.totalVol += fillQty;
      book.totalNotional += fillQty * execPrice;
      book.lastTradePrice = execPrice;

      if (minPx === null || execPrice < minPx) minPx = execPrice;
      if (maxPx === null || execPrice > maxPx) maxPx = execPrice;

      rem -= fillQty;
      resting.visibleQty -= fillQty;
      level.totalVisibleQty -= fillQty;
      this.addOpenNotional(resting.account, -(fillQty * resting.price));

      if (resting.visibleQty === 0n) {
        if (resting.hiddenQty > 0n) {
          const rep = resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
          resting.visibleQty = rep;
          resting.hiddenQty -= rep;
          level.totalVisibleQty += rep;
          resting.prio = this.nextPrio();
          this.moveToBackOfLevel(level, resting);
        } else {
          this.removeFromLevel(book, level, resting);
          book.openCount -= 1;
          resting.status = 'FILLED';
        }
      }
    }

    if (rem > 0n && !terminatedByCancelNewest) {
      if (order.type === 'LIMIT') {
        order.visibleQty = rem;
        order.hiddenQty = 0n;
        this.addRestingOrder(book, order);
        this.addOpenNotional(order.account, rem * order.price);
      } else if (order.type === 'ICEBERG') {
        const vis = order.displayQty < rem ? order.displayQty : rem;
        order.visibleQty = vis;
        order.hiddenQty = rem - vis;
        this.addRestingOrder(book, order);
        this.addOpenNotional(order.account, rem * order.price);
      } else if (order.type === 'IOC') {
        order.status = 'CANCELLED';
        this.out.push(`CANCELLED ${order.id} IOC`);
      } else if (order.type === 'MARKET') {
        order.status = 'CANCELLED';
        this.out.push(`CANCELLED ${order.id} MARKET_UNFILLED`);
      }
    } else if (terminatedByCancelNewest) {
      order.status = 'CANCELLED';
    } else {
      order.status = 'FILLED';
    }

    return { minPx, maxPx };
  }

  private collectTriggeredStops(book: SymbolBook, minPx: bigint, maxPx: bigint): Order[] {
    const triggered: Order[] = [];

    while (book.buyStops.size > 0) {
      const top = book.buyStops.peek()!;
      if (top.status !== 'STOP_PENDING') {
        book.buyStops.pop();
        continue;
      }
      if (top.stopPrice <= maxPx) {
        book.buyStops.pop();
        top.status = 'FILLED'; // temporary transition out of STOP_PENDING
        book.stopCount -= 1;
        triggered.push(top);
      } else {
        break;
      }
    }

    while (book.sellStops.size > 0) {
      const top = book.sellStops.peek()!;
      if (top.status !== 'STOP_PENDING') {
        book.sellStops.pop();
        continue;
      }
      if (top.stopPrice >= minPx) {
        book.sellStops.pop();
        top.status = 'FILLED';
        book.stopCount -= 1;
        triggered.push(top);
      } else {
        break;
      }
    }

    if (triggered.length > 1) {
      triggered.sort((a, b) => a.prio - b.prio);
    }
    return triggered;
  }

  private runStopCascade(book: SymbolBook, initMinPx: bigint, initMaxPx: bigint): void {
    const queue = this.collectTriggeredStops(book, initMinPx, initMaxPx);
    let head = 0;

    while (head < queue.length) {
      const s = queue[head++];
      this.out.push(`TRIGGERED ${s.id}`);
      const totalQty = s.visibleQty;
      // Release stop's reserved notional before executing as LIMIT; matchAndRest will re-add any resting remainder.
      this.addOpenNotional(s.account, -(totalQty * s.price));
      s.type = 'LIMIT';
      s.prio = this.nextPrio();
      const { minPx, maxPx } = this.matchAndRest(book, s, totalQty);
      if (minPx !== null && maxPx !== null) {
        const nextTriggered = this.collectTriggeredStops(book, minPx, maxPx);
        for (let i = 0; i < nextTriggered.length; i++) {
          queue.push(nextTriggered[i]);
        }
      }
    }
  }

  handleRisk(account: string, maxNotional: bigint): void {
    this.maxNotional.set(account, maxNotional);
  }

  handlePlace(
    id: bigint,
    account: string,
    symbol: string,
    side: Side,
    type: OrderType,
    price: bigint,
    qty: bigint,
    extra: bigint,
    stp: StpMode
  ): void {
    if (type === 'LIMIT' || type === 'ICEBERG' || type === 'STOP_LIMIT') {
      const cap = this.maxNotional.get(account);
      if (cap !== undefined && this.getOpenNotional(account) + qty * price > cap) {
        this.out.push(`REJECTED ${id} RISK_LIMIT`);
        return;
      }
    }

    const book = this.getBook(symbol);

    if (type === 'STOP_LIMIT') {
      const order: Order = {
        id,
        account,
        symbol,
        side,
        type,
        price,
        visibleQty: qty,
        hiddenQty: 0n,
        displayQty: 0n,
        stopPrice: extra,
        stp,
        prio: this.nextPrio(),
        status: 'STOP_PENDING',
        prev: null,
        next: null,
      };
      this.addOpenNotional(account, qty * price);
      this.orders.set(id, order);
      if (side === 'BUY') {
        book.buyStops.push(order);
      } else {
        book.sellStops.push(order);
      }
      book.stopCount += 1;
      return;
    }

    if (type === 'FOK') {
      if (!this.canFillFok(book, account, side, price, qty, stp)) {
        this.out.push(`REJECTED ${id} FOK_UNFILLABLE`);
        return;
      }
    }

    const order: Order = {
      id,
      account,
      symbol,
      side,
      type,
      price,
      visibleQty: 0n,
      hiddenQty: 0n,
      displayQty: type === 'ICEBERG' ? extra : 0n,
      stopPrice: 0n,
      stp,
      prio: this.nextPrio(),
      status: 'FILLED',
      prev: null,
      next: null,
    };

    const { minPx, maxPx } = this.matchAndRest(book, order, qty);
    if (minPx !== null && maxPx !== null) {
      this.runStopCascade(book, minPx, maxPx);
    }
  }

  handleCancel(id: bigint): void {
    const order = this.orders.get(id);
    if (!order || (order.status !== 'RESTING' && order.status !== 'STOP_PENDING')) {
      this.out.push(`ERR ${id} NOT_FOUND`);
      return;
    }

    const book = this.getBook(order.symbol);
    if (order.status === 'RESTING') {
      const levels = order.side === 'BUY' ? book.bidLevels : book.askLevels;
      const level = levels.get(order.price)!;
      const totalQty = order.visibleQty + order.hiddenQty;
      this.removeFromLevel(book, level, order);
      book.openCount -= 1;
      order.status = 'CANCELLED';
      this.addOpenNotional(order.account, -(totalQty * order.price));
    } else {
      const totalQty = order.visibleQty;
      book.stopCount -= 1;
      order.status = 'CANCELLED';
      this.addOpenNotional(order.account, -(totalQty * order.price));
    }
    this.out.push(`CANCELLED ${id} USER`);
  }

  handleModify(id: bigint, newPrice: bigint, newQty: bigint): void {
    const order = this.orders.get(id);
    if (!order || order.status !== 'RESTING' || (order.type !== 'LIMIT' && order.type !== 'ICEBERG')) {
      this.out.push(`ERR ${id} NOT_MODIFIABLE`);
      return;
    }

    const oldTotalQty = order.visibleQty + order.hiddenQty;
    const oldNotional = oldTotalQty * order.price;
    const newNotional = newQty * newPrice;
    const cap = this.maxNotional.get(order.account);
    if (cap !== undefined && this.getOpenNotional(order.account) - oldNotional + newNotional > cap) {
      this.out.push(`REJECTED ${id} RISK_LIMIT`);
      return;
    }

    this.out.push(`MODIFIED ${id}`);
    this.addOpenNotional(order.account, -oldNotional);

    const book = this.getBook(order.symbol);
    const levels = order.side === 'BUY' ? book.bidLevels : book.askLevels;
    const level = levels.get(order.price)!;

    if (newPrice === order.price && newQty <= oldTotalQty) {
      const oldVis = order.visibleQty;
      if (order.type === 'LIMIT') {
        order.visibleQty = newQty;
        order.hiddenQty = 0n;
      } else {
        const newVis = oldVis < newQty ? oldVis : newQty;
        order.visibleQty = newVis;
        order.hiddenQty = newQty - newVis;
      }
      level.totalVisibleQty += order.visibleQty - oldVis;
      this.addOpenNotional(order.account, newNotional);
    } else {
      this.removeFromLevel(book, level, order);
      book.openCount -= 1;
      order.price = newPrice;
      order.prio = this.nextPrio();
      const { minPx, maxPx } = this.matchAndRest(book, order, newQty);
      if (minPx !== null && maxPx !== null) {
        this.runStopCascade(book, minPx, maxPx);
      }
    }
  }

  private formatSideBook(
    levels: Map<bigint, PriceLevel>,
    heap: BinaryHeap<bigint>,
    depth: number
  ): string {
    if (depth <= 0 || levels.size === 0) return 'NONE';
    const popped: bigint[] = [];
    const seen = new Set<bigint>();
    const parts: string[] = [];

    while (parts.length < depth && heap.size > 0) {
      const p = heap.pop()!;
      if (seen.has(p)) continue;
      const level = levels.get(p);
      if (!level || level.count === 0) continue;
      seen.add(p);
      popped.push(p);
      parts.push(`${p}:${level.totalVisibleQty}`);
    }

    for (let i = 0; i < popped.length; i++) {
      heap.push(popped[i]);
    }

    return parts.length > 0 ? parts.join(',') : 'NONE';
  }

  handleBook(symbol: string, depth: number): void {
    const book = this.books.get(symbol);
    if (!book || depth <= 0) {
      this.out.push(`BOOK ${symbol} BIDS NONE ASKS NONE`);
      return;
    }
    const bidsStr = this.formatSideBook(book.bidLevels, book.bidHeap, depth);
    const asksStr = this.formatSideBook(book.askLevels, book.askHeap, depth);
    this.out.push(`BOOK ${symbol} BIDS ${bidsStr} ASKS ${asksStr}`);
  }

  handleStats(symbol: string): void {
    const book = this.books.get(symbol);
    if (!book) {
      this.out.push(`STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`);
      return;
    }
    const lastStr = book.lastTradePrice === null ? 'NONE' : book.lastTradePrice.toString();
    this.out.push(
      `STATS ${symbol} TRADES ${book.tradeCount} VOL ${book.totalVol} NOTIONAL ${book.totalNotional} LAST ${lastStr} OPEN ${book.openCount} STOPS ${book.stopCount}`
    );
  }

  flush(): void {
    if (this.out.length > 0) {
      process.stdout.write(this.out.join('\n') + '\n');
    }
  }
}

function main(): void {
  const input = fs.readFileSync(0, 'utf8');
  const lines = input.split(/\r?\n/);
  const engine = new MatchingEngine();

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (line.length === 0) continue;
    const tokens = line.split(/\s+/);
    const cmd = tokens[0];
    if (cmd === 'END') break;

    if (cmd === 'RISK') {
      engine.handleRisk(tokens[1], BigInt(tokens[2]));
    } else if (cmd === 'PLACE') {
      engine.handlePlace(
        BigInt(tokens[1]),
        tokens[2],
        tokens[3],
        tokens[4] as Side,
        tokens[5] as OrderType,
        BigInt(tokens[6]),
        BigInt(tokens[7]),
        BigInt(tokens[8]),
        tokens[9] as StpMode
      );
    } else if (cmd === 'CANCEL') {
      engine.handleCancel(BigInt(tokens[1]));
    } else if (cmd === 'MODIFY') {
      engine.handleModify(BigInt(tokens[1]), BigInt(tokens[2]), BigInt(tokens[3]));
    } else if (cmd === 'BOOK') {
      engine.handleBook(tokens[1], Number(tokens[2]));
    } else if (cmd === 'STATS') {
      engine.handleStats(tokens[1]);
    }
  }

  engine.flush();
}

main();
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3104.8 ms | **Stress Time:** 377.1 ms
- **Single-File Compliant:** True

```typescript
import { readFileSync } from "node:fs";

type Side = "BUY" | "SELL";
type OrderType = "LIMIT" | "MARKET" | "IOC" | "FOK" | "ICEBERG" | "STOP_LIMIT";
type StpMode = "NONE" | "CANCEL_NEWEST" | "CANCEL_OLDEST";

interface RestingOrder {
  readonly kind: "RESTING";
  readonly orderId: bigint;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly isIceberg: boolean;
  readonly price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  readonly displayQty: bigint;
  readonly stp: StpMode;
  prio: bigint;
  active: boolean;
}

interface PendingStopOrder {
  readonly kind: "STOP";
  readonly orderId: bigint;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly price: bigint;
  readonly qty: bigint;
  readonly stopPrice: bigint;
  readonly stp: StpMode;
  readonly prio: bigint;
  active: boolean;
}

type TrackedOrder = RestingOrder | PendingStopOrder;

interface IncomingOrder {
  readonly orderId: bigint;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly type: OrderType;
  readonly price: bigint;
  rem: bigint;
  readonly displayQty: bigint;
  readonly stp: StpMode;
}

interface TradeRange {
  traded: boolean;
  minPx: bigint;
  maxPx: bigint;
}

interface SymbolStats {
  trades: bigint;
  vol: bigint;
  notional: bigint;
  lastPx: bigint | null;
}

interface MatchOutcome {
  readonly range: TradeRange;
  readonly cancelledNewest: boolean;
}

interface FokLevelResult {
  readonly remaining: bigint;
  readonly blocked: boolean;
}

/**
 * Generic binary heap ordered by a comparator returning negative when `a` has higher priority than `b`.
 */
class BinaryHeap<T> {
  private readonly items: T[] = [];
  private readonly compare: (a: T, b: T) => number;

  constructor(compare: (a: T, b: T) => number) {
    this.compare = compare;
  }

  /** Return the number of elements currently stored in the heap. */
  public size(): number {
    return this.items.length;
  }

  /** Return the highest-priority element without removing it. */
  public peek(): T | undefined {
    return this.items[0];
  }

  /** Insert an element and restore the heap invariant. */
  public push(item: T): void {
    this.items.push(item);
    this.siftUp(this.items.length - 1);
  }

  /** Remove and return the highest-priority element, or undefined if empty. */
  public pop(): T | undefined {
    const count = this.items.length;
    if (count === 0) {
      return undefined;
    }
    const top = this.items[0];
    const last = this.items.pop();
    if (count > 1 && last !== undefined) {
      this.items[0] = last;
      this.siftDown(0);
    }
    return top;
  }

  private swap(i: number, j: number): void {
    const tmp = this.items[i];
    this.items[i] = this.items[j];
    this.items[j] = tmp;
  }

  private siftUp(index: number): void {
    let idx = index;
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      if (this.compare(this.items[idx], this.items[parent]) >= 0) {
        break;
      }
      this.swap(idx, parent);
      idx = parent;
    }
  }

  private siftDown(index: number): void {
    let idx = index;
    const len = this.items.length;
    while (true) {
      const left = (idx << 1) + 1;
      const right = left + 1;
      let best = idx;
      if (left < len && this.compare(this.items[left], this.items[best]) < 0) {
        best = left;
      }
      if (right < len && this.compare(this.items[right], this.items[best]) < 0) {
        best = right;
      }
      if (best === idx) {
        break;
      }
      this.swap(idx, best);
      idx = best;
    }
  }
}

/**
 * FIFO queue of resting orders at a single price level with aggregated visible liquidity.
 */
class PriceLevel {
  public readonly price: bigint;
  public readonly queue: RestingOrder[] = [];
  public head = 0;
  public totalVisible = 0n;
  public inHeap = false;

  constructor(price: bigint) {
    this.price = price;
  }

  /** Append a resting order to the back of this price level's FIFO queue. */
  public enqueue(order: RestingOrder): void {
    this.queue.push(order);
    this.totalVisible += order.visibleQty;
  }

  /** Return the front active resting order, advancing past any lazily deleted entries. */
  public peekActive(): RestingOrder | undefined {
    while (this.head < this.queue.length && !this.queue[this.head].active) {
      this.head += 1;
    }
    if (this.head >= this.queue.length) {
      this.queue.length = 0;
      this.head = 0;
      return undefined;
    }
    return this.queue[this.head];
  }

  /** Advance the FIFO head cursor by one position. */
  public popFront(): void {
    if (this.head < this.queue.length) {
      this.head += 1;
    }
  }

  /** Adjust aggregated visible quantity at this price level. */
  public adjustVisible(delta: bigint): void {
    this.totalVisible += delta;
  }
}

/**
 * Tracks per-account open-notional limits and active exposure.
 */
class RiskLedger {
  private readonly limits = new Map<string, bigint>();
  private readonly openNotional = new Map<string, bigint>();

  /** Configure or update an account's maximum open-notional cap. */
  public setLimit(account: string, maxNotional: bigint): void {
    this.limits.set(account, maxNotional);
  }

  /** Return true if adding `delta` to `account` stays within its configured limit. */
  public canAdd(account: string, delta: bigint): boolean {
    const cap = this.limits.get(account);
    if (cap === undefined) {
      return true;
    }
    const current = this.openNotional.get(account) ?? 0n;
    return current + delta <= cap;
  }

  /** Adjust `account`'s open notional by `delta` (positive or negative). */
  public adjust(account: string, delta: bigint): void {
    const current = this.openNotional.get(account) ?? 0n;
    this.openNotional.set(account, current + delta);
  }
}

/**
 * One side (BIDS or ASKS) of a symbol's limit order book backed by a price-ordered heap.
 */
class BookSide {
  public readonly isBid: boolean;
  private readonly heap: BinaryHeap<PriceLevel>;
  private readonly levels = new Map<bigint, PriceLevel>();

  constructor(isBid: boolean) {
    this.isBid = isBid;
    this.heap = new BinaryHeap<PriceLevel>((a: PriceLevel, b: PriceLevel): number => {
      if (a.price === b.price) {
        return 0;
      }
      return isBid ? (a.price > b.price ? -1 : 1) : (a.price < b.price ? -1 : 1);
    });
  }

  /** Insert a resting order into its price level and ensure the level is indexed in the heap. */
  public addResting(order: RestingOrder): void {
    let level = this.levels.get(order.price);
    if (level === undefined) {
      level = new PriceLevel(order.price);
      this.levels.set(order.price, level);
    }
    level.enqueue(order);
    if (!level.inHeap) {
      level.inHeap = true;
      this.heap.push(level);
    }
  }

  /** Return the best non-empty price level, discarding empty levels lazily. */
  public bestLevel(): PriceLevel | undefined {
    while (this.heap.size() > 0) {
      const top = this.heap.peek();
      if (top === undefined) {
        return undefined;
      }
      if (top.totalVisible > 0n && top.peekActive() !== undefined) {
        return top;
      }
      this.heap.pop();
      top.inHeap = false;
      this.levels.delete(top.price);
    }
    return undefined;
  }

  /** Pop and return the next non-empty price level, lazily cleaning empty ones. */
  public popNextNonEmpty(): PriceLevel | undefined {
    while (this.heap.size() > 0) {
      const level = this.heap.pop();
      if (level === undefined) {
        return undefined;
      }
      if (level.totalVisible > 0n) {
        return level;
      }
      level.inHeap = false;
      this.levels.delete(level.price);
    }
    return undefined;
  }

  /** Re-insert previously popped price levels back into the heap. */
  public restoreLevels(levels: readonly PriceLevel[]): void {
    for (const level of levels) {
      this.heap.push(level);
    }
  }

  /** Adjust visible quantity for an existing price level. */
  public adjustLevelVisible(price: bigint, delta: bigint): void {
    const level = this.levels.get(price);
    if (level !== undefined) {
      level.adjustVisible(delta);
    }
  }

  /** Format up to `depth` top visible price levels without mutating logical book state. */
  public formatTopLevels(depth: number): string {
    if (depth <= 0) {
      return "NONE";
    }
    const popped: PriceLevel[] = [];
    const parts: string[] = [];
    while (parts.length < depth) {
      const level = this.popNextNonEmpty();
      if (level === undefined) {
        break;
      }
      parts.push(`${level.price}:${level.totalVisible}`);
      popped.push(level);
    }
    this.restoreLevels(popped);
    return parts.length > 0 ? parts.join(",") : "NONE";
  }
}

/**
 * Simulate one price level for FOK under CANCEL_NEWEST self-trade prevention.
 */
function simulateCancelNewestLevel(level: PriceLevel, account: string, remaining: bigint): FokLevelResult {
  let rem = remaining;
  let totalAvail = 0n;
  for (let i = level.head; i < level.queue.length; i += 1) {
    const resting = level.queue[i];
    if (!resting.active) {
      continue;
    }
    if (resting.account === account) {
      return { remaining: rem, blocked: rem > 0n };
    }
    rem = resting.visibleQty >= rem ? 0n : rem - resting.visibleQty;
    if (rem === 0n) {
      return { remaining: 0n, blocked: false };
    }
    totalAvail += resting.visibleQty + resting.hiddenQty;
  }
  return { remaining: totalAvail >= remaining ? 0n : remaining - totalAvail, blocked: false };
}

/**
 * Simulate one price level for FOK under NONE or CANCEL_OLDEST self-trade prevention.
 */
function simulateLevelFok(level: PriceLevel, incoming: IncomingOrder, remaining: bigint): FokLevelResult {
  if (incoming.stp === "CANCEL_NEWEST") {
    return simulateCancelNewestLevel(level, incoming.account, remaining);
  }
  let rem = remaining;
  for (let i = level.head; i < level.queue.length && rem > 0n; i += 1) {
    const resting = level.queue[i];
    if (!resting.active) {
      continue;
    }
    if (incoming.stp === "CANCEL_OLDEST" && resting.account === incoming.account) {
      continue;
    }
    const avail = resting.visibleQty + resting.hiddenQty;
    rem = avail >= rem ? 0n : rem - avail;
  }
  return { remaining: rem, blocked: false };
}

/**
 * Non-destructively simulate whether an incoming FOK order can be completely filled on `side`.
 */
function canFillFokOnSide(side: BookSide, incoming: IncomingOrder): boolean {
  const popped: PriceLevel[] = [];
  let remaining = incoming.rem;
  let blocked = false;
  while (remaining > 0n && !blocked) {
    const level = side.popNextNonEmpty();
    if (level === undefined) {
      break;
    }
    popped.push(level);
    const crosses = side.isBid ? level.price >= incoming.price : level.price <= incoming.price;
    if (!crosses) {
      break;
    }
    const res = simulateLevelFok(level, incoming, remaining);
    remaining = res.remaining;
    blocked = res.blocked;
  }
  side.restoreLevels(popped);
  return remaining === 0n && !blocked;
}

/**
 * Build a comparator for pending stop-limit heaps (min-heap for BUY, max-heap for SELL).
 */
function makeStopComparator(isBuy: boolean): (a: PendingStopOrder, b: PendingStopOrder) => number {
  return (a: PendingStopOrder, b: PendingStopOrder): number => {
    if (a.stopPrice !== b.stopPrice) {
      return isBuy ? (a.stopPrice < b.stopPrice ? -1 : 1) : (a.stopPrice > b.stopPrice ? -1 : 1);
    }
    return a.prio < b.prio ? -1 : 1;
  };
}

/**
 * Per-symbol state: bid/ask books, pending stop-limit heaps, and cumulative trade statistics.
 */
class SymbolBook {
  public readonly bids = new BookSide(true);
  public readonly asks = new BookSide(false);
  private readonly buyStops = new BinaryHeap<PendingStopOrder>(makeStopComparator(true));
  private readonly sellStops = new BinaryHeap<PendingStopOrder>(makeStopComparator(false));
  public readonly stats: SymbolStats = { trades: 0n, vol: 0n, notional: 0n, lastPx: null };
  public openCount = 0;
  public stopCount = 0;

  /** Return the book side matching `side`, or the opposite side when `opposite` is true. */
  public sideFor(side: Side, opposite: boolean): BookSide {
    const wantBid = opposite ? side === "SELL" : side === "BUY";
    return wantBid ? this.bids : this.asks;
  }

  /** Register a pending stop-limit order on this symbol. */
  public addStop(stop: PendingStopOrder): void {
    this.stopCount += 1;
    const target = stop.side === "BUY" ? this.buyStops : this.sellStops;
    target.push(stop);
  }

  /** Pop and return all pending stops triggered by trade prices in `[minPx, maxPx]`, sorted by `prio`. */
  public popTriggeredStops(minPx: bigint, maxPx: bigint): PendingStopOrder[] {
    const triggered: PendingStopOrder[] = [];
    this.drainStopHeap(this.buyStops, maxPx, true, triggered);
    this.drainStopHeap(this.sellStops, minPx, false, triggered);
    triggered.sort((a: PendingStopOrder, b: PendingStopOrder): number => (a.prio < b.prio ? -1 : 1));
    return triggered;
  }

  /** Update cumulative symbol statistics after a trade execution. */
  public recordTrade(price: bigint, qty: bigint): void {
    this.stats.trades += 1n;
    this.stats.vol += qty;
    this.stats.notional += qty * price;
    this.stats.lastPx = price;
  }

  /** Format the L2 BOOK or STATS query output line for this symbol. */
  public formatQuery(symbol: string, depth: number | null): string {
    if (depth !== null) {
      return `BOOK ${symbol} BIDS ${this.bids.formatTopLevels(depth)} ASKS ${this.asks.formatTopLevels(depth)}`;
    }
    const last = this.stats.lastPx === null ? "NONE" : this.stats.lastPx.toString();
    return `STATS ${symbol} TRADES ${this.stats.trades} VOL ${this.stats.vol} NOTIONAL ${this.stats.notional} LAST ${last} OPEN ${this.openCount} STOPS ${this.stopCount}`;
  }

  private drainStopHeap(
    heap: BinaryHeap<PendingStopOrder>,
    threshold: bigint,
    isBuy: boolean,
    out: PendingStopOrder[],
  ): void {
    while (heap.size() > 0) {
      const top = heap.peek();
      if (top === undefined) {
        break;
      }
      if (!top.active) {
        heap.pop();
        continue;
      }
      const triggers = isBuy ? top.stopPrice <= threshold : top.stopPrice >= threshold;
      if (!triggers) {
        break;
      }
      heap.pop();
      top.active = false;
      this.stopCount -= 1;
      out.push(top);
    }
  }
}

/**
 * Executes price-time matching, iceberg replenishment, remainder resting, and stop-limit cascades.
 */
class MatchingProcessor {
  private readonly risk: RiskLedger;
  private readonly orders: Map<bigint, TrackedOrder>;
  private readonly output: string[];
  private tradeSeq = 0n;
  private prioSeq = 0n;

  constructor(risk: RiskLedger, orders: Map<bigint, TrackedOrder>, output: string[]) {
    this.risk = risk;
    this.orders = orders;
    this.output = output;
  }

  /** Allocate and return the next global time-priority sequence number. */
  public nextPrio(): bigint {
    this.prioSeq += 1n;
    return this.prioSeq;
  }

  /** Match an incoming order, rest any eligible remainder, and run stop-limit cascades if trades occurred. */
  public matchAndSettle(book: SymbolBook, incoming: IncomingOrder): void {
    const prio = this.nextPrio();
    const outcome = this.executeMatch(book, incoming);
    if (incoming.rem > 0n && !outcome.cancelledNewest) {
      this.handleRemainder(book, incoming, prio);
    }
    if (outcome.range.traded) {
      this.runStopCascade(book, outcome.range);
    }
  }

  private executeMatch(book: SymbolBook, incoming: IncomingOrder): MatchOutcome {
    const opp = book.sideFor(incoming.side, true);
    const range: TradeRange = { traded: false, minPx: 0n, maxPx: 0n };
    let cancelledNewest = false;

    while (incoming.rem > 0n) {
      const level = opp.bestLevel();
      if (level === undefined || !this.priceMatches(incoming, level.price)) {
        break;
      }
      const resting = level.peekActive();
      if (resting === undefined) {
        continue;
      }
      if (incoming.account === resting.account && incoming.stp !== "NONE") {
        if (incoming.stp === "CANCEL_NEWEST") {
          this.output.push(`CANCELLED ${incoming.orderId} STP`);
          incoming.rem = 0n;
          cancelledNewest = true;
          break;
        }
        this.cancelRestingForStp(book, level, resting);
        continue;
      }
      this.applyFill(book, level, incoming, resting, range);
    }
    return { range, cancelledNewest };
  }

  private priceMatches(incoming: IncomingOrder, restingPrice: bigint): boolean {
    if (incoming.type === "MARKET") {
      return true;
    }
    return incoming.side === "BUY" ? restingPrice <= incoming.price : restingPrice >= incoming.price;
  }

  private cancelRestingForStp(book: SymbolBook, level: PriceLevel, resting: RestingOrder): void {
    resting.active = false;
    level.popFront();
    level.adjustVisible(-resting.visibleQty);
    book.openCount -= 1;
    this.orders.delete(resting.orderId);
    this.risk.adjust(resting.account, -(resting.visibleQty + resting.hiddenQty) * resting.price);
    this.output.push(`CANCELLED ${resting.orderId} STP`);
  }

  private applyFill(
    book: SymbolBook,
    level: PriceLevel,
    incoming: IncomingOrder,
    resting: RestingOrder,
    range: TradeRange,
  ): void {
    const fillQty = incoming.rem < resting.visibleQty ? incoming.rem : resting.visibleQty;
    const execPx = resting.price;
    this.tradeSeq += 1n;
    const buyId = incoming.side === "BUY" ? incoming.orderId : resting.orderId;
    const sellId = incoming.side === "SELL" ? incoming.orderId : resting.orderId;
    this.output.push(`TRADE ${this.tradeSeq} ${incoming.symbol} ${buyId} ${sellId} ${execPx} ${fillQty}`);

    book.recordTrade(execPx, fillQty);
    range.minPx = !range.traded || execPx < range.minPx ? execPx : range.minPx;
    range.maxPx = !range.traded || execPx > range.maxPx ? execPx : range.maxPx;
    range.traded = true;

    incoming.rem -= fillQty;
    resting.visibleQty -= fillQty;
    level.adjustVisible(-fillQty);
    this.risk.adjust(resting.account, -(fillQty * resting.price));
    this.updateRestingAfterFill(book, level, resting);
  }

  private updateRestingAfterFill(book: SymbolBook, level: PriceLevel, resting: RestingOrder): void {
    if (resting.visibleQty > 0n) {
      return;
    }
    level.popFront();
    if (resting.hiddenQty > 0n) {
      const nextVis = resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
      resting.visibleQty = nextVis;
      resting.hiddenQty -= nextVis;
      resting.prio = this.nextPrio();
      level.enqueue(resting);
      return;
    }
    resting.active = false;
    book.openCount -= 1;
    this.orders.delete(resting.orderId);
  }

  private handleRemainder(book: SymbolBook, incoming: IncomingOrder, prio: bigint): void {
    if (incoming.type === "IOC" || incoming.type === "MARKET") {
      const reason = incoming.type === "IOC" ? "IOC" : "MARKET_UNFILLED";
      this.output.push(`CANCELLED ${incoming.orderId} ${reason}`);
      return;
    }
    const isIceberg = incoming.type === "ICEBERG";
    const vis = isIceberg && incoming.displayQty < incoming.rem ? incoming.displayQty : incoming.rem;
    const resting: RestingOrder = {
      kind: "RESTING",
      orderId: incoming.orderId,
      account: incoming.account,
      symbol: incoming.symbol,
      side: incoming.side,
      isIceberg,
      price: incoming.price,
      visibleQty: vis,
      hiddenQty: incoming.rem - vis,
      displayQty: isIceberg ? incoming.displayQty : 0n,
      stp: incoming.stp,
      prio,
      active: true,
    };
    this.risk.adjust(resting.account, incoming.rem * resting.price);
    this.orders.set(resting.orderId, resting);
    book.openCount += 1;
    book.sideFor(resting.side, false).addResting(resting);
  }

  private runStopCascade(book: SymbolBook, initialRange: TradeRange): void {
    const queue = book.popTriggeredStops(initialRange.minPx, initialRange.maxPx);
    let head = 0;
    while (head < queue.length) {
      const stop = queue[head];
      head += 1;
      this.orders.delete(stop.orderId);
      this.output.push(`TRIGGERED ${stop.orderId}`);
      this.risk.adjust(stop.account, -(stop.qty * stop.price));
      const prio = this.nextPrio();
      const incoming: IncomingOrder = {
        orderId: stop.orderId,
        account: stop.account,
        symbol: stop.symbol,
        side: stop.side,
        type: "LIMIT",
        price: stop.price,
        rem: stop.qty,
        displayQty: 0n,
        stp: stop.stp,
      };
      const outcome = this.executeMatch(book, incoming);
      if (incoming.rem > 0n && !outcome.cancelledNewest) {
        this.handleRemainder(book, incoming, prio);
      }
      if (outcome.range.traded) {
        for (const nextStop of book.popTriggeredStops(outcome.range.minPx, outcome.range.maxPx)) {
          queue.push(nextStop);
        }
      }
    }
  }
}

/**
 * Multi-symbol limit order book command dispatcher and lifecycle manager.
 */
class OrderBookEngine {
  private readonly risk = new RiskLedger();
  private readonly symbols = new Map<string, SymbolBook>();
  private readonly orders = new Map<bigint, TrackedOrder>();
  private readonly output: string[] = [];
  private readonly matcher: MatchingProcessor;
  private readonly handlers: Record<string, (tokens: string[]) => void>;

  constructor() {
    this.matcher = new MatchingProcessor(this.risk, this.orders, this.output);
    this.handlers = {
      RISK: (t: string[]): void => this.risk.setLimit(t[1], BigInt(t[2])),
      PLACE: (t: string[]): void => this.handlePlace(t),
      CANCEL: (t: string[]): void => this.handleCancel(BigInt(t[1])),
      MODIFY: (t: string[]): void => this.handleModify(BigInt(t[1]), BigInt(t[2]), BigInt(t[3])),
      BOOK: (t: string[]): void => this.handleQuery(t[1], Number(t[2])),
      STATS: (t: string[]): void => this.handleQuery(t[1], null),
    };
  }

  /** Process one non-empty command line; returns false when `END` is reached. */
  public processLine(line: string): boolean {
    const tokens = line.trim().split(/\s+/);
    const cmd = tokens[0];
    if (cmd === "END") {
      return false;
    }
    const handler = this.handlers[cmd];
    if (handler !== undefined) {
      handler(tokens);
    }
    return true;
  }

  /** Return all accumulated output lines joined by newlines. */
  public getOutput(): string {
    return this.output.length > 0 ? `${this.output.join("\n")}\n` : "";
  }

  private getOrCreateSymbol(symbol: string): SymbolBook {
    let book = this.symbols.get(symbol);
    if (book === undefined) {
      book = new SymbolBook();
      this.symbols.set(symbol, book);
    }
    return book;
  }

  private handlePlace(tokens: string[]): void {
    const orderId = BigInt(tokens[1]);
    const account = tokens[2];
    const symbol = tokens[3];
    const side = tokens[4] as Side;
    const type = tokens[5] as OrderType;
    const price = BigInt(tokens[6]);
    const qty = BigInt(tokens[7]);
    const extra = BigInt(tokens[8]);
    const stp = tokens[9] as StpMode;

    if ((type === "LIMIT" || type === "ICEBERG" || type === "STOP_LIMIT") && !this.risk.canAdd(account, qty * price)) {
      this.output.push(`REJECTED ${orderId} RISK_LIMIT`);
      return;
    }
    const book = this.getOrCreateSymbol(symbol);
    if (type === "STOP_LIMIT") {
      this.submitStopOrder(book, { orderId, account, symbol, side, price, qty, stopPrice: extra, stp });
      return;
    }
    const incoming: IncomingOrder = { orderId, account, symbol, side, type, price, rem: qty, displayQty: extra, stp };
    if (type === "FOK" && !canFillFokOnSide(book.sideFor(side, true), incoming)) {
      this.output.push(`REJECTED ${orderId} FOK_UNFILLABLE`);
      return;
    }
    this.matcher.matchAndSettle(book, incoming);
  }

  private submitStopOrder(
    book: SymbolBook,
    spec: Omit<PendingStopOrder, "kind" | "prio" | "active">,
  ): void {
    const stop: PendingStopOrder = {
      kind: "STOP",
      orderId: spec.orderId,
      account: spec.account,
      symbol: spec.symbol,
      side: spec.side,
      price: spec.price,
      qty: spec.qty,
      stopPrice: spec.stopPrice,
      stp: spec.stp,
      prio: this.matcher.nextPrio(),
      active: true,
    };
    this.risk.adjust(stop.account, stop.qty * stop.price);
    this.orders.set(stop.orderId, stop);
    book.addStop(stop);
  }

  private handleCancel(orderId: bigint): void {
    const tracked = this.orders.get(orderId);
    if (tracked === undefined || !tracked.active) {
      this.output.push(`ERR ${orderId} NOT_FOUND`);
      return;
    }
    tracked.active = false;
    this.orders.delete(orderId);
    const book = this.symbols.get(tracked.symbol);
    if (tracked.kind === "STOP") {
      if (book !== undefined) {
        book.stopCount -= 1;
      }
      this.risk.adjust(tracked.account, -(tracked.qty * tracked.price));
    } else {
      if (book !== undefined) {
        book.openCount -= 1;
        book.sideFor(tracked.side, false).adjustLevelVisible(tracked.price, -tracked.visibleQty);
      }
      this.risk.adjust(tracked.account, -(tracked.visibleQty + tracked.hiddenQty) * tracked.price);
    }
    this.output.push(`CANCELLED ${orderId} USER`);
  }

  private handleModify(orderId: bigint, newPrice: bigint, newQty: bigint): void {
    const tracked = this.orders.get(orderId);
    if (tracked === undefined || !tracked.active || tracked.kind !== "RESTING") {
      this.output.push(`ERR ${orderId} NOT_MODIFIABLE`);
      return;
    }
    const oldTotal = tracked.visibleQty + tracked.hiddenQty;
    const notionalDelta = newQty * newPrice - oldTotal * tracked.price;
    if (!this.risk.canAdd(tracked.account, notionalDelta)) {
      this.output.push(`REJECTED ${orderId} RISK_LIMIT`);
      return;
    }
    this.output.push(`MODIFIED ${orderId}`);
    const book = this.symbols.get(tracked.symbol);
    if (book === undefined) {
      return;
    }
    if (newPrice === tracked.price && newQty <= oldTotal) {
      const oldVis = tracked.visibleQty;
      const newVis = tracked.isIceberg ? (oldVis < newQty ? oldVis : newQty) : newQty;
      tracked.visibleQty = newVis;
      tracked.hiddenQty = newQty - newVis;
      book.sideFor(tracked.side, false).adjustLevelVisible(tracked.price, newVis - oldVis);
      this.risk.adjust(tracked.account, notionalDelta);
      return;
    }
    this.modifyWithRematch(book, tracked, newPrice, newQty);
  }

  private modifyWithRematch(book: SymbolBook, oldOrder: RestingOrder, newPrice: bigint, newQty: bigint): void {
    oldOrder.active = false;
    book.openCount -= 1;
    book.sideFor(oldOrder.side, false).adjustLevelVisible(oldOrder.price, -oldOrder.visibleQty);
    this.orders.delete(oldOrder.orderId);
    this.risk.adjust(oldOrder.account, -(oldOrder.visibleQty + oldOrder.hiddenQty) * oldOrder.price);

    this.matcher.matchAndSettle(book, {
      orderId: oldOrder.orderId,
      account: oldOrder.account,
      symbol: oldOrder.symbol,
      side: oldOrder.side,
      type: oldOrder.isIceberg ? "ICEBERG" : "LIMIT",
      price: newPrice,
      rem: newQty,
      displayQty: oldOrder.displayQty,
      stp: oldOrder.stp,
    });
  }

  private handleQuery(symbol: string, depth: number | null): void {
    const book = this.symbols.get(symbol);
    if (book !== undefined) {
      this.output.push(book.formatQuery(symbol, depth));
      return;
    }
    const emptyLine =
      depth !== null
        ? `BOOK ${symbol} BIDS NONE ASKS NONE`
        : `STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`;
    this.output.push(emptyLine);
  }
}

/**
 * Entry point: reads commands from stdin and writes engine outputs to stdout.
 */
function main(): void {
  const input = readFileSync(0, "utf8");
  const engine = new OrderBookEngine();
  const lines = input.split(/\r?\n/);
  for (const raw of lines) {
    if (raw.trim().length === 0) {
      continue;
    }
    if (!engine.processLine(raw)) {
      break;
    }
  }
  const out = engine.getOutput();
  if (out.length > 0) {
    process.stdout.write(out);
  }
}

main();
```

## Model: `gemini-neon-medium`

### Candidate Alpha
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 2671.7 ms | **Stress Time:** 355.7 ms
- **Single-File Compliant:** True

```typescript
import { readFileSync } from 'node:fs';

type Side = 'BUY' | 'SELL';
type OrderType = 'LIMIT' | 'MARKET' | 'IOC' | 'FOK' | 'ICEBERG' | 'STOP_LIMIT';
type RestingType = 'LIMIT' | 'ICEBERG';
type StpMode = 'NONE' | 'CANCEL_NEWEST' | 'CANCEL_OLDEST';

class BinaryHeap<T> {
  private items: T[] = [];
  private readonly higherPriority: (a: T, b: T) => boolean;

  constructor(higherPriority: (a: T, b: T) => boolean) {
    this.higherPriority = higherPriority;
  }

  get size(): number {
    return this.items.length;
  }

  peek(): T | undefined {
    return this.items[0];
  }

  push(item: T): void {
    const items = this.items;
    items.push(item);
    let idx = items.length - 1;
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      if (this.higherPriority(items[idx], items[parent])) {
        const tmp = items[idx];
        items[idx] = items[parent];
        items[parent] = tmp;
        idx = parent;
      } else {
        break;
      }
    }
  }

  pop(): T | undefined {
    const items = this.items;
    if (items.length === 0) return undefined;
    const top = items[0];
    const last = items.pop()!;
    if (items.length > 0) {
      items[0] = last;
      let idx = 0;
      const len = items.length;
      while (true) {
        const left = (idx << 1) + 1;
        const right = left + 1;
        let best = idx;
        if (left < len && this.higherPriority(items[left], items[best])) {
          best = left;
        }
        if (right < len && this.higherPriority(items[right], items[best])) {
          best = right;
        }
        if (best === idx) break;
        const tmp = items[idx];
        items[idx] = items[best];
        items[best] = tmp;
        idx = best;
      }
    }
    return top;
  }
}

interface RestingOrder {
  id: bigint;
  account: string;
  symbol: string;
  side: Side;
  type: RestingType;
  price: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  displayQty: bigint;
  stp: StpMode;
  prio: number;
  prev: RestingOrder | null;
  next: RestingOrder | null;
}

interface StopOrder {
  id: bigint;
  account: string;
  symbol: string;
  side: Side;
  price: bigint;
  qty: bigint;
  stopPrice: bigint;
  stp: StpMode;
  prio: number;
  active: boolean;
}

class PriceLevel {
  readonly price: bigint;
  head: RestingOrder | null = null;
  tail: RestingOrder | null = null;
  orderCount = 0;
  totalVisibleQty = 0n;
  totalQty = 0n;
  readonly accountTotalQty: Map<string, bigint> = new Map();

  constructor(price: bigint) {
    this.price = price;
  }

  addAccountQty(account: string, delta: bigint): void {
    const cur = this.accountTotalQty.get(account) ?? 0n;
    const next = cur + delta;
    if (next <= 0n) {
      this.accountTotalQty.delete(account);
    } else {
      this.accountTotalQty.set(account, next);
    }
  }

  pushBack(order: RestingOrder): void {
    order.prev = this.tail;
    order.next = null;
    if (this.tail !== null) {
      this.tail.next = order;
    } else {
      this.head = order;
    }
    this.tail = order;
    this.orderCount++;
    const tot = order.visibleQty + order.hiddenQty;
    this.totalVisibleQty += order.visibleQty;
    this.totalQty += tot;
    this.addAccountQty(order.account, tot);
  }

  unlink(order: RestingOrder): void {
    if (order.prev !== null) {
      order.prev.next = order.next;
    } else {
      this.head = order.next;
    }
    if (order.next !== null) {
      order.next.prev = order.prev;
    } else {
      this.tail = order.prev;
    }
    order.prev = null;
    order.next = null;
    this.orderCount--;
  }

  moveToBack(order: RestingOrder): void {
    if (this.tail === order) return;
    if (order.prev !== null) {
      order.prev.next = order.next;
    } else {
      this.head = order.next;
    }
    if (order.next !== null) {
      order.next.prev = order.prev;
    }
    order.prev = this.tail;
    order.next = null;
    if (this.tail !== null) {
      this.tail.next = order;
    } else {
      this.head = order;
    }
    this.tail = order;
  }
}

class BookSide {
  readonly isBid: boolean;
  readonly levels: Map<bigint, PriceLevel> = new Map();
  readonly heap: BinaryHeap<bigint>;
  readonly inHeap: Set<bigint> = new Set();

  constructor(isBid: boolean) {
    this.isBid = isBid;
    this.heap = new BinaryHeap<bigint>(isBid ? (a, b) => a > b : (a, b) => a < b);
  }

  addOrder(order: RestingOrder): void {
    let level = this.levels.get(order.price);
    if (level === undefined) {
      level = new PriceLevel(order.price);
      this.levels.set(order.price, level);
      if (!this.inHeap.has(order.price)) {
        this.inHeap.add(order.price);
        this.heap.push(order.price);
      }
    }
    level.pushBack(order);
  }

  removeOrderWithQty(order: RestingOrder): void {
    const level = this.levels.get(order.price);
    if (level === undefined) return;
    const remTotal = order.visibleQty + order.hiddenQty;
    level.totalVisibleQty -= order.visibleQty;
    level.totalQty -= remTotal;
    level.addAccountQty(order.account, -remTotal);
    level.unlink(order);
    if (level.orderCount === 0) {
      this.levels.delete(order.price);
    }
  }

  removeEmptyOrder(order: RestingOrder): void {
    const level = this.levels.get(order.price);
    if (level === undefined) return;
    level.unlink(order);
    if (level.orderCount === 0) {
      this.levels.delete(order.price);
    }
  }

  bestLevel(): PriceLevel | null {
    while (this.heap.size > 0) {
      const px = this.heap.peek()!;
      const level = this.levels.get(px);
      if (level !== undefined && level.orderCount > 0) {
        return level;
      }
      this.heap.pop();
      this.inHeap.delete(px);
    }
    return null;
  }

  topLevels(depth: number): PriceLevel[] {
    if (depth <= 0) return [];
    const result: PriceLevel[] = [];
    const poppedPrices: bigint[] = [];
    while (result.length < depth && this.heap.size > 0) {
      const px = this.heap.pop()!;
      this.inHeap.delete(px);
      const level = this.levels.get(px);
      if (level !== undefined && level.orderCount > 0) {
        result.push(level);
        poppedPrices.push(px);
      }
    }
    for (let i = 0; i < poppedPrices.length; i++) {
      const px = poppedPrices[i];
      if (!this.inHeap.has(px)) {
        this.inHeap.add(px);
        this.heap.push(px);
      }
    }
    return result;
  }
}

class SymbolBook {
  readonly symbol: string;
  readonly bids = new BookSide(true);
  readonly asks = new BookSide(false);
  readonly buyStops = new BinaryHeap<StopOrder>((a, b) => a.stopPrice < b.stopPrice);
  readonly sellStops = new BinaryHeap<StopOrder>((a, b) => a.stopPrice > b.stopPrice);

  tradeCount = 0;
  totalVol = 0n;
  totalNotional = 0n;
  lastTradePrice: bigint | null = null;
  openCount = 0;
  stopCount = 0;

  constructor(symbol: string) {
    this.symbol = symbol;
  }
}

interface IncomingOrder {
  id: bigint;
  account: string;
  symbol: string;
  side: Side;
  type: Exclude<OrderType, 'STOP_LIMIT'>;
  price: bigint;
  rem: bigint;
  displayQty: bigint;
  stp: StpMode;
  prio: number;
}

class MatchingEngine {
  private tradeSeq = 0;
  private prioSeq = 0;

  private readonly books: Map<string, SymbolBook> = new Map();
  private readonly restingOrders: Map<bigint, RestingOrder> = new Map();
  private readonly pendingStops: Map<bigint, StopOrder> = new Map();
  private readonly riskCaps: Map<string, bigint> = new Map();
  private readonly openNotional: Map<string, bigint> = new Map();

  readonly output: string[] = [];

  private getBook(symbol: string): SymbolBook {
    let book = this.books.get(symbol);
    if (book === undefined) {
      book = new SymbolBook(symbol);
      this.books.set(symbol, book);
    }
    return book;
  }

  private getOpenNotional(account: string): bigint {
    return this.openNotional.get(account) ?? 0n;
  }

  private addOpenNotional(account: string, delta: bigint): void {
    const next = this.getOpenNotional(account) + delta;
    this.openNotional.set(account, next);
  }

  private checkRiskLimit(account: string, delta: bigint): boolean {
    const cap = this.riskCaps.get(account);
    if (cap === undefined) return true;
    return this.getOpenNotional(account) + delta <= cap;
  }

  handleRisk(account: string, maxNotional: bigint): void {
    this.riskCaps.set(account, maxNotional);
  }

  handlePlace(
    id: bigint,
    account: string,
    symbol: string,
    side: Side,
    type: OrderType,
    price: bigint,
    qty: bigint,
    extra: bigint,
    stp: StpMode,
  ): void {
    // Step A: Risk check for LIMIT, ICEBERG, STOP_LIMIT
    if (type === 'LIMIT' || type === 'ICEBERG' || type === 'STOP_LIMIT') {
      if (!this.checkRiskLimit(account, qty * price)) {
        this.output.push(`REJECTED ${id} RISK_LIMIT`);
        return;
      }
    }

    const book = this.getBook(symbol);

    // Step B: STOP_LIMIT submission
    if (type === 'STOP_LIMIT') {
      const stop: StopOrder = {
        id,
        account,
        symbol,
        side,
        price,
        qty,
        stopPrice: extra,
        stp,
        prio: ++this.prioSeq,
        active: true,
      };
      this.pendingStops.set(id, stop);
      book.stopCount++;
      if (side === 'BUY') {
        book.buyStops.push(stop);
      } else {
        book.sellStops.push(stop);
      }
      this.addOpenNotional(account, qty * price);
      return;
    }

    // Step C: FOK atomicity check
    if (type === 'FOK') {
      if (!this.canFillFok(book, side, price, qty, account, stp)) {
        this.output.push(`REJECTED ${id} FOK_UNFILLABLE`);
        return;
      }
    }

    const incoming: IncomingOrder = {
      id,
      account,
      symbol,
      side,
      type,
      price,
      rem: qty,
      displayQty: type === 'ICEBERG' ? extra : 0n,
      stp,
      prio: 0,
    };

    const range = this.executeMatchAndRest(book, incoming);
    if (range !== null) {
      this.triggerStopCascade(book, range[0], range[1]);
    }
  }

  private canFillFok(
    book: SymbolBook,
    side: Side,
    price: bigint,
    qty: bigint,
    account: string,
    stp: StpMode,
  ): boolean {
    const oppSide = side === 'BUY' ? book.asks : book.bids;
    let rem = qty;
    const poppedPrices: bigint[] = [];
    let fillable = false;

    while (rem > 0n && oppSide.heap.size > 0) {
      const px = oppSide.heap.pop()!;
      oppSide.inHeap.delete(px);
      const level = oppSide.levels.get(px);
      if (level === undefined || level.orderCount === 0) {
        continue;
      }
      poppedPrices.push(px);

      const crosses = side === 'BUY' ? px <= price : px >= price;
      if (!crosses) {
        break;
      }

      if (stp === 'NONE') {
        if (level.totalQty >= rem) {
          rem = 0n;
          fillable = true;
          break;
        }
        rem -= level.totalQty;
      } else if (stp === 'CANCEL_OLDEST') {
        const ownQty = level.accountTotalQty.get(account) ?? 0n;
        const avail = level.totalQty - ownQty;
        if (avail >= rem) {
          rem = 0n;
          fillable = true;
          break;
        }
        rem -= avail;
      } else {
        // CANCEL_NEWEST
        if (!level.accountTotalQty.has(account)) {
          if (level.totalQty >= rem) {
            rem = 0n;
            fillable = true;
            break;
          }
          rem -= level.totalQty;
        } else {
          // Exact FIFO + iceberg replenishment simulation at this level
          const queue: { account: string; vis: bigint; hid: bigint; disp: bigint }[] = [];
          for (let cur = level.head; cur !== null; cur = cur.next) {
            queue.push({
              account: cur.account,
              vis: cur.visibleQty,
              hid: cur.hiddenQty,
              disp: cur.displayQty,
            });
          }
          let qHead = 0;
          let hitStp = false;
          while (rem > 0n && qHead < queue.length) {
            const o = queue[qHead++];
            if (o.account === account) {
              hitStp = true;
              break;
            }
            const fill = rem < o.vis ? rem : o.vis;
            rem -= fill;
            o.vis -= fill;
            if (o.vis === 0n && o.hid > 0n) {
              const rep = o.disp < o.hid ? o.disp : o.hid;
              o.vis = rep;
              o.hid -= rep;
              queue.push(o);
            }
          }
          if (rem === 0n) {
            fillable = true;
          }
          if (hitStp || fillable) {
            break;
          }
        }
      }
    }

    for (let i = 0; i < poppedPrices.length; i++) {
      const px = poppedPrices[i];
      if (!oppSide.inHeap.has(px)) {
        oppSide.inHeap.add(px);
        oppSide.heap.push(px);
      }
    }

    return fillable;
  }

  private executeMatchAndRest(
    book: SymbolBook,
    incoming: IncomingOrder,
  ): [bigint, bigint] | null {
    incoming.prio = ++this.prioSeq;

    const oppSide = incoming.side === 'BUY' ? book.asks : book.bids;
    let cancelledByStp = false;
    let minTradePx: bigint | null = null;
    let maxTradePx: bigint | null = null;

    while (incoming.rem > 0n) {
      const bestLevel = oppSide.bestLevel();
      if (bestLevel === null) break;

      const resting = bestLevel.head!;
      const crosses =
        incoming.type === 'MARKET' ||
        (incoming.side === 'BUY'
          ? resting.price <= incoming.price
          : resting.price >= incoming.price);
      if (!crosses) break;

      // Self-Trade Prevention
      if (incoming.account === resting.account && incoming.stp !== 'NONE') {
        if (incoming.stp === 'CANCEL_NEWEST') {
          this.output.push(`CANCELLED ${incoming.id} STP`);
          incoming.rem = 0n;
          cancelledByStp = true;
          break;
        } else {
          // CANCEL_OLDEST
          const remTotal = resting.visibleQty + resting.hiddenQty;
          oppSide.removeOrderWithQty(resting);
          this.restingOrders.delete(resting.id);
          book.openCount--;
          this.addOpenNotional(resting.account, -(remTotal * resting.price));
          this.output.push(`CANCELLED ${resting.id} STP`);
          continue;
        }
      }

      // Fill execution
      const fillQty =
        incoming.rem < resting.visibleQty ? incoming.rem : resting.visibleQty;
      const execPrice = resting.price;
      const tradeId = ++this.tradeSeq;

      const buyId = incoming.side === 'BUY' ? incoming.id : resting.id;
      const sellId = incoming.side === 'SELL' ? incoming.id : resting.id;
      this.output.push(
        `TRADE ${tradeId} ${book.symbol} ${buyId} ${sellId} ${execPrice} ${fillQty}`,
      );

      book.tradeCount++;
      book.totalVol += fillQty;
      book.totalNotional += fillQty * execPrice;
      book.lastTradePrice = execPrice;

      if (minTradePx === null || execPrice < minTradePx) minTradePx = execPrice;
      if (maxTradePx === null || execPrice > maxTradePx) maxTradePx = execPrice;

      incoming.rem -= fillQty;
      resting.visibleQty -= fillQty;
      bestLevel.totalVisibleQty -= fillQty;
      bestLevel.totalQty -= fillQty;
      bestLevel.addAccountQty(resting.account, -fillQty);
      this.addOpenNotional(resting.account, -(fillQty * resting.price));

      if (resting.visibleQty === 0n) {
        if (resting.hiddenQty > 0n) {
          const replenish =
            resting.displayQty < resting.hiddenQty
              ? resting.displayQty
              : resting.hiddenQty;
          resting.visibleQty = replenish;
          resting.hiddenQty -= replenish;
          resting.prio = ++this.prioSeq;
          bestLevel.totalVisibleQty += replenish;
          bestLevel.moveToBack(resting);
        } else {
          oppSide.removeEmptyOrder(resting);
          this.restingOrders.delete(resting.id);
          book.openCount--;
        }
      }
    }

    // Step E: Post-match remainder handling
    if (incoming.rem > 0n && !cancelledByStp) {
      if (incoming.type === 'LIMIT' || incoming.type === 'ICEBERG') {
        const visibleQty =
          incoming.type === 'ICEBERG'
            ? incoming.displayQty < incoming.rem
              ? incoming.displayQty
              : incoming.rem
            : incoming.rem;
        const hiddenQty = incoming.rem - visibleQty;
        const restingOrder: RestingOrder = {
          id: incoming.id,
          account: incoming.account,
          symbol: incoming.symbol,
          side: incoming.side,
          type: incoming.type,
          price: incoming.price,
          visibleQty,
          hiddenQty,
          displayQty: incoming.type === 'ICEBERG' ? incoming.displayQty : 0n,
          stp: incoming.stp,
          prio: incoming.prio,
          prev: null,
          next: null,
        };
        const ownSide = incoming.side === 'BUY' ? book.bids : book.asks;
        ownSide.addOrder(restingOrder);
        this.restingOrders.set(restingOrder.id, restingOrder);
        book.openCount++;
        this.addOpenNotional(incoming.account, incoming.rem * incoming.price);
      } else if (incoming.type === 'IOC') {
        this.output.push(`CANCELLED ${incoming.id} IOC`);
      } else if (incoming.type === 'MARKET') {
        this.output.push(`CANCELLED ${incoming.id} MARKET_UNFILLED`);
      }
    }

    return minTradePx !== null ? [minTradePx, maxTradePx!] : null;
  }

  private collectTriggeredStops(
    book: SymbolBook,
    minPx: bigint,
    maxPx: bigint,
    queue: StopOrder[],
  ): void {
    const batch: StopOrder[] = [];

    while (book.buyStops.size > 0) {
      const top = book.buyStops.peek()!;
      if (!top.active) {
        book.buyStops.pop();
        continue;
      }
      if (top.stopPrice <= maxPx) {
        book.buyStops.pop();
        top.active = false;
        this.pendingStops.delete(top.id);
        book.stopCount--;
        batch.push(top);
      } else {
        break;
      }
    }

    while (book.sellStops.size > 0) {
      const top = book.sellStops.peek()!;
      if (!top.active) {
        book.sellStops.pop();
        continue;
      }
      if (top.stopPrice >= minPx) {
        book.sellStops.pop();
        top.active = false;
        this.pendingStops.delete(top.id);
        book.stopCount--;
        batch.push(top);
      } else {
        break;
      }
    }

    if (batch.length > 1) {
      batch.sort((a, b) => a.prio - b.prio);
    }
    for (let i = 0; i < batch.length; i++) {
      queue.push(batch[i]);
    }
  }

  private triggerStopCascade(
    book: SymbolBook,
    initialMinPx: bigint,
    initialMaxPx: bigint,
  ): void {
    const queue: StopOrder[] = [];
    this.collectTriggeredStops(book, initialMinPx, initialMaxPx, queue);

    let qHead = 0;
    while (qHead < queue.length) {
      const s = queue[qHead++];
      this.output.push(`TRIGGERED ${s.id}`);

      // Release pre-reserved stop notional; executeMatchAndRest will re-add any resting remainder.
      this.addOpenNotional(s.account, -(s.qty * s.price));

      const incoming: IncomingOrder = {
        id: s.id,
        account: s.account,
        symbol: s.symbol,
        side: s.side,
        type: 'LIMIT',
        price: s.price,
        rem: s.qty,
        displayQty: 0n,
        stp: s.stp,
        prio: 0,
      };

      const range = this.executeMatchAndRest(book, incoming);
      if (range !== null) {
        this.collectTriggeredStops(book, range[0], range[1], queue);
      }
    }
  }

  handleCancel(id: bigint): void {
    const resting = this.restingOrders.get(id);
    if (resting !== undefined) {
      const book = this.books.get(resting.symbol)!;
      const ownSide = resting.side === 'BUY' ? book.bids : book.asks;
      const remTotal = resting.visibleQty + resting.hiddenQty;
      ownSide.removeOrderWithQty(resting);
      this.restingOrders.delete(id);
      book.openCount--;
      this.addOpenNotional(resting.account, -(remTotal * resting.price));
      this.output.push(`CANCELLED ${id} USER`);
      return;
    }

    const stop = this.pendingStops.get(id);
    if (stop !== undefined && stop.active) {
      const book = this.books.get(stop.symbol)!;
      stop.active = false;
      this.pendingStops.delete(id);
      book.stopCount--;
      this.addOpenNotional(stop.account, -(stop.qty * stop.price));
      this.output.push(`CANCELLED ${id} USER`);
      return;
    }

    this.output.push(`ERR ${id} NOT_FOUND`);
  }

  handleModify(id: bigint, newPrice: bigint, newQty: bigint): void {
    const resting = this.restingOrders.get(id);
    if (resting === undefined) {
      this.output.push(`ERR ${id} NOT_MODIFIABLE`);
      return;
    }

    const oldTotalQty = resting.visibleQty + resting.hiddenQty;
    const oldNotional = oldTotalQty * resting.price;
    const newNotional = newQty * newPrice;

    if (!this.checkRiskLimit(resting.account, newNotional - oldNotional)) {
      this.output.push(`REJECTED ${id} RISK_LIMIT`);
      return;
    }

    this.output.push(`MODIFIED ${id}`);
    this.addOpenNotional(resting.account, -oldNotional);

    const book = this.books.get(resting.symbol)!;
    const ownSide = resting.side === 'BUY' ? book.bids : book.asks;

    if (newPrice === resting.price && newQty <= oldTotalQty) {
      // Case 1: Priority preserved
      const level = ownSide.levels.get(resting.price)!;
      const oldVis = resting.visibleQty;
      const newVis =
        resting.type === 'LIMIT'
          ? newQty
          : oldVis < newQty
            ? oldVis
            : newQty;
      const newHid = newQty - newVis;

      resting.visibleQty = newVis;
      resting.hiddenQty = newHid;
      level.totalVisibleQty += newVis - oldVis;
      level.totalQty += newQty - oldTotalQty;
      level.addAccountQty(resting.account, newQty - oldTotalQty);
      this.addOpenNotional(resting.account, newNotional);
    } else {
      // Case 2: Priority reset & re-match
      ownSide.removeOrderWithQty(resting);
      this.restingOrders.delete(id);
      book.openCount--;

      const incoming: IncomingOrder = {
        id: resting.id,
        account: resting.account,
        symbol: resting.symbol,
        side: resting.side,
        type: resting.type,
        price: newPrice,
        rem: newQty,
        displayQty: resting.displayQty,
        stp: resting.stp,
        prio: 0,
      };

      const range = this.executeMatchAndRest(book, incoming);
      if (range !== null) {
        this.triggerStopCascade(book, range[0], range[1]);
      }
    }
  }

  handleBook(symbol: string, depth: number): void {
    const book = this.books.get(symbol);
    if (book === undefined || depth <= 0) {
      this.output.push(`BOOK ${symbol} BIDS NONE ASKS NONE`);
      return;
    }
    const bidLevels = book.bids.topLevels(depth);
    const askLevels = book.asks.topLevels(depth);

    const bidsStr =
      bidLevels.length === 0
        ? 'NONE'
        : bidLevels.map((l) => `${l.price}:${l.totalVisibleQty}`).join(',');
    const asksStr =
      askLevels.length === 0
        ? 'NONE'
        : askLevels.map((l) => `${l.price}:${l.totalVisibleQty}`).join(',');

    this.output.push(`BOOK ${symbol} BIDS ${bidsStr} ASKS ${asksStr}`);
  }

  handleStats(symbol: string): void {
    const book = this.books.get(symbol);
    if (book === undefined) {
      this.output.push(
        `STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`,
      );
      return;
    }
    const lastStr =
      book.lastTradePrice === null ? 'NONE' : book.lastTradePrice.toString();
    this.output.push(
      `STATS ${symbol} TRADES ${book.tradeCount} VOL ${book.totalVol} NOTIONAL ${book.totalNotional} LAST ${lastStr} OPEN ${book.openCount} STOPS ${book.stopCount}`,
    );
  }
}

function main(): void {
  const input = readFileSync(0, 'utf8');
  const engine = new MatchingEngine();
  const lines = input.split(/\r?\n/);

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i].trim();
    if (line.length === 0) continue;
    const tokens = line.split(/\s+/);
    const cmd = tokens[0];

    if (cmd === 'END') {
      break;
    } else if (cmd === 'RISK') {
      engine.handleRisk(tokens[1], BigInt(tokens[2]));
    } else if (cmd === 'PLACE') {
      engine.handlePlace(
        BigInt(tokens[1]),
        tokens[2],
        tokens[3],
        tokens[4] as Side,
        tokens[5] as OrderType,
        BigInt(tokens[6]),
        BigInt(tokens[7]),
        BigInt(tokens[8]),
        tokens[9] as StpMode,
      );
    } else if (cmd === 'CANCEL') {
      engine.handleCancel(BigInt(tokens[1]));
    } else if (cmd === 'MODIFY') {
      engine.handleModify(BigInt(tokens[1]), BigInt(tokens[2]), BigInt(tokens[3]));
    } else if (cmd === 'BOOK') {
      engine.handleBook(tokens[1], Number(tokens[2]));
    } else if (cmd === 'STATS') {
      engine.handleStats(tokens[1]);
    }
  }

  if (engine.output.length > 0) {
    process.stdout.write(engine.output.join('\n') + '\n');
  }
}

main();
```

### Candidate Beta
- **Black-Box Tests:** 12/12 passed
- **Total Time:** 3073.2 ms | **Stress Time:** 405.1 ms
- **Single-File Compliant:** True

```typescript
import { readFileSync } from "node:fs";

type Side = "BUY" | "SELL";
type OrderType = "LIMIT" | "MARKET" | "IOC" | "FOK" | "ICEBERG" | "STOP_LIMIT";
type StpMode = "NONE" | "CANCEL_NEWEST" | "CANCEL_OLDEST";

interface OrderIdentity {
  readonly orderId: bigint;
  readonly account: string;
  readonly symbol: string;
  readonly side: Side;
  readonly price: bigint;
  readonly stp: StpMode;
}

interface RestingOrder extends OrderIdentity {
  readonly kind: "RESTING";
  readonly orderType: "LIMIT" | "ICEBERG";
  readonly displayQty: bigint;
  visibleQty: bigint;
  hiddenQty: bigint;
  prio: number;
  active: boolean;
}

interface PendingStopOrder extends OrderIdentity {
  readonly kind: "STOP";
  readonly qty: bigint;
  readonly stopPrice: bigint;
  readonly prio: number;
  active: boolean;
}

type TrackedOrder = RestingOrder | PendingStopOrder;

interface IncomingOrder extends OrderIdentity {
  readonly orderType: OrderType;
  readonly displayQty: bigint;
  rem: bigint;
}

interface PlaceCommand extends OrderIdentity {
  readonly orderType: OrderType;
  readonly qty: bigint;
  readonly extra: bigint;
}

interface MatchBounds {
  traded: boolean;
  minPx: bigint;
  maxPx: bigint;
  cancelledByStp: boolean;
}

interface SymbolStats {
  tradeCount: number;
  totalVol: bigint;
  totalNotional: bigint;
  lastTradePrice: bigint | null;
  openCount: number;
  stopCount: number;
}

interface FokLevelOutcome {
  readonly filled: bigint;
  readonly stoppedByStp: boolean;
}

interface MatchStepContext {
  readonly book: SymbolBook;
  readonly oppSide: BookSide;
  readonly level: PriceLevel;
  readonly resting: RestingOrder;
  readonly incoming: IncomingOrder;
  readonly bounds: MatchBounds;
}

/**
 * Generic binary heap ordered by a caller-supplied comparator.
 */
class BinaryHeap<T> {
  private readonly items: T[] = [];
  private readonly compare: (a: T, b: T) => number;

  constructor(compare: (a: T, b: T) => number) {
    this.compare = compare;
  }

  /**
   * Return the top element without removing it, or undefined when empty.
   */
  peek(): T | undefined {
    return this.items[0];
  }

  /**
   * Insert a value and restore the heap invariant.
   */
  push(value: T): void {
    this.items.push(value);
    this.siftUp(this.items.length - 1);
  }

  /**
   * Remove and return the top element, or undefined when empty.
   */
  pop(): T | undefined {
    const count = this.items.length;
    if (count === 0) {
      return undefined;
    }
    const top = this.items[0];
    const last = this.items.pop();
    if (count > 1 && last !== undefined) {
      this.items[0] = last;
      this.siftDown(0);
    }
    return top;
  }

  private siftUp(index: number): void {
    let idx = index;
    while (idx > 0) {
      const parent = (idx - 1) >> 1;
      if (this.compare(this.items[idx], this.items[parent]) >= 0) {
        break;
      }
      [this.items[idx], this.items[parent]] = [this.items[parent], this.items[idx]];
      idx = parent;
    }
  }

  private siftDown(index: number): void {
    let idx = index;
    const len = this.items.length;
    while (idx * 2 + 1 < len) {
      const left = idx * 2 + 1;
      const right = left + 1;
      let best = this.compare(this.items[left], this.items[idx]) < 0 ? left : idx;
      if (right < len && this.compare(this.items[right], this.items[best]) < 0) {
        best = right;
      }
      if (best === idx) {
        break;
      }
      [this.items[idx], this.items[best]] = [this.items[best], this.items[idx]];
      idx = best;
    }
  }
}

/**
 * FIFO price level tracking visible and hidden resting quantities.
 */
class PriceLevel {
  readonly price: bigint;
  private queue: RestingOrder[] = [];
  private head = 0;
  totalVisibleQty = 0n;
  totalQty = 0n;
  activeCount = 0;

  constructor(price: bigint) {
    this.price = price;
  }

  /**
   * Append a resting order to the back of this price level.
   */
  enqueue(order: RestingOrder): void {
    this.queue.push(order);
    this.totalVisibleQty += order.visibleQty;
    this.totalQty += order.visibleQty + order.hiddenQty;
    this.activeCount += 1;
  }

  /**
   * Return the front active order, skipping lazily deleted entries.
   */
  peekFront(): RestingOrder | undefined {
    while (this.head < this.queue.length && !this.queue[this.head].active) {
      this.head += 1;
    }
    if (this.head > 64 && this.head * 2 >= this.queue.length) {
      this.queue = this.queue.slice(this.head);
      this.head = 0;
    }
    return this.queue[this.head];
  }

  /**
   * Rotate a replenished iceberg order from the front to the back of this level.
   */
  rotateFrontIceberg(order: RestingOrder, replenishQty: bigint): void {
    this.head += 1;
    this.queue.push(order);
    this.totalVisibleQty += replenishQty;
  }

  /**
   * Adjust aggregate visible and total quantities for a partial fill or in-place modify.
   */
  adjustQuantities(visDelta: bigint, totalDelta: bigint): void {
    this.totalVisibleQty += visDelta;
    this.totalQty += totalDelta;
  }

  /**
   * Remove an order's remaining quantity and decrement active count.
   */
  removeOrder(order: RestingOrder): void {
    this.totalVisibleQty -= order.visibleQty;
    this.totalQty -= order.visibleQty + order.hiddenQty;
    this.activeCount -= 1;
  }

  /**
   * Evaluate how much quantity a FOK order can match at this level without mutating state.
   */
  evaluateFok(account: string, stp: StpMode, needed: bigint): FokLevelOutcome {
    if (stp === "NONE") {
      return { filled: this.totalQty, stoppedByStp: false };
    }
    let acc = 0n;
    const isCancelNewest = stp === "CANCEL_NEWEST";
    for (let i = this.head; i < this.queue.length && acc < needed; i += 1) {
      const ord = this.queue[i];
      if (!ord.active) {
        continue;
      }
      if (ord.account === account) {
        if (isCancelNewest) {
          return { filled: acc, stoppedByStp: true };
        }
        continue;
      }
      acc += isCancelNewest ? ord.visibleQty : ord.visibleQty + ord.hiddenQty;
    }
    return { filled: isCancelNewest && acc < needed ? this.totalQty : acc, stoppedByStp: false };
  }
}

/**
 * Compare two prices for bid (descending) or ask (ascending) heap ordering.
 */
function compareBookPrice(isBid: boolean, a: bigint, b: bigint): number {
  if (a === b) {
    return 0;
  }
  return isBid === (a > b) ? -1 : 1;
}

/**
 * One side (BIDS or ASKS) of a symbol's limit order book.
 */
class BookSide {
  readonly isBid: boolean;
  private readonly levels = new Map<bigint, PriceLevel>();
  private readonly priceHeap: BinaryHeap<bigint>;

  constructor(isBid: boolean) {
    this.isBid = isBid;
    this.priceHeap = new BinaryHeap<bigint>(
      (a: bigint, b: bigint): number => compareBookPrice(isBid, a, b),
    );
  }

  /**
   * Insert a resting order at its price level.
   */
  addOrder(order: RestingOrder): void {
    let level = this.levels.get(order.price);
    if (level === undefined) {
      level = new PriceLevel(order.price);
      this.levels.set(order.price, level);
      this.priceHeap.push(order.price);
    }
    level.enqueue(order);
  }

  /**
   * Look up an existing price level without creating one.
   */
  getLevel(price: bigint): PriceLevel | undefined {
    return this.levels.get(price);
  }

  /**
   * Delete a price level from the active map if it has no remaining active orders.
   */
  pruneIfEmpty(price: bigint): void {
    const level = this.levels.get(price);
    if (level !== undefined && level.activeCount === 0) {
      this.levels.delete(price);
    }
  }

  /**
   * Return the best non-empty price level, purging stale heap entries.
   */
  bestLevel(): PriceLevel | undefined {
    while (true) {
      const price = this.priceHeap.peek();
      if (price === undefined) {
        return undefined;
      }
      const level = this.levels.get(price);
      if (level !== undefined && level.activeCount > 0) {
        return level;
      }
      this.priceHeap.pop();
    }
  }

  /**
   * Collect up to depth best price levels without mutating logical book state.
   */
  topLevels(depth: number): PriceLevel[] {
    if (depth <= 0) {
      return [];
    }
    const result: PriceLevel[] = [];
    this.forEachBestLevel((level: PriceLevel): boolean => {
      result.push(level);
      return result.length < depth;
    });
    return result;
  }

  /**
   * Non-destructively simulate whether an incoming FOK order can fill completely.
   */
  canFillFok(incoming: IncomingOrder): boolean {
    let remaining = incoming.rem;
    this.forEachBestLevel((level: PriceLevel): boolean => {
      const crosses = this.isBid ? level.price >= incoming.price : level.price <= incoming.price;
      if (!crosses) {
        return false;
      }
      const outcome = level.evaluateFok(incoming.account, incoming.stp, remaining);
      remaining -= outcome.filled;
      return remaining > 0n && !outcome.stoppedByStp;
    });
    return remaining <= 0n;
  }

  private forEachBestLevel(visit: (level: PriceLevel) => boolean): void {
    const popped = new Set<bigint>();
    while (true) {
      const price = this.priceHeap.pop();
      if (price === undefined) {
        break;
      }
      if (popped.has(price)) {
        continue;
      }
      const level = this.levels.get(price);
      if (level === undefined || level.activeCount === 0) {
        continue;
      }
      popped.add(price);
      if (!visit(level)) {
        break;
      }
    }
    for (const price of popped) {
      this.priceHeap.push(price);
    }
  }
}

/**
 * Per-account pre-trade open-notional risk ledger.
 */
class RiskLedger {
  private readonly limits = new Map<string, bigint>();
  private readonly openNotionals = new Map<string, bigint>();

  /**
   * Configure or update the maximum open notional allowed for an account.
   */
  setLimit(account: string, maxNotional: bigint): void {
    this.limits.set(account, maxNotional);
  }

  /**
   * Check whether applying deltaNotional would exceed the account's configured cap.
   */
  wouldExceed(account: string, deltaNotional: bigint): boolean {
    const limit = this.limits.get(account);
    if (limit === undefined) {
      return false;
    }
    const current = this.openNotionals.get(account) ?? 0n;
    return current + deltaNotional > limit;
  }

  /**
   * Adjust an account's tracked open notional by deltaNotional.
   */
  adjustOpen(account: string, deltaNotional: bigint): void {
    const current = this.openNotionals.get(account) ?? 0n;
    this.openNotionals.set(account, current + deltaNotional);
  }
}

/**
 * Compare two pending stops for buy (min stopPrice) or sell (max stopPrice) heaps.
 */
function compareStopOrder(isBuy: boolean, a: PendingStopOrder, b: PendingStopOrder): number {
  if (a.stopPrice !== b.stopPrice) {
    return isBuy === (a.stopPrice < b.stopPrice) ? -1 : 1;
  }
  return a.prio - b.prio;
}

/**
 * Per-symbol state combining bids, asks, pending stops, and trade statistics.
 */
class SymbolBook {
  readonly symbol: string;
  readonly bids: BookSide;
  readonly asks: BookSide;
  readonly stats: SymbolStats;
  private readonly buyStops: BinaryHeap<PendingStopOrder>;
  private readonly sellStops: BinaryHeap<PendingStopOrder>;

  constructor(symbol: string) {
    this.symbol = symbol;
    this.bids = new BookSide(true);
    this.asks = new BookSide(false);
    this.stats = {
      tradeCount: 0,
      totalVol: 0n,
      totalNotional: 0n,
      lastTradePrice: null,
      openCount: 0,
      stopCount: 0,
    };
    this.buyStops = new BinaryHeap<PendingStopOrder>(
      (a: PendingStopOrder, b: PendingStopOrder): number => compareStopOrder(true, a, b),
    );
    this.sellStops = new BinaryHeap<PendingStopOrder>(
      (a: PendingStopOrder, b: PendingStopOrder): number => compareStopOrder(false, a, b),
    );
  }

  /**
   * Return the book side matching the given order side.
   */
  sideFor(side: Side): BookSide {
    return side === "BUY" ? this.bids : this.asks;
  }

  /**
   * Return the book side opposite to the given order side.
   */
  oppositeSide(side: Side): BookSide {
    return side === "BUY" ? this.asks : this.bids;
  }

  /**
   * Remove an active resting order from its price level and decrement openCount.
   */
  detachRestingOrder(order: RestingOrder): void {
    order.active = false;
    const side = this.sideFor(order.side);
    const level = side.getLevel(order.price);
    if (level !== undefined) {
      level.removeOrder(order);
      side.pruneIfEmpty(order.price);
    }
    this.stats.openCount -= 1;
  }

  /**
   * Register a pending STOP_LIMIT order on the appropriate stop heap.
   */
  addPendingStop(stop: PendingStopOrder): void {
    if (stop.side === "BUY") {
      this.buyStops.push(stop);
    } else {
      this.sellStops.push(stop);
    }
    this.stats.stopCount += 1;
  }

  /**
   * Extract all pending stops triggered by [minPx, maxPx], sorted by submission prio.
   */
  extractTriggeredStops(minPx: bigint, maxPx: bigint): PendingStopOrder[] {
    const triggered: PendingStopOrder[] = [];
    this.drainStopHeap(this.buyStops, (s: PendingStopOrder): boolean => s.stopPrice <= maxPx, triggered);
    this.drainStopHeap(this.sellStops, (s: PendingStopOrder): boolean => s.stopPrice >= minPx, triggered);
    triggered.sort((a: PendingStopOrder, b: PendingStopOrder): number => a.prio - b.prio);
    return triggered;
  }

  /**
   * Update cumulative trade statistics after a fill.
   */
  recordTrade(execPrice: bigint, fillQty: bigint): void {
    this.stats.tradeCount += 1;
    this.stats.totalVol += fillQty;
    this.stats.totalNotional += fillQty * execPrice;
    this.stats.lastTradePrice = execPrice;
  }

  /**
   * Format the L2 BOOK query response for this symbol.
   */
  formatBook(depth: number): string {
    const fmt = (levels: PriceLevel[]): string => (
      levels.length > 0
        ? levels.map((lvl: PriceLevel): string => `${lvl.price}:${lvl.totalVisibleQty}`).join(",")
        : "NONE"
    );
    return `BOOK ${this.symbol} BIDS ${fmt(this.bids.topLevels(depth))} ASKS ${fmt(this.asks.topLevels(depth))}`;
  }

  /**
   * Format the STATS query response for this symbol.
   */
  formatStats(): string {
    const st = this.stats;
    const lastStr = st.lastTradePrice === null ? "NONE" : st.lastTradePrice.toString();
    return `STATS ${this.symbol} TRADES ${st.tradeCount} VOL ${st.totalVol} NOTIONAL ${st.totalNotional} LAST ${lastStr} OPEN ${st.openCount} STOPS ${st.stopCount}`;
  }

  private drainStopHeap(
    heap: BinaryHeap<PendingStopOrder>,
    triggers: (stop: PendingStopOrder) => boolean,
    out: PendingStopOrder[],
  ): void {
    while (true) {
      const top = heap.peek();
      if (top === undefined) {
        break;
      }
      if (!top.active) {
        heap.pop();
        continue;
      }
      if (!triggers(top)) {
        break;
      }
      heap.pop();
      top.active = false;
      this.stats.stopCount -= 1;
      out.push(top);
    }
  }
}

interface ClearingState {
  readonly risk: RiskLedger;
  readonly orders: Map<bigint, TrackedOrder>;
  readonly out: string[];
  tradeSeq: number;
  prioSeq: number;
}

/**
 * Price-time priority matcher, STP handler, iceberg replenisher, and BFS stop cascade executor.
 */
class MatchingEngine {
  private readonly state: ClearingState;

  constructor(state: ClearingState) {
    this.state = state;
  }

  /**
   * Match an incoming order and trigger any resulting STOP_LIMIT cascade.
   */
  matchAndCascade(book: SymbolBook, incoming: IncomingOrder): void {
    const bounds = this.executeSingleMatch(book, incoming);
    if (bounds.traded) {
      this.runStopCascade(book, bounds.minPx, bounds.maxPx);
    }
  }

  private executeSingleMatch(book: SymbolBook, incoming: IncomingOrder): MatchBounds {
    this.state.prioSeq += 1;
    const incomingPrio = this.state.prioSeq;
    const bounds: MatchBounds = { traded: false, minPx: 0n, maxPx: 0n, cancelledByStp: false };
    const oppSide = book.oppositeSide(incoming.side);
    while (incoming.rem > 0n) {
      const level = oppSide.bestLevel();
      if (level === undefined || !this.doesPriceCross(incoming, level.price)) {
        break;
      }
      const resting = level.peekFront();
      if (resting === undefined) {
        oppSide.pruneIfEmpty(level.price);
        continue;
      }
      const ctx: MatchStepContext = { book, oppSide, level, resting, incoming, bounds };
      if (this.processMatchStep(ctx)) {
        break;
      }
    }
    if (incoming.rem > 0n && !bounds.cancelledByStp) {
      this.handleRemainder(book, incoming, incomingPrio);
    }
    return bounds;
  }

  private processMatchStep(ctx: MatchStepContext): boolean {
    if (ctx.incoming.account === ctx.resting.account && ctx.incoming.stp !== "NONE") {
      return this.applyStp(ctx);
    }
    this.executeFill(ctx);
    return false;
  }

  private doesPriceCross(incoming: IncomingOrder, restingPrice: bigint): boolean {
    if (incoming.orderType === "MARKET") {
      return true;
    }
    return incoming.side === "BUY" ? restingPrice <= incoming.price : restingPrice >= incoming.price;
  }

  private applyStp(ctx: MatchStepContext): boolean {
    if (ctx.incoming.stp === "CANCEL_NEWEST") {
      this.state.out.push(`CANCELLED ${ctx.incoming.orderId} STP`);
      ctx.incoming.rem = 0n;
      ctx.bounds.cancelledByStp = true;
      return true;
    }
    const resting = ctx.resting;
    const totalRem = resting.visibleQty + resting.hiddenQty;
    this.state.orders.delete(resting.orderId);
    ctx.book.detachRestingOrder(resting);
    this.state.risk.adjustOpen(resting.account, -(totalRem * resting.price));
    this.state.out.push(`CANCELLED ${resting.orderId} STP`);
    return false;
  }

  private executeFill(ctx: MatchStepContext): void {
    const { book, level, resting, incoming, bounds } = ctx;
    const fillQty = incoming.rem < resting.visibleQty ? incoming.rem : resting.visibleQty;
    const execPrice = resting.price;
    this.state.tradeSeq += 1;
    const buyId = incoming.side === "BUY" ? incoming.orderId : resting.orderId;
    const sellId = incoming.side === "SELL" ? incoming.orderId : resting.orderId;
    this.state.out.push(`TRADE ${this.state.tradeSeq} ${book.symbol} ${buyId} ${sellId} ${execPrice} ${fillQty}`);
    book.recordTrade(execPrice, fillQty);
    this.updateBounds(bounds, execPrice);
    incoming.rem -= fillQty;
    resting.visibleQty -= fillQty;
    level.adjustQuantities(-fillQty, -fillQty);
    this.state.risk.adjustOpen(resting.account, -(fillQty * resting.price));
    if (resting.visibleQty === 0n) {
      this.resolveDepletedResting(ctx);
    }
  }

  private updateBounds(bounds: MatchBounds, execPrice: bigint): void {
    if (!bounds.traded) {
      bounds.traded = true;
      bounds.minPx = execPrice;
      bounds.maxPx = execPrice;
      return;
    }
    if (execPrice < bounds.minPx) {
      bounds.minPx = execPrice;
    }
    if (execPrice > bounds.maxPx) {
      bounds.maxPx = execPrice;
    }
  }

  private resolveDepletedResting(ctx: MatchStepContext): void {
    const { book, oppSide, level, resting } = ctx;
    if (resting.hiddenQty > 0n) {
      const replenish = resting.displayQty < resting.hiddenQty ? resting.displayQty : resting.hiddenQty;
      resting.visibleQty = replenish;
      resting.hiddenQty -= replenish;
      this.state.prioSeq += 1;
      resting.prio = this.state.prioSeq;
      level.rotateFrontIceberg(resting, replenish);
      return;
    }
    resting.active = false;
    this.state.orders.delete(resting.orderId);
    level.activeCount -= 1;
    oppSide.pruneIfEmpty(level.price);
    book.stats.openCount -= 1;
  }

  private handleRemainder(book: SymbolBook, incoming: IncomingOrder, prio: number): void {
    if (incoming.orderType === "IOC") {
      this.state.out.push(`CANCELLED ${incoming.orderId} IOC`);
      return;
    }
    if (incoming.orderType === "MARKET") {
      this.state.out.push(`CANCELLED ${incoming.orderId} MARKET_UNFILLED`);
      return;
    }
    const isIceberg = incoming.orderType === "ICEBERG";
    const visQty = isIceberg && incoming.displayQty < incoming.rem ? incoming.displayQty : incoming.rem;
    const resting: RestingOrder = {
      ...incoming,
      kind: "RESTING",
      orderType: isIceberg ? "ICEBERG" : "LIMIT",
      visibleQty: visQty,
      hiddenQty: incoming.rem - visQty,
      prio,
      active: true,
    };
    book.sideFor(resting.side).addOrder(resting);
    this.state.orders.set(resting.orderId, resting);
    book.stats.openCount += 1;
    this.state.risk.adjustOpen(resting.account, incoming.rem * resting.price);
  }

  private runStopCascade(book: SymbolBook, initialMinPx: bigint, initialMaxPx: bigint): void {
    const queue = book.extractTriggeredStops(initialMinPx, initialMaxPx);
    let head = 0;
    while (head < queue.length) {
      const stop = queue[head];
      head += 1;
      this.state.orders.delete(stop.orderId);
      this.state.out.push(`TRIGGERED ${stop.orderId}`);
      this.state.risk.adjustOpen(stop.account, -(stop.qty * stop.price));
      const incoming = buildIncomingOrder(stop, "LIMIT", stop.qty, 0n);
      const bounds = this.executeSingleMatch(book, incoming);
      if (bounds.traded) {
        const nextStops = book.extractTriggeredStops(bounds.minPx, bounds.maxPx);
        for (const nextStop of nextStops) {
          queue.push(nextStop);
        }
      }
    }
  }
}

/**
 * Construct an IncomingOrder from an OrderIdentity and execution parameters.
 */
function buildIncomingOrder(
  base: OrderIdentity,
  orderType: OrderType,
  qty: bigint,
  displayQty: bigint,
): IncomingOrder {
  return {
    ...base,
    orderType,
    displayQty,
    rem: qty,
  };
}

/**
 * Parse a PLACE command token array into a structured PlaceCommand.
 */
function parsePlaceCommand(tokens: readonly string[]): PlaceCommand {
  return {
    orderId: BigInt(tokens[1]),
    account: tokens[2],
    symbol: tokens[3],
    side: tokens[4] as Side,
    orderType: tokens[5] as OrderType,
    price: BigInt(tokens[6]),
    qty: BigInt(tokens[7]),
    extra: BigInt(tokens[8]),
    stp: tokens[9] as StpMode,
  };
}

/**
 * Parse a BOOK depth token into a safe non-negative level count.
 */
function parseDepth(raw: string): number {
  const depthBig = BigInt(raw);
  if (depthBig <= 0n) {
    return 0;
  }
  return depthBig > 1_000_000n ? 1_000_000 : Number(depthBig);
}

/**
 * Multi-symbol command router and clearing engine facade.
 */
class OrderBookEngine {
  private readonly books = new Map<string, SymbolBook>();
  private readonly state: ClearingState;
  private readonly matcher: MatchingEngine;
  private readonly handlers: Record<string, (tokens: readonly string[]) => void>;

  constructor() {
    this.state = {
      risk: new RiskLedger(),
      orders: new Map<bigint, TrackedOrder>(),
      out: [],
      tradeSeq: 0,
      prioSeq: 0,
    };
    this.matcher = new MatchingEngine(this.state);
    this.handlers = {
      PLACE: (t: readonly string[]): void => this.handlePlace(parsePlaceCommand(t)),
      CANCEL: (t: readonly string[]): void => this.handleCancel(BigInt(t[1])),
      MODIFY: (t: readonly string[]): void => this.handleModify(BigInt(t[1]), BigInt(t[2]), BigInt(t[3])),
      RISK: (t: readonly string[]): void => this.state.risk.setLimit(t[1], BigInt(t[2])),
      BOOK: (t: readonly string[]): void => this.handleBook(t[1], parseDepth(t[2])),
      STATS: (t: readonly string[]): void => this.handleStats(t[1]),
    };
  }

  /**
   * Process a single command line. Returns false when END is encountered.
   */
  processLine(line: string): boolean {
    const trimmed = line.trim();
    if (trimmed.length === 0) {
      return true;
    }
    const tokens = trimmed.split(/\s+/);
    const cmd = tokens[0];
    if (cmd === "END") {
      return false;
    }
    const handler = this.handlers[cmd];
    if (handler !== undefined) {
      handler(tokens);
    }
    return true;
  }

  /**
   * Return all emitted output lines joined with newlines.
   */
  flushOutput(): string {
    return this.state.out.length === 0 ? "" : `${this.state.out.join("\n")}\n`;
  }

  private getOrCreateBook(symbol: string): SymbolBook {
    let book = this.books.get(symbol);
    if (book === undefined) {
      book = new SymbolBook(symbol);
      this.books.set(symbol, book);
    }
    return book;
  }

  private handleBook(symbol: string, depth: number): void {
    const book = this.books.get(symbol);
    this.state.out.push(book === undefined ? `BOOK ${symbol} BIDS NONE ASKS NONE` : book.formatBook(depth));
  }

  private handleStats(symbol: string): void {
    const book = this.books.get(symbol);
    this.state.out.push(
      book === undefined
        ? `STATS ${symbol} TRADES 0 VOL 0 NOTIONAL 0 LAST NONE OPEN 0 STOPS 0`
        : book.formatStats(),
    );
  }

  private handlePlace(cmd: PlaceCommand): void {
    const needsRisk = cmd.orderType === "LIMIT" || cmd.orderType === "ICEBERG" || cmd.orderType === "STOP_LIMIT";
    if (needsRisk && this.state.risk.wouldExceed(cmd.account, cmd.qty * cmd.price)) {
      this.state.out.push(`REJECTED ${cmd.orderId} RISK_LIMIT`);
      return;
    }
    const book = this.getOrCreateBook(cmd.symbol);
    if (cmd.orderType === "STOP_LIMIT") {
      this.submitStopOrder(book, cmd);
      return;
    }
    const displayQty = cmd.orderType === "ICEBERG" ? cmd.extra : 0n;
    const incoming = buildIncomingOrder(cmd, cmd.orderType, cmd.qty, displayQty);
    if (cmd.orderType === "FOK" && !book.oppositeSide(cmd.side).canFillFok(incoming)) {
      this.state.out.push(`REJECTED ${cmd.orderId} FOK_UNFILLABLE`);
      return;
    }
    this.matcher.matchAndCascade(book, incoming);
  }

  private submitStopOrder(book: SymbolBook, cmd: PlaceCommand): void {
    this.state.prioSeq += 1;
    const stop: PendingStopOrder = {
      ...cmd,
      kind: "STOP",
      stopPrice: cmd.extra,
      prio: this.state.prioSeq,
      active: true,
    };
    book.addPendingStop(stop);
    this.state.orders.set(stop.orderId, stop);
    this.state.risk.adjustOpen(stop.account, stop.qty * stop.price);
  }

  private handleCancel(orderId: bigint): void {
    const tracked = this.state.orders.get(orderId);
    if (tracked === undefined) {
      this.state.out.push(`ERR ${orderId} NOT_FOUND`);
      return;
    }
    this.state.orders.delete(orderId);
    const book = this.getOrCreateBook(tracked.symbol);
    if (tracked.kind === "STOP") {
      tracked.active = false;
      book.stats.stopCount -= 1;
      this.state.risk.adjustOpen(tracked.account, -(tracked.qty * tracked.price));
    } else {
      const totalRem = tracked.visibleQty + tracked.hiddenQty;
      book.detachRestingOrder(tracked);
      this.state.risk.adjustOpen(tracked.account, -(totalRem * tracked.price));
    }
    this.state.out.push(`CANCELLED ${orderId} USER`);
  }

  private handleModify(orderId: bigint, newPrice: bigint, newQty: bigint): void {
    const tracked = this.state.orders.get(orderId);
    if (tracked === undefined || tracked.kind !== "RESTING") {
      this.state.out.push(`ERR ${orderId} NOT_MODIFIABLE`);
      return;
    }
    const oldTotal = tracked.visibleQty + tracked.hiddenQty;
    const oldNotional = oldTotal * tracked.price;
    const newNotional = newQty * newPrice;
    if (this.state.risk.wouldExceed(tracked.account, newNotional - oldNotional)) {
      this.state.out.push(`REJECTED ${orderId} RISK_LIMIT`);
      return;
    }
    this.state.out.push(`MODIFIED ${orderId}`);
    this.state.risk.adjustOpen(tracked.account, -oldNotional);
    const book = this.getOrCreateBook(tracked.symbol);
    if (newPrice === tracked.price && newQty <= oldTotal) {
      this.modifyInPlace(book, tracked, oldTotal, newQty);
      this.state.risk.adjustOpen(tracked.account, newNotional);
      return;
    }
    this.state.orders.delete(tracked.orderId);
    book.detachRestingOrder(tracked);
    const incoming = buildIncomingOrder({ ...tracked, price: newPrice }, tracked.orderType, newQty, tracked.displayQty);
    this.matcher.matchAndCascade(book, incoming);
  }

  private modifyInPlace(book: SymbolBook, order: RestingOrder, oldTotal: bigint, newQty: bigint): void {
    const newVis = order.orderType === "LIMIT"
      ? newQty
      : (order.visibleQty < newQty ? order.visibleQty : newQty);
    const level = book.sideFor(order.side).getLevel(order.price);
    if (level !== undefined) {
      level.adjustQuantities(newVis - order.visibleQty, newQty - oldTotal);
    }
    order.visibleQty = newVis;
    order.hiddenQty = newQty - newVis;
  }
}

/**
 * Entrypoint reading commands from stdin and writing clearing output to stdout.
 */
function main(): void {
  const input = readFileSync(0, "utf8");
  const engine = new OrderBookEngine();
  const lines = input.split(/\r?\n/);
  for (let i = 0; i < lines.length; i += 1) {
    if (!engine.processLine(lines[i])) {
      break;
    }
  }
  const output = engine.flushOutput();
  if (output.length > 0) {
    process.stdout.write(output);
  }
}

main();
```
