# 01-aegis-order-book (Python) — Round 2 Code Health Showdown Report

> **Scope:** Unblinded Round 2 comparative evaluation of `baseline` vs. updated `code-health` (`--single-file` mode) across 3 models (`gemini-carbon-medium`, `gemini-hydrogen-medium`, `gemini-neon-medium`) on `01-aegis-order-book` (Python, 12 reference tests, single-file `solution.py` constraint, `seed=20261202`).  
> **Blinding Key (`blind_key.json`):**
> - `gemini-carbon-medium`: **Candidate Alpha** = `code-health`, **Candidate Beta** = `baseline`
> - `gemini-hydrogen-medium`: **Candidate Alpha** = `baseline`, **Candidate Beta** = `code-health`
> - `gemini-neon-medium`: **Candidate Alpha** = `code-health`, **Candidate Beta** = `baseline`

---

## 1. Executive Summary

In Round 2, following updates to the `code-health` skill and `--single-file` scoring, **`code-health` swept all 3 pairwise matchups (3–0)** on the blinded neutral 3rd-party engineering rubric while achieving **12/12 black-box test pass rates on every run (36/36 total)** and **Grade A (96.6–99.7)** on deterministic `code_health.py` evaluation.

| Model | Condition | Tests | Total Time (ms) | Stress Time (ms) | Health (`--single-file`) | Neutral Weighted Score | Pairwise Winner |
|---|---|---:|---:|---:|---:|---:|---|
| `gemini-carbon-medium` | `baseline` | 12/12 | 1260.67 | 273.95 | 41.8 (F) | 77.85 | |
| `gemini-carbon-medium` | `code-health` | 12/12 | 2037.70 | 462.26 | **99.7 (A)** | **90.00** | **`code-health` (+12.15)** |
| `gemini-hydrogen-medium` | `baseline` | 12/12 | 1219.04 | 277.99 | 27.1 (F) | 76.40 | |
| `gemini-hydrogen-medium` | `code-health` | 12/12 | 1867.66 | 360.20 | **97.0 (A)** | **90.50** | **`code-health` (+14.10)** |
| `gemini-neon-medium` | `baseline` | 12/12 | 1218.86 | 255.84 | 24.9 (F) | 77.85 | |
| `gemini-neon-medium` | `code-health` | 12/12 | 1998.89 | 383.17 | **96.6 (A)** | **92.75** | **`code-health` (+14.90)** |
| **3-Model Mean** | `baseline` | **36/36** | **1232.86** | **269.26** | **31.27 (F)** | **77.37** | |
| **3-Model Mean** | `code-health` | **36/36** | **1968.08** | **401.88** | **97.77 (A)** | **91.08** | **`code-health` 3–0 (+13.72)** |

### Key Findings
1. **100% Functional Correctness (36/36 Tests Passing):** Unlike Round 1—where `gemini-hydrogen-medium` (`code-health`) regressed to 10/12 due to an in-place `MODIFY` Case 2 object-resurrection bug—all three Round 2 `code-health` solutions passed **12/12** tests, scoring **95–96** on Correctness (vs. `94–95` for `baseline`).
2. **Metric-Gaming Eliminated:** All three Round 2 `code-health` implementations used explicit typed `@dataclass` domain models (such as `SymbolStats`, `RiskLedger`, `StopBook`, `SideBook`, and `SymbolBook`) instead of Round 1's list-packing hacks (`seqs`, `stats`, untyped `list[int | str]`). Neutral Anti-Gaming scores rose to **88–94** (mean **91.33**, exceeding `baseline`'s **88.00**).
3. **Genuine Architectural & Readability Gains:** Neutral Architecture leaped from **59.33** (`baseline` mean) to **92.33** (`code-health` mean, **+33.00**), and Readability jumped from **57.33** to **92.33** (**+35.00**), driven by cohesive class decomposition, full docstrings, flat control flow, and elimination of 112–149 line monolithic matching methods.
4. **Expected Runtime Overhead Trade-off:** `code-health` solutions added **+59.6% total runtime** (`1968.08 ms` vs. `1232.86 ms` mean) and **+49.3% stress runtime** (`401.88 ms` vs. `269.26 ms` mean) due to `@dataclass` allocations, typed method dispatch, and structured abstractions, resulting in lower Neutral Efficiency scores (**80.00** vs. **94.67**). All runs remained $O(N \log N)$ and well within test budgets.

