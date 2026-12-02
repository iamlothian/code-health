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
