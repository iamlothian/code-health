# Deterministic Code Health Scorecard

- **Overall Score:** `34.1 / 100` (**Grade F**)
- **Source (`src`) Score:** `34.1 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 11 classes, 33 functions/methods
- **DRY / Duplication:** `8.4%` (53/629 LOC, DRY Score `75.0/100`, 7 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java` | src | 629 | - | 69.9 | 29.1 | 30.4 | 58.0 | 100.0 | **34.1** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 98.5% | `intra_file` | 11 | `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L501-511` (Solution.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L514-524` (Solution.collectTriggeredStops) |
| `DRY-002` | `type3` | 95.2% | `intra_file` | 9 | `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L318-325` (Solution.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L649-657` (Solution.handleModify) |
| `DRY-003` | `type3` | 85.7% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L281-290` (Solution.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L299-307` (Solution.handlePlace) |
| `DRY-004` | `type2` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L240-247` (Solution.getAccount), `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L249-256` (Solution.getSymbolBook) |
| `DRY-005` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L726-732` (Solution.run), `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L757-763` (Solution.run) |
| `DRY-006` | `type3` | 78.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L560-566` (Solution.runStopCascade), `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L641-648` (Solution.handleModify) |
| `DRY-007` | `type1` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L314-318` (Solution.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-carbon-low/baseline/Solution.java:L321-325` (Solution.handlePlace) |