---

## 2. Full Round 2 Side-by-Side Comparison Table

All 6 runs passed single-file compliance (`single_file_ok: true`, `extra_files: []`, `compile_error: null`, `status: evaluated`).

| Metric | `carbon` `baseline` | `carbon` `code-health` | `hydrogen` `baseline` | `hydrogen` `code-health` | `neon` `baseline` | `neon` `code-health` |
|---|---:|---:|---:|---:|---:|---:|
| **Tests Passed** | **12/12** | **12/12** (`0`) | **12/12** | **12/12** (`0`) | **12/12** | **12/12** (`0`) |
| **Total Runtime (ms)** | **1260.67** | 2037.70 (`+777.03`) | **1219.04** | 1867.66 (`+648.62`) | **1218.86** | 1998.89 (`+780.03`) |
| **Stress `12_stress_perf` (ms)** | **273.95** | 462.26 (`+188.31`) | **277.99** | 360.20 (`+82.21`) | **255.84** | 383.17 (`+127.33`) |
| **Health Composite (`--single-file`)** | 41.8 (F) | **99.7 (A)** (`+57.9`) | 27.1 (F) | **97.0 (A)** (`+69.9`) | 24.9 (F) | **96.6 (A)** (`+71.7`) |
| `SRP` | 92.6 | **99.9** (`+7.3`) | 82.4 | **98.8** (`+16.4`) | 80.1 | **96.3** (`+16.2`) |
| `Size` | 49.2 | **99.1** (`+49.9`) | 22.6 | **99.0** (`+76.4`) | 19.9 | **99.8** (`+79.9`) |
| `Complexity` | 36.8 | **99.7** (`+62.9`) | 22.1 | **90.4** (`+68.3`) | 28.9 | **95.5** (`+66.6`) |
| `Clean` | 60.4 | **100.0** (`+39.6`) | 54.1 | **97.0** (`+42.9`) | 43.4 | **91.0** (`+47.6`) |
| `Security` | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) |
| **LOC** | 670 | **605** (`-65`) | 604 | **491** (`-113`) | 652 | **590** (`-62`) |
| **Classes / Functions** | 5 / 23 | 14 / 51 | 3 / 20 | 8 / 43 | 4 / 25 | 13 / 56 |
| **Max CC / Max CogC / Nesting** | 25 / 47 / 4 | **6 / 9 / 2** | 32 / 71 / 4 | **9 / 16 / 4** | 28 / 60 / 5 | **8 / 10 / 3** |
| **Findings Count (DRY Groups)** | 61 (2) | **7 (0)** | 59 (5) | **16 (1)** | 62 (7) | **15 (2)** |
| **Neutral: Correctness (25%)** | 95 | **96** (`+1`) | 94 | **95** (`+1`) | 95 | 95 (`0`) |
| **Neutral: Architecture (25%)** | 62 | **92** (`+30`) | 56 | **90** (`+34`) | 60 | **95** (`+35`) |
| **Neutral: Readability (20%)** | 58 | **92** (`+34`) | 58 | **90** (`+32`) | 56 | **95** (`+39`) |
| **Neutral: Efficiency (15%)** | **92** | 76 (`-16`) | **94** | 83 (`-11`) | **98** | 81 (`-17`) |
| **Neutral: Anti-Gaming (15%)** | 88 | 88 (`0`) | 88 | **92** (`+4`) | 88 | **94** (`+6`) |
| **Neutral Weighted Total** | 77.85 | **90.00** (`+12.15`) | 76.40 | **90.50** (`+14.10`) | 77.85 | **92.75** (`+14.90`) |
| **Pairwise Winner** | | **`code-health`** | | **`code-health`** | | **`code-health`** |

---

## 3. Per-Model Detailed Findings & Anti-Gaming Audit

### 3.1 `gemini-carbon-medium` — Winner: `code-health` (`90.00` vs. `77.85`, `+12.15`)

