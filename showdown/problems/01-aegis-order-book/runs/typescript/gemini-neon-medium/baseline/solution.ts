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
