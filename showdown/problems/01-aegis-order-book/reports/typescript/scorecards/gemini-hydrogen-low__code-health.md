# Deterministic Code Health Scorecard

- **Overall Score:** `92.3 / 100` (**Grade A**)
- **Source (`src`) Score:** `92.3 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 5 classes, 47 functions/methods
- **DRY / Duplication:** `0.8%` (5/649 LOC, DRY Score `97.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/code-health/solution.ts` | src | 649 | - | 93.1 | 98.1 | 77.2 | 96.2 | 100.0 | **92.3** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 92.5% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/code-health/solution.ts:L661-665` (ClearingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/code-health/solution.ts:L734-738` (ClearingEngine.replaceAndRematch) |
