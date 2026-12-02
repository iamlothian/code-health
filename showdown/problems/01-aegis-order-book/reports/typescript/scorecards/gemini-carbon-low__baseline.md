# Deterministic Code Health Scorecard

- **Overall Score:** `14.6 / 100` (**Grade F**)
- **Source (`src`) Score:** `14.6 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 5 classes, 37 functions/methods
- **DRY / Duplication:** `11.2%` (95/847 LOC, DRY Score `65.4/100`, 9 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts` | src | 847 | - | 70.3 | 9.6 | 22.8 | 46.5 | 100.0 | **14.6** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 87.0% | `intra_file` | 20 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L350-358` (MatchingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L392-403` (MatchingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L405-424` (MatchingEngine.handlePlace) |
| `DRY-002` | `type3` | 84.8% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L105-114` (BinaryHeap.siftUp), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L128-137` (BinaryHeap.siftDown) |
| `DRY-003` | `type2` | 100.0% | `intra_file` | 9 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L679-687` (MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L696-704` (MatchingEngine.collectTriggeredStops) |
| `DRY-004` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L902-909` (MatchingEngine.handleBook), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L911-918` (MatchingEngine.handleBook) |
| `DRY-005` | `type3` | 83.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L289-296` (MatchingEngine.getAccount), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L298-305` (MatchingEngine.getBook) |
| `DRY-006` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L766-772` (MatchingEngine.handleCancel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L800-808` (MatchingEngine.handleModify) |
| `DRY-007` | `type3` | 98.9% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L673-679` (MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L690-696` (MatchingEngine.collectTriggeredStops) |
| `DRY-008` | `type3` | 91.5% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L892-899` (MatchingEngine.handleBook), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L923-929` (MatchingEngine.handleStats) |
| `DRY-009` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L439-445` (MatchingEngine.restOrderOnBook), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-carbon-low/baseline/solution.ts:L448-454` (MatchingEngine.removeRestingOrderFromBook) |
