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