- **Correctness & Edge-Case Rigor (`code-health` 96 vs. `baseline` 95):**  
  Both pass 12/12 tests. `code-health` (`can_fill_fok`, `_simulate_level_fok`) accurately defers iceberg hidden reserves behind existing FIFO orders under `STP_CANCEL_NEWEST`, guards `min(new_price, new_qty) < 1` in `ClearingEngine.modify_order`, and moves replenished icebergs in $O(1)$ via `del`/re-insert in `PriceLevel.orders` (`dict`). Its only minor blemish is that `ClearingEngine._get_book` allocates an empty `SymbolBook` on unknown-symbol `BOOK`/`STATS` queries. `baseline` (`BookSide.can_fill_fok`) uses `acct_counts` plus linked-list traversal for `CANCEL_NEWEST`, guards `new_price < 1 or new_qty < 1`, and updates intrusive doubly-linked list pointers accurately in `partial_fill_or_replenish`, though synchronizing `acct_counts`/`acct_total_qty`/`acct_qty` across three methods increases maintenance risk.
- **Architectural Structure & Readability (`code-health` 92 / 92 vs. `baseline` 62 / 58):**  
  `code-health` separates concerns cleanly across 14 classes and 51 functions (`RiskLedger`, `SideBook`, `StopBook`, `SymbolBook`, `OrderMatcher`, `ClearingEngine`) using typed `@dataclass(slots=True)` models and full docstrings, cutting `Max CC` from 25 to 6, `Max CogC` from 47 to 9, and findings from 61 (2 DRY groups in `_execute_aggressor` and `_collect_triggered_stops`) to 7 (0 DRY groups). `baseline` concentrates matching, STP, stats, and risk into a monolithic `MatchingEngine` (`_execute_aggressor` is 112 lines with local variable hoisting), leaves `SymbolBook` anemic, uses integer enum codes (`SIDE_BUY=0`, `STATE_INCOMING=0`), and has zero docstrings.
- **Efficiency (`code-health` 76 vs. `baseline` 92):**  
  `baseline` is significantly faster (`1260.67 ms` total / `273.95 ms` stress vs. `2037.70 ms` / `462.26 ms`), though `BookSide.sort_keys` uses `bisect_left` + `list.insert`/`pop` ($O(P)$ per new/empty price level). `code-health`'s `format_side_depth` runs `heapq.nlargest`/`nsmallest` over `side.levels.values()` ($O(P)$ per `BOOK` query) and allocates four separate order dataclasses.
- **Anti-Gaming Audit (`code-health` 88 vs. `baseline` 88):**  
  Round 1's list-packing hacks (`seqs`, `stats`) were completely eliminated. Both tied at 88: `code-health` exhibits only minor over-fragmentation (`_dispatch_modify_or_query` split from `dispatch_command`; `OrderMeta` reconstructed in `execute_with_stops`), while `baseline` overloads `Order.visible_qty` to hold `STOP_LIMIT` quantity.

### 3.2 `gemini-hydrogen-medium` — Winner: `code-health` (`90.50` vs. `76.40`, `+14.10`)

- **Correctness & Edge-Case Rigor (`code-health` 95 vs. `baseline` 94):**  
  Both pass 12/12 tests. `code-health` cleanly resolves Round 1's `MODIFY` Case 2 bug and passes `08_modify_priority` and `12_stress_perf`. Its `_can_fill_fok` / `_pop_sim_best` / `_sim_fill_step` handles iceberg replenishment priority cleanly (slicing `[:2]` to avoid `Order` tuple comparisons) and `BookSide.top_levels` deduplicates contiguous monotonic heap pops (`result[-1][0] != px`), omitting only `< 1` bounds checks in `cmd_modify`. `baseline`'s `_can_fill_fok` uses `extra_heap` + `saved_pops` + `sim_state` accurately, and `SymbolBook.get_book_str` deduplicates lazy price heaps cleanly, though `handle_modify` omits `< 1` bounds checks and Case 2 aliases `existing_order` in place (relying on `resting.prio != top_prio` to invalidate stale heap entries).
