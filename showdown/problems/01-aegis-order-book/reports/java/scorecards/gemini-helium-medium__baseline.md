# Deterministic Code Health Scorecard

- **Overall Score:** `34.1 / 100` (**Grade F**)
- **Source (`src`) Score:** `34.1 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 9 classes, 33 functions/methods
- **DRY / Duplication:** `9.4%` (52/553 LOC, DRY Score `74.0/100`, 7 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java` | src | 553 | - | 67.2 | 35.1 | 29.1 | 57.0 | 100.0 | **34.1** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 97.0% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L166-175` (Solution.SymbolBook.removeResting), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L190-199` (Solution.SymbolBook.removeStop) |
| `DRY-002` | `type3` | 87.8% | `intra_file` | 9 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L251-261` (Solution.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L270-278` (Solution.handlePlace) |
| `DRY-003` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L209-216` (Solution.getAccount), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L218-225` (Solution.getSymbol) |
| `DRY-004` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L458-465` (Solution.enqueueTriggeredStops), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L470-477` (Solution.enqueueTriggeredStops) |
| `DRY-005` | `type1` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L427-433` (Solution.matchAndRest), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L436-442` (Solution.matchAndRest) |
| `DRY-006` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L276-281` (Solution.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L559-564` (Solution.handleModify) |
| `DRY-007` | `type3` | 76.5% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L153-157` (Solution.SymbolBook.addResting), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/baseline/Solution.java:L177-181` (Solution.SymbolBook.addStop) |
