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
