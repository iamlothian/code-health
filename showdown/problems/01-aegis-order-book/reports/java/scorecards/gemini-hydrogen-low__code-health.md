# Deterministic Code Health Scorecard

- **Overall Score:** `93.8 / 100` (**Grade A**)
- **Source (`src`) Score:** `93.8 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 17 classes, 53 functions/methods
- **DRY / Duplication:** `2.1%` (12/566 LOC, DRY Score `94.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/code-health/Solution.java` | src | 566 | - | 89.0 | 99.4 | 91.0 | 94.0 | 100.0 | **93.8** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 91.5% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/code-health/Solution.java:L573-579` (BookQueryHandler.handleStats), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/code-health/Solution.java:L647-652` (MatchingEngine.handleCancel), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/code-health/Solution.java:L663-668` (MatchingEngine.handleModify) |
