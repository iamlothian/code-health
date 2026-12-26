# Deterministic Code Health Scorecard

- **Overall Score:** `24.1 / 100` (**Grade F**)
- **Source (`src`) Score:** `24.1 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 5 classes, 30 functions/methods
- **DRY / Duplication:** `10.2%` (59/579 LOC, DRY Score `65.0/100`, 9 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java` | src | 579 | - | 20.0 | 19.1 | 21.1 | 47.8 | 100.0 | **24.1** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L422-426` (Solution.runStopCascade), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L475-480` (Solution.handlePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L540-545` (Solution.handleModify) |
| `DRY-002` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L91-98` (Solution.PriceLevel.remove), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L110-117` (Solution.PriceLevel.moveToTail) |
| `DRY-003` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L380-387` (Solution.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L396-403` (Solution.collectTriggeredStops) |
| `DRY-004` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L483-488` (Solution.handleCancel), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L579-585` (Solution.handleStats) |
| `DRY-005` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L515-520` (Solution.handleModify), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L581-587` (Solution.handleStats) |
| `DRY-006` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L18-24` (<module>), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L25-32` (<module>) |
| `DRY-007` | `type1` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L235-240` (Solution.canFillFok), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L287-292` (Solution.matchOrder) |
| `DRY-008` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L261-265` (Solution.canFillFok), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L340-344` (Solution.matchOrder) |
| `DRY-009` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L302-306` (Solution.matchOrder), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-low/baseline/Solution.java:L492-496` (Solution.handleCancel) |
