# Deterministic Code Health Scorecard

- **Overall Score:** `97.0 / 100` (**Grade A**)
- **Source (`src`) Score:** `97.0 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 20 classes, 83 functions/methods
- **DRY / Duplication:** `1.2%` (9/728 LOC, DRY Score `97.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/code-health/Solution.java` | src | 728 | - | 92.3 | 100.0 | 98.8 | 97.0 | 100.0 | **97.0** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 90.6% | `intra_file` | 9 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/code-health/Solution.java:L199-207` (Order.prepareToRest), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/code-health/Solution.java:L224-232` (Order.shrinkInPlace) |
