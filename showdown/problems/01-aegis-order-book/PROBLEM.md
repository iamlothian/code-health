# Problem 01: Aegis Limit Order Book & Continuous Clearing Engine

## Overview

Implement a deterministic, multi-symbol **Limit Order Book and Risk-Checked Matching Engine** that reads commands from standard input (`stdin`) and writes exact event and query outputs to standard output (`stdout`).

All numeric values (`order_id`, `price`, `qty`, `extra`, `max_notional`, `depth`, `trade_seq`, volumes, notionals) are **64-bit signed/unsigned integers** (use exact integer arithmetic — no floating-point numbers). Use **only your language's standard library** in a **single source file**.

---

## Input Format

- Read commands line by line from `stdin` until `END` or EOF.
- Ignore blank or whitespace-only lines.
- Tokens on each line are separated by ASCII whitespace.
- Identifiers (`account`, `symbol`) are uppercase/alphanumeric strings without spaces (`1` to `16` chars).
- `order_id` is a positive integer unique across all accepted/attempted orders in a run.

---

## Global Sequences

1. **`trade_seq`:** A global 1-based monotonic integer counter (`1, 2, 3, ...`) incremented on every `TRADE` executed across all symbols.
2. **`prio` (time-priority sequence):** A global 1-based monotonic integer counter (`1, 2, 3, ...`) used for strict FIFO ordering at each price level and stop activation tie-breaking. A new `prio` is assigned whenever:
   - An order is accepted by `PLACE` (either resting immediately or stored as a pending `STOP_LIMIT`, or even if it fills immediately).
   - A resting `ICEBERG` order replenishes its visible slice from its hidden reserve.
   - A pending `STOP_LIMIT` order triggers and enters matching.
   - An existing resting order undergoes a priority-resetting `MODIFY`.

---

## Pre-Trade Risk Accounting

Each `<account>` has an optional `max_notional` exposure limit (initially unlimited until configured by `RISK`).

- **`open_notional(account)`** is the sum of `(remaining_total_qty * limit_price)` across:
  - all **active resting** `LIMIT` and `ICEBERG` orders owned by `<account>` (including hidden iceberg reserve), AND
  - all **pending (untriggered)** `STOP_LIMIT` orders owned by `<account>`.
- **`RISK <account> <max_notional>`**
  - Sets (or updates) `<account>`'s open-notional cap to `<max_notional>` ($\ge 0$).
  - Produces **no output**.
  - Never retroactively cancels existing orders; it governs subsequent `PLACE` and `MODIFY` commands only.
- **Pre-trade `PLACE` check (for `LIMIT`, `ICEBERG`, and `STOP_LIMIT` only):**
  - If `<account>` has a configured `max_notional` and:
    $$\text{open\_notional}(\text{account}) + \text{qty} \times \text{price} > \text{max\_notional}$$
    immediately emit:
    `REJECTED <order_id> RISK_LIMIT`
    with **zero state changes** (do not advance `prio`).
  - `MARKET`, `IOC`, and `FOK` orders never rest on the book and are **exempt** from open-notional cap checks.
  - Note: For `LIMIT` and `ICEBERG`, the pre-trade check uses the incoming order's full `qty * price`. If the order is accepted and immediately matches part or all of its quantity on entry, only its resting remainder (if any) contributes to `open_notional(account)` once the `PLACE` step finishes.
- Whenever any resting order or pending `STOP_LIMIT` order fills (partially or fully), is cancelled by `CANCEL`, or is cancelled by Self-Trade Prevention (`CANCEL_OLDEST`), its removed quantity `removed_qty * order.limit_price` is immediately released from `open_notional(account)`.

---

## Commands & Exact Semantics

### 1. `RISK <account> <max_notional>`
Sets `<account>`'s open-notional limit as specified above. Emits nothing.

---

### 2. `PLACE <order_id> <account> <symbol> <side> <type> <price> <qty> <extra> <stp>`

