# Deterministic Code Health Scorecard

- **Overall Score:** `97.0 / 100` (**Grade A**)
- **Source (`src`) Score:** `97.0 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 23 classes, 77 functions/methods
- **DRY / Duplication:** `1.4%` (10/705 LOC, DRY Score `93.0/100`, 2 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/code-health/Solution.java` | src | 705 | - | 93.8 | 99.6 | 99.9 | 93.0 | 100.0 | **97.0** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 93.2% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/code-health/Solution.java:L459-464` (EngineState.addRestingOrder), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/code-health/Solution.java:L468-472` (EngineState.addPendingStop) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/code-health/Solution.java:L663-667` (OrderMatcher.handleRemainder), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-medium/code-health/Solution.java:L749-753` (OrderCommandHandler.handlePlace) |
