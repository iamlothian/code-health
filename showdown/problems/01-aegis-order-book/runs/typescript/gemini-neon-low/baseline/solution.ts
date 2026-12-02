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