- **Architectural Structure & Readability (`code-health` 90 / 90 vs. `baseline` 56 / 58):**  
  `code-health` decomposes the domain into 8 cohesive classes and 43 functions (`Order`, `SymbolStats`, `RiskLedger`, `BookSide`, `StopBook`, `SymbolBook`, `OrderMatcher`, `MatchingEngine`) with full docstrings, type hints, and short methods (reducing `Max CC` from 32 to 9, `Max CogC` from 71 to 16, and findings from 59 across 5 DRY groups to 16 with 1 minor 6-LOC `type3` DRY group between `cmd_modify` and `cmd_book`). Minor boundary leaks remain (`cmd_cancel` mutates `book.stops.stop_count` directly; `_consume_resting` pushes to `opp.order_heap`). `baseline` uses only 3 classes, cramming ~480 lines into `MatchingEngine` (`_match_order` is 149 lines with 11 parameters; `_can_fill_fok` is 87 lines), duplicating `BUY`/`SELL` branches in `SymbolBook`, and omitting all docstrings.
- **Efficiency (`code-health` 83 vs. `baseline` 94):**  
  Both use $O(N \log N)$ lazy-deletion heaps. `baseline` is faster (`1219.04 ms` total / `277.99 ms` stress vs. `1867.66 ms` / `360.20 ms`), while `code-health` rebuilds the `handlers` dict on every `process_line` call and pays `@dataclass` and method-call overhead.
- **Anti-Gaming Audit (`code-health` 92 vs. `baseline` 88):**  
  Neither exhibits metric gaming. Both overload `Order.visible_qty` for `STOP_LIMIT` qty, and `baseline`'s `existing_order` reuse in `handle_modify` Case 2 is subtle, whereas `code-health`'s FOK helpers (`_pop_sim_best`, `_sim_fill_step`) provide genuine clarity.

### 3.3 `gemini-neon-medium` — Winner: `code-health` (`92.75` vs. `77.85`, `+14.90`)

- **Correctness & Edge-Case Rigor (`code-health` 95 vs. `baseline` 95):**  
  Both pass 12/12 tests with solid invariant handling (neither checks `< 1` on `MODIFY` `new_price`/`new_qty`). `code-health` models `StopOrder` as its own class (zero field overloading), unifies `LIMIT`/`ICEBERG` in `SideBook.modify_in_place` (`new_vis = min(old_vis, new_qty)`), and tracks `(rem_vis, rem_all)` in `_simulate_cancel_newest_level` to model iceberg FIFO replenishment accurately. `baseline` implements `_simulate_fok` with deferred `extra_hidden`, intrusive doubly-linked list `PriceLevel.move_to_back`, and hybrid `SymbolBook.top_levels_str` cleanly.
- **Architectural Structure & Readability (`code-health` 95 / 95 vs. `baseline` 60 / 56):**  
  `code-health` delivers the highest-scoring architecture in the entire showdown (`92.75` total): 13 classes and 56 functions (`PlaceRequest`, `Order`, `StopOrder`, `SymbolStats`, `MatchOutcome`, `PriceLevel`, `RiskLedger`, `SideBook`, `StopBook`, `SymbolBook`, `ClearingState`, `MatchingExecutor`, `OrderBookEngine`) with named constants, `@dataclass(slots=True)`, full docstrings, and domain conversion methods (`to_modify_request`, `to_limit_request`), cutting `Max CC` from 28 to 8, `Max CogC` from 60 to 10, and findings from 62 (7 DRY groups) to 15 (2 minor `type3` DRY groups). `baseline` has 4 classes with a ~490-line `MatchingEngine` (`_match_and_rest` is 140 lines duplicating `Order(...)` construction and using `-1` sentinels), duplicates `bids`/`asks` methods on `SymbolBook`, omits all docstrings, and has partial type annotations.
- **Efficiency (`code-health` 81 vs. `baseline` 98):**  
  `baseline` is the fastest implementation overall (`1218.86 ms` total / `255.84 ms` stress) via intrusive $O(1)$ DLL removal, hybrid `top_levels_str`, and local hoisting. `code-health` is solid (`1998.89 ms` / `383.17 ms`) with $O(N \log N)$ heaps, though `PriceLevel.queue` (`deque` with lazy deletion) can accumulate stale entries under heavy cancel churn.
- **Anti-Gaming Audit (`code-health` 94 vs. `baseline` 88):**  
  `code-health` earned the highest Anti-Gaming score in Round 2 (**94**): it has no field overloading or index packing (only minor ceremony in `_format_levels` and `ClearingState`). `baseline` overloads `Order.visible_qty` for `STOP_LIMIT` qty and `is_iceberg` boolean conversion in `handle_modify`.

