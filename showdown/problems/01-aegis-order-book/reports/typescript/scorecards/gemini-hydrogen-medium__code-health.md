# Deterministic Code Health Scorecard

- **Overall Score:** `93.4 / 100` (**Grade A**)
- **Source (`src`) Score:** `93.4 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 8 classes, 65 functions/methods
- **DRY / Duplication:** `1.2%` (9/769 LOC, DRY Score `96.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/code-health/solution.ts` | src | 769 | - | 90.6 | 96.1 | 89.1 | 96.0 | 100.0 | **93.4** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type2` | 100.0% | `intra_file` | 9 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/code-health/solution.ts:L827-835` (CommandDispatcher.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/code-health/solution.ts:L842-850` (CommandDispatcher.handlePlace) |
