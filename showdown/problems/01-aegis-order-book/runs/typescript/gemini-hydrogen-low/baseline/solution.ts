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
