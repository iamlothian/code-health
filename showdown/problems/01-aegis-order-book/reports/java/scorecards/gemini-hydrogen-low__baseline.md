# Deterministic Code Health Scorecard

- **Overall Score:** `14.1 / 100` (**Grade F**)
- **Source (`src`) Score:** `14.1 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 5 classes, 21 functions/methods
- **DRY / Duplication:** `6.4%` (32/503 LOC, DRY Score `74.0/100`, 6 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java` | src | 503 | - | 28.8 | 9.1 | 10.7 | 58.2 | 100.0 | **14.1** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L442-447` (Solution.handleCancel), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L551-557` (Solution.handleStats) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L489-494` (Solution.handleModify), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L553-559` (Solution.handleStats) |
| `DRY-003` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L225-231` (Solution.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L512-517` (Solution.handleModify) |
| `DRY-004` | `type1` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L369-374` (Solution.matchOrder), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L377-382` (Solution.matchOrder) |
| `DRY-005` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L54-59` (Solution.Order.Order), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L60-65` (Solution.Order.Order) |
| `DRY-006` | `type1` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L452-456` (Solution.handleCancel), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/baseline/Solution.java:L458-462` (Solution.handleCancel) |
