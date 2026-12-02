# Deterministic Code Health Scorecard

- **Overall Score:** `29.1 / 100` (**Grade F**)
- **Source (`src`) Score:** `29.1 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 4 classes, 31 functions/methods
- **DRY / Duplication:** `9.2%` (71/771 LOC, DRY Score `69.0/100`, 8 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts` | src | 771 | - | 83.7 | 24.1 | 25.2 | 48.8 | 100.0 | **29.1** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 89.8% | `intra_file` | 19 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L329-347` (MatchingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L368-386` (MatchingEngine.handlePlace) |
| `DRY-002` | `type1` | 100.0% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L600-609` (MatchingEngine.matchAndRest), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L612-621` (MatchingEngine.matchAndRest) |
| `DRY-003` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L195-202` (BookSide.getOrCreateLevel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L225-232` (BookSide.topLevels) |
| `DRY-004` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L643-650` (MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L659-666` (MatchingEngine.collectTriggeredStops) |
| `DRY-005` | `type3` | 99.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L636-642` (MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L652-658` (MatchingEngine.collectTriggeredStops) |
| `DRY-006` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L692-699` (MatchingEngine.handleCancel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L803-809` (MatchingEngine.handleStats) |
| `DRY-007` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L386-392` (MatchingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L782-787` (MatchingEngine.handleModify) |
| `DRY-008` | `type3` | 90.6% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L556-561` (MatchingEngine.matchAndRest), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-medium/baseline/solution.ts:L764-769` (MatchingEngine.handleModify) |
