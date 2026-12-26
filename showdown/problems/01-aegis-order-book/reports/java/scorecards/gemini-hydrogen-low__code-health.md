# Deterministic Code Health Scorecard

- **Overall Score:** `97.5 / 100` (**Grade A**)
- **Source (`src`) Score:** `97.5 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 17 classes, 52 functions/methods
- **DRY / Duplication:** `1.1%` (6/545 LOC, DRY Score `95.0/100`, 1 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/code-health/Solution.java` | src | 545 | - | 95.8 | 99.6 | 97.9 | 95.0 | 100.0 | **97.5** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type1` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/code-health/Solution.java:L803-808` (MatchingEngine.executePlace), `showdown/problems/01-aegis-order-book/runs/java/gemini-hydrogen-low/code-health/Solution.java:L879-884` (MatchingEngine.repriceAndMatch) |
