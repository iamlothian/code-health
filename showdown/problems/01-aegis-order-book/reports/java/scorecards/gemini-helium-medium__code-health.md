# Deterministic Code Health Scorecard

- **Overall Score:** `97.8 / 100` (**Grade A**)
- **Source (`src`) Score:** `97.8 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 21 classes, 86 functions/methods
- **DRY / Duplication:** `1.0%` (7/722 LOC, DRY Score `97.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/code-health/Solution.java` | src | 722 | - | 95.0 | 100.0 | 98.6 | 97.0 | 100.0 | **97.8** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 88.3% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/code-health/Solution.java:L195-201` (Order.splitForResting), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-medium/code-health/Solution.java:L218-224` (Order.shrinkInPlace) |