Parameters:
- `<order_id>`: positive integer
- `<account>`: string
- `<symbol>`: string
- `<side>`: `BUY` | `SELL`
- `<type>`: `LIMIT` | `MARKET` | `IOC` | `FOK` | `ICEBERG` | `STOP_LIMIT`
- `<price>`: integer ($\ge 1$ for all types except `MARKET`, where `<price>` is `0`)
- `<qty>`: integer ($\ge 1$)
- `<extra>`:
  - `0` for `LIMIT`, `MARKET`, `IOC`, `FOK`
  - `<display_qty>` ($1 \le \text{display\_qty} \le \text{qty}$) for `ICEBERG`
  - `<stop_price>` ($\ge 1$) for `STOP_LIMIT`
- `<stp>` (Self-Trade Prevention mode): `NONE` | `CANCEL_NEWEST` | `CANCEL_OLDEST`

#### Step A: Risk Check
Perform the pre-trade risk check for `LIMIT`, `ICEBERG`, and `STOP_LIMIT`. If rejected, emit `REJECTED <order_id> RISK_LIMIT` and stop.

#### Step B: `STOP_LIMIT` Submission
If `<type>` is `STOP_LIMIT`:
- Assign a fresh `prio`, store it in `<symbol>`'s pending stops (with `qty * price` added to `open_notional(account)`), emit nothing, and finish this command.

#### Step C: `FOK` Atomicity Check
If `<type>` is `FOK`:
- Before mutating **any** state (`trade_seq`, `prio`, resting orders, `open_notional`, stats, or `CANCEL_OLDEST` cancellations), simulate matching the incoming `FOK` order against `<symbol>`'s opposite side according to the exact price-time, iceberg replenishment, and STP rules below.
- If the simulation fills the entire `<qty>`, proceed to execute the matching mutably.
- Otherwise, make **zero state changes** and emit:
  `REJECTED <order_id> FOK_UNFILLABLE`

