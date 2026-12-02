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
