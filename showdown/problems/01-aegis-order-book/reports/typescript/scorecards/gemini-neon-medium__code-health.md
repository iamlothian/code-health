# Deterministic Code Health Scorecard

- **Overall Score:** `94.8 / 100` (**Grade A**)
- **Source (`src`) Score:** `94.8 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 7 classes, 62 functions/methods
- **DRY / Duplication:** `0.9%` (7/766 LOC, DRY Score `96.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/code-health/solution.ts` | src | 766 | - | 94.3 | 97.6 | 89.3 | 95.3 | 100.0 | **94.8** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/code-health/solution.ts:L125-131` (BinaryHeap.siftUp), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/code-health/solution.ts:L143-149` (BinaryHeap.siftDown) |
