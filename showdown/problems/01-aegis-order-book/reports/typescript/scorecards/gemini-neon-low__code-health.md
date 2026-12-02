# Deterministic Code Health Scorecard

- **Overall Score:** `93.8 / 100` (**Grade A**)
- **Source (`src`) Score:** `93.8 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 7 classes, 54 functions/methods
- **DRY / Duplication:** `2.5%` (19/749 LOC, DRY Score `89.0/100`, 3 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/code-health/solution.ts` | src | 749 | - | 95.6 | 99.3 | 85.2 | 88.4 | 100.0 | **93.8** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 78.2% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/code-health/solution.ts:L264-270` (BookSide.bestLevel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/code-health/solution.ts:L281-287` (BookSide.popNextNonEmpty) |
| `DRY-002` | `type3` | 88.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/code-health/solution.ts:L779-784` (OrderBookEngine.handleCancel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/code-health/solution.ts:L803-808` (OrderBookEngine.handleModify) |
| `DRY-003` | `type1` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/code-health/solution.ts:L515-520` (MatchingProcessor.matchAndSettle), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/code-health/solution.ts:L664-669` (MatchingProcessor.runStopCascade) |
