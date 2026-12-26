# Deterministic Code Health Scorecard

- **Overall Score:** `24.7 / 100` (**Grade F**)
- **Source (`src`) Score:** `24.7 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 5 classes, 22 functions/methods
- **DRY / Duplication:** `6.3%` (34/543 LOC, DRY Score `76.0/100`, 5 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java` | src | 543 | - | 52.5 | 19.7 | 19.7 | 59.3 | 100.0 | **24.7** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L385-389` (Solution.runStopCascade), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L517-522` (Solution.main), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L581-586` (Solution.main) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L218-224` (Solution.canFillFok), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L227-233` (Solution.canFillFok) |
| `DRY-003` | `type3` | 97.4% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L429-435` (Solution.handleStats), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L554-558` (Solution.main) |
| `DRY-004` | `type1` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L327-331` (Solution.executeMatch), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L334-338` (Solution.executeMatch) |
| `DRY-005` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L17-21` (<module>), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/baseline/Solution.java:L22-28` (<module>) |
