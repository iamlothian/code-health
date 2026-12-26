# Deterministic Code Health Scorecard

- **Overall Score:** `96.2 / 100` (**Grade A**)
- **Source (`src`) Score:** `96.2 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 18 classes, 61 functions/methods
- **DRY / Duplication:** `1.0%` (6/623 LOC, DRY Score `97.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/code-health/Solution.java` | src | 623 | - | 90.1 | 99.3 | 99.2 | 97.0 | 100.0 | **96.2** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 76.9% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/code-health/Solution.java:L702-707` (CommandDispatcher.handleCancel), `showdown/problems/01-aegis-order-book/runs/java/gemini-helium-low/code-health/Solution.java:L720-725` (CommandDispatcher.handleModify) |
