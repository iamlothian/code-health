# Deterministic Code Health Scorecard

- **Overall Score:** `41.8 / 100` (**Grade F**)
- **Source (`src`) Score:** `41.8 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 5 classes, 23 functions/methods
- **DRY / Duplication:** `1.8%` (12/670 LOC, DRY Score `90.0/100`, 2 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/python/gemini-carbon-medium/baseline/solution.py` | src | 670 | - | 92.6 | 49.2 | 36.8 | 60.4 | 100.0 | **41.8** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type1` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/python/gemini-carbon-medium/baseline/solution.py:L662-667` (MatchingEngine._execute_aggressor), `showdown/problems/01-aegis-order-book/runs/python/gemini-carbon-medium/baseline/solution.py:L671-676` (MatchingEngine._execute_aggressor) |
| `DRY-002` | `type1` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/python/gemini-carbon-medium/baseline/solution.py:L693-698` (MatchingEngine._collect_triggered_stops), `showdown/problems/01-aegis-order-book/runs/python/gemini-carbon-medium/baseline/solution.py:L702-707` (MatchingEngine._collect_triggered_stops) |