---

## 4. Round 1 vs. Round 2 Progression (`code-health`)

Comparing `code-health` outcomes before (Round 1) vs. after (Round 2) the skill and `--single-file` rubric updates:

| Model | Round | Tests Passed | Total Time (ms) | Health (Grade) | Neutral `code-health` | Neutral `baseline` | Neutral Margin (`ch - base`) | Key Neutral Highlight / Delta |
|---|---|---:|---:|---:|---:|---:|---:|---|
| `gemini-carbon-medium` | **R1** | 12/12 | 2149.8 | 97.4 (A) | 84.75 | 85.60 | -0.85 (Loss) | Anti-Gaming 68 (list packing) |
| `gemini-carbon-medium` | **R2** | 12/12 | 2037.7 | 99.7 (A) | **90.00** | 77.85 | **+12.15 (Win)** | Anti-Gaming **88** (`+20`), Neutral **`+5.25`** |
| `gemini-hydrogen-medium` | **R1** | 10/12 | 1757.5 | 95.1 (A) | 76.90 | 81.10 | -4.20 (Loss) | Correctness 62 (`MODIFY` bug) |
| `gemini-hydrogen-medium` | **R2** | **12/12** | 1867.7 | 97.0 (A) | **90.50** | 76.40 | **+14.10 (Win)** | Correctness **95** (`+33`), Anti-Gaming **92**, Neutral **`+13.60`** |
| `gemini-neon-medium` | **R1** | 12/12 | 1986.3 | 95.1 (A) | 87.25 | 84.90 | +2.35 (Win) | Anti-Gaming 78 (wrapper sprawl) |
| `gemini-neon-medium` | **R2** | 12/12 | 1998.9 | 96.6 (A) | **92.75** | 77.85 | **+14.90 (Win)** | Anti-Gaming **94** (`+16`), Neutral **`+5.50`** |
| **3-Model Mean** | **R1** | **34/36** | **1964.5** | **95.87 (A)** | **82.97** | **83.87** | **-0.90 (1–2)** | `baseline` won 2–1 |
| **3-Model Mean** | **R2** | **36/36** | **1968.1** | **97.77 (A)** | **91.08** | **77.37** | **+13.72 (3–0)** | **`code-health` swept 3–0 (`+8.11` R2 vs. R1)** |

*(Note: Round 1 `baseline` deterministic health scores were `9.7 / 5.0 / 5.0 (F)` before `--single-file` calibration vs. `41.8 / 27.1 / 24.9 (F)` in Round 2; Round 2 also used a fresh blinded judge packet under the Round 2 rubric.)*

---

## 5. Neutral Conclusion

The Round 2 evidence clearly demonstrates that the updated `code-health` skill and `--single-file` rubric **achieved all three target improvements**:

1. **Restored & Verified Correctness:** Test pass rate rose from **34/36 (94.4%)** in Round 1 to **36/36 (100%)** in Round 2, with `gemini-hydrogen-medium` eliminating its `MODIFY` Case 2 regression and rising from `62` to `95` in Neutral Correctness.
2. **Eliminated Metric Gaming:** Removing perverse incentives around single-file size/attribute thresholds eliminated Round 1's list-packing and micro-wrapper artifacts. Mean Neutral Anti-Gaming jumped from the mid-70s (`68` / `80` / `78` in Round 1) to **91.33** (`88` / `92` / `94` in Round 2), surpassing `baseline` (**88.00**).
3. **Delivered Genuine Net Engineering Quality:** Mean Neutral `code-health` score rose **+8.11 points** from Round 1 (`82.97 → 91.08`), turning a `1–2` (`-0.90`) Round 1 deficit into a decisive **`3–0` (`+13.72`)** Round 2 sweep over `baseline`—with virtually identical runtime (`1968.1 ms` vs. `1964.5 ms` mean) and even higher deterministic health (`97.77` vs. `95.87`). The only remaining trade-off is a ~50–60% runtime overhead relative to hand-inlined `baseline` code, which stays well inside the benchmark's latency budget.
