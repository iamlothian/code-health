# Deterministic Code Health Scorecard

- **Overall Score:** `33.2 / 100` (**Grade F**)
- **Source (`src`) Score:** `33.2 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 12 classes, 34 functions/methods
- **DRY / Duplication:** `9.1%` (59/649 LOC, DRY Score `70.0/100`, 8 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java` | src | 649 | - | 66.1 | 28.2 | 32.0 | 50.5 | 100.0 | **33.2** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type1` | 100.0% | `intra_file` | 12 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L638-651` (Solution.MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L653-665` (Solution.MatchingEngine.collectTriggeredStops) |
| `DRY-002` | `type3` | 89.2% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L42-50` (Solution.AccountRisk.canAdd), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L52-61` (Solution.AccountRisk.canModify) |
| `DRY-003` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L243-251` (Solution.MatchingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L266-275` (Solution.MatchingEngine.handlePlace) |
| `DRY-004` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L285-291` (Solution.MatchingEngine.handleCancel), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L312-319` (Solution.MatchingEngine.handleModify) |
| `DRY-005` | `type3` | 75.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L728-733` (Solution.main), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L740-745` (Solution.main) |
| `DRY-006` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L726-731` (Solution.main), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L753-758` (Solution.main) |
| `DRY-007` | `type3` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L372-376` (Solution.MatchingEngine.handleBook), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L378-382` (Solution.MatchingEngine.handleBook) |
| `DRY-008` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L442-446` (Solution.MatchingEngine.canFillFok), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/baseline/Solution.java:L504-509` (Solution.MatchingEngine.executeMatchingAndRest) |
