# Deterministic Code Health Scorecard

- **Overall Score:** `45.3 / 100` (**Grade F**)
- **Source (`src`) Score:** `45.3 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 11 classes, 33 functions/methods
- **DRY / Duplication:** `13.2%` (84/634 LOC, DRY Score `65.0/100`, 9 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java` | src | 634 | - | 74.5 | 41.6 | 40.3 | 42.2 | 100.0 | **45.3** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type1` | 100.0% | `intra_file` | 17 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L499-517` (Solution.Engine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L518-535` (Solution.Engine.collectTriggeredStops) |
| `DRY-002` | `type1` | 100.0% | `intra_file` | 13 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L107-119` (Solution.PriceLevel.remove), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L144-156` (Solution.StopBucket.remove) |
| `DRY-003` | `type3` | 94.9% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L192-201` (Solution.SymbolBook.addResting), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L214-223` (Solution.SymbolBook.addPendingStop) |
| `DRY-004` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L320-326` (Solution.Engine.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L554-559` (Solution.Engine.runStopCascade), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L621-626` (Solution.Engine.handleModify) |
| `DRY-005` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L259-266` (Solution.Engine.getOrCreateAccount), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L268-275` (Solution.Engine.getOrCreateSymbol) |
| `DRY-006` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L96-103` (Solution.PriceLevel.addLast), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L134-141` (Solution.StopBucket.addLast) |
| `DRY-007` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L687-693` (Solution.main), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L718-724` (Solution.main) |
| `DRY-008` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L65-70` (Solution.Order.Order), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L71-76` (Solution.Order.Order) |
| `DRY-009` | `type1` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L473-477` (Solution.Engine.matchAndRest), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/baseline/Solution.java:L480-484` (Solution.Engine.matchAndRest) |
