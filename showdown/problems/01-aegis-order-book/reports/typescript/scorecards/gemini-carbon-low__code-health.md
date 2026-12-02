# Deterministic Code Health Scorecard

- **Overall Score:** `96.4 / 100` (**Grade A**)
- **Source (`src`) Score:** `96.4 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 6 classes, 62 functions/methods
- **DRY / Duplication:** `1.8%` (14/800 LOC, DRY Score `93.0/100`, 2 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/code-health/solution.ts` | src | 800 | - | 99.3 | 92.1 | 98.0 | 93.0 | 100.0 | **96.4** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 81.8% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/code-health/solution.ts:L268-275` (restUnfilledOrder), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/code-health/solution.ts:L768-775` (ExchangeEngine.placeOrder) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/code-health/solution.ts:L371-376` (StopHeap.siftUp), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/code-health/solution.ts:L389-394` (StopHeap.siftDown) |
