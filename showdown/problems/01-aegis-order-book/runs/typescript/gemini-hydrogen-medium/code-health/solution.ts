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
