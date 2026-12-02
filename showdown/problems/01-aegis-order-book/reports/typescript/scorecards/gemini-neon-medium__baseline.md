# Deterministic Code Health Scorecard

- **Overall Score:** `29.2 / 100` (**Grade F**)
- **Source (`src`) Score:** `29.2 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 5 classes, 32 functions/methods
- **DRY / Duplication:** `9.2%` (73/793 LOC, DRY Score `65.0/100`, 7 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts` | src | 793 | - | 82.3 | 24.2 | 28.6 | 44.5 | 100.0 | **29.2** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 99.0% | `intra_file` | 16 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L642-657` (MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L659-674` (MatchingEngine.collectTriggeredStops) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L394-402` (MatchingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L708-715` (MatchingEngine.triggerStopCascade), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L803-811` (MatchingEngine.handleModify) |
| `DRY-003` | `type3` | 96.2% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L538-543` (MatchingEngine.executeMatchAndRest), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L725-730` (MatchingEngine.handleCancel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L737-743` (MatchingEngine.handleCancel) |
| `DRY-004` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L140-147` (PriceLevel.unlink), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L157-164` (PriceLevel.moveToBack) |
| `DRY-005` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L124-131` (PriceLevel.pushBack), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L165-172` (PriceLevel.moveToBack) |
| `DRY-006` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L603-610` (MatchingEngine.executeMatchAndRest), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L792-800` (MatchingEngine.handleModify) |
| `DRY-007` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L863-867` (main), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-medium/baseline/solution.ts:L881-885` (main) |
