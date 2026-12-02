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