#### Step D: Price-Time Priority Matching
For `LIMIT`, `MARKET`, `IOC`, `FOK`, and `ICEBERG`:
- Assign a fresh `prio` to the incoming order (only resting orders retain `prio` on the book).
- While `incoming.rem > 0` and a best opposite resting order exists on `<symbol>`:
  - For `BUY`: best resting `SELL` has minimal `(sell.price, sell.prio)`. Price crosses iff `type == MARKET` or `sell.price <= incoming.price`.
  - For `SELL`: best resting `BUY` has maximal `buy.price`, tie-broken by minimal `buy.prio`. Price crosses iff `type == MARKET` or `buy.price >= incoming.price`.
  - If the best opposite order does not cross the price, stop matching.
  - **Self-Trade Prevention (`STP`):** If `incoming.account == resting.account` and `stp != NONE`:
    - `CANCEL_NEWEST`: Emit `CANCELLED <incoming_id> STP`, discard all remaining `incoming.rem` (do not rest), and stop matching.
    - `CANCEL_OLDEST`: Remove the resting order completely (including any hidden iceberg reserve, releasing its full remaining notional from `open_notional`), emit `CANCELLED <resting_id> STP`, and continue the matching loop.
  - **Fill Execution:**
    - `fill_qty = min(incoming.rem, resting.visible_qty)` (for non-iceberg resting orders, `visible_qty == remaining_qty`).
    - `exec_price = resting.price` (always maker price).
    - Increment `trade_seq`.
    - Emit:
      `TRADE <trade_seq> <symbol> <buy_order_id> <sell_order_id> <exec_price> <fill_qty>`
    - Update symbol stats: `trade_count += 1`, `total_vol += fill_qty`, `total_notional += fill_qty * exec_price`, `last_trade_price = exec_price`.
    - Record `exec_price` in this matching step's executed trade price set (`min_trade_price`, `max_trade_price`).
    - Reduce `incoming.rem -= fill_qty`, `resting.visible_qty -= fill_qty`, and release `fill_qty * resting.limit_price` from `open_notional(resting.account)`.
    - **Resting `ICEBERG` Replenishment:**
      - If `resting.visible_qty == 0`:
        - If `resting.hidden_qty > 0`: replenish `resting.visible_qty = min(resting.display_qty, resting.hidden_qty)`, `resting.hidden_qty -= resting.visible_qty`, and assign `resting` a **fresh `prio`** (moving it to the back of its price level's FIFO queue).
        - Otherwise, remove `resting` completely from the book.

#### Step E: Post-Match Remainder Handling
If `incoming.rem > 0` and the order was **not** terminated by `CANCEL_NEWEST`:
- `LIMIT`: Rest remaining `incoming.rem` on `<symbol>`'s book with `visible_qty = incoming.rem`, `hidden_qty = 0`, adding `incoming.rem * incoming.price` to `open_notional(incoming.account)`.
- `ICEBERG`: Rest remaining `incoming.rem` with `visible_qty = min(display_qty, incoming.rem)`, `hidden_qty = incoming.rem - visible_qty`, adding `incoming.rem * incoming.price` to `open_notional(incoming.account)`.
- `IOC`: Emit `CANCELLED <order_id> IOC` (do not rest).
- `MARKET`: Emit `CANCELLED <order_id> MARKET_UNFILLED` (do not rest).

#### Step F: `STOP_LIMIT` Trigger Cascade (BFS)
If Step D executed **at least one trade** on `<symbol>`:
- Let `[min_px, max_px]` be the minimum and maximum trade execution prices from the just-completed matching step.
- Inspect all pending `STOP_LIMIT` orders on `<symbol>`:
  - A `BUY` stop triggers iff `stop.stop_price <= max_px`.
  - A `SELL` stop triggers iff `stop.stop_price >= min_px`.
- Collect all newly triggered stops for `<symbol>`, **sort them by ascending original submission `prio`**, remove them from pending stops, and push them onto a FIFO activation queue.
- While the activation queue is non-empty:
  1. Pop the front stop order `s`.
  2. Emit: `TRIGGERED <s.order_id>`
  3. Assign a fresh `prio` to `s` and execute `s` as a standard `LIMIT` order (Step D + Step E, preserving `s`'s original `<stp>` mode). Note that `s`'s `qty * price` is already counted in `open_notional(s.account)` from submission: release `filled_qty * s.price` for any immediate fills (and `rem * s.price` if terminated by `CANCEL_NEWEST`), leaving any resting remainder in `open_notional`.
  4. If `s`'s matching executed at least one trade, check `<symbol>`'s remaining pending stops against `s`'s `[min_px, max_px]`, sort newly triggered stops by ascending original submission `prio`, remove them from pending stops, and **append** them to the back of the FIFO activation queue (breadth-first order).

---

### 3. `CANCEL <order_id>`
- If `<order_id>` is currently an active resting order (`LIMIT`/`ICEBERG`) or a pending `STOP_LIMIT` order:
  - Remove it completely, release its remaining `total_qty * limit_price` from `open_notional(account)`, and emit:
    `CANCELLED <order_id> USER`
- Otherwise (never existed, rejected, already filled, or already cancelled):
  - Emit: `ERR <order_id> NOT_FOUND`

---

### 4. `MODIFY <order_id> <new_price> <new_qty>`
- Valid **only** when `<order_id>` is currently an active resting `LIMIT` or `ICEBERG` order (`new_price >= 1`, `new_qty >= 1`). Otherwise emit:
  `ERR <order_id> NOT_MODIFIABLE`
- **Risk check:** If `order.account` has a configured `max_notional` and:
  $$\text{open\_notional}(\text{account}) - \text{old\_total\_qty} \times \text{old\_price} + \text{new\_qty} \times \text{new\_price} > \text{max\_notional}$$
  emit `REJECTED <order_id> RISK_LIMIT` with **zero state changes**.
- Otherwise:
  - Emit `MODIFIED <order_id>`.
  - Update `open_notional(account)` by removing `old_total_qty * old_price`.
  - **Case 1 (Priority Preserved):** `new_price == old_price` AND `new_qty <= old_total_qty`:
    - Keep `order.prio` unchanged.
    - If `LIMIT`: `visible_qty = new_qty`.
    - If `ICEBERG`: shrink hidden reserve first, then visible slice if necessary:
      `visible_qty = min(old_visible_qty, new_qty)`, `hidden_qty = new_qty - visible_qty`.
    - Add `new_qty * new_price` to `open_notional(account)`.
  - **Case 2 (Priority Reset & Re-Match):** `new_price != old_price` OR `new_qty > old_total_qty`:
    - Remove order from its current resting book position, set `price = new_price`, `rem = new_qty`, assign a fresh `prio`, and run aggressive matching (Step D + Step E, preserving `LIMIT` or `ICEBERG` + original `display_qty` + original `stp`), followed by Step F (`STOP_LIMIT` trigger cascade) if any trades occurred.

---

### 5. `BOOK <symbol> <depth>`
- Emit the aggregated **visible** L2 book for `<symbol>` up to `<depth>` ($\ge 0$) price levels per side (excluding hidden iceberg reserves):
  - `BIDS`: sorted by price **descending**, formatted as `<price>:<total_visible_qty>` separated by `,`, or `NONE` if empty or `depth == 0`.
  - `ASKS`: sorted by price **ascending**, formatted as `<price>:<total_visible_qty>` separated by `,`, or `NONE` if empty or `depth == 0`.
- Output format:
  `BOOK <symbol> BIDS <bids_str> ASKS <asks_str>`

---

### 6. `STATS <symbol>`
- Emit cumulative statistics and current open counts for `<symbol>`:
  `STATS <symbol> TRADES <count> VOL <total_qty> NOTIONAL <total_notional> LAST <last_price_or_NONE> OPEN <resting_order_count> STOPS <pending_stop_count>`
  - `OPEN`: number of active resting `LIMIT`/`ICEBERG` orders currently on `<symbol>`'s book.
  - `STOPS`: number of pending (untriggered) `STOP_LIMIT` orders for `<symbol>`.
  - If zero trades have occurred on `<symbol>`, `LAST` is `NONE`.

---

## Constraints & Performance Target

- Up to **25,000** commands per input.
- Up to **100** distinct symbols and **1,000** accounts.
- `price`, `qty`, `extra` in $[0, 10^9]$; totals fit in signed 64-bit integers.
- An $O(N^2)$ linear scan over resting orders per match/book query will time out on stress tests. Use $O(N \log N)$ structures (e.g., heaps with lazy deletion + per-price-level queues/maps, or balanced trees).

---

## Sample Input

```text
RISK acc1 10000
PLACE 101 acc1 AAPL SELL LIMIT 100 30 0 NONE
PLACE 102 acc2 AAPL SELL ICEBERG 100 90 20 NONE
PLACE 103 acc1 AAPL BUY STOP_LIMIT 105 40 100 NONE
PLACE 104 acc3 AAPL BUY LIMIT 100 45 0 NONE
BOOK AAPL 5
PLACE 105 acc3 AAPL BUY FOK 100 40 0 NONE
MODIFY 102 100 25
PLACE 106 acc1 AAPL BUY LIMIT 101 100 0 NONE
CANCEL 102
STATS AAPL
END
```

## Sample Output

```text
TRADE 1 AAPL 104 101 100 30
TRADE 2 AAPL 104 102 100 15
TRIGGERED 103
TRADE 3 AAPL 103 102 100 5
TRADE 4 AAPL 103 102 100 20
TRADE 5 AAPL 103 102 100 15
BOOK AAPL BIDS NONE ASKS 100:5
REJECTED 105 FOK_UNFILLABLE
MODIFIED 102
REJECTED 106 RISK_LIMIT
CANCELLED 102 USER
STATS AAPL TRADES 5 VOL 85 NOTIONAL 8500 LAST 100 OPEN 0 STOPS 0
```
