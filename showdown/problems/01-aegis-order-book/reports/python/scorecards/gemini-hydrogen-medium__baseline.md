# Deterministic Code Health Scorecard

- **Overall Score:** `27.1 / 100` (**Grade F**)
- **Source (`src`) Score:** `27.1 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 3 classes, 20 functions/methods
- **DRY / Duplication:** `5.8%` (35/604 LOC, DRY Score `83.0/100`, 5 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py` | src | 604 | - | 82.4 | 22.6 | 22.1 | 54.1 | 100.0 | **27.1** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 95.0% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L123-132` (SymbolBook.get_book_str), `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L136-144` (SymbolBook.get_book_str) |
| `DRY-002` | `type3` | 81.4% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L446-451` (MatchingEngine._run_stop_cascade), `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L595-602` (MatchingEngine.handle_modify) |
| `DRY-003` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L416-422` (MatchingEngine._collect_triggered_stops), `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L424-430` (MatchingEngine._collect_triggered_stops) |
| `DRY-004` | `type3` | 92.9% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L480-485` (MatchingEngine.handle_place), `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L564-569` (MatchingEngine.handle_modify) |
| `DRY-005` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L194-198` (MatchingEngine._can_fill_fok), `showdown/problems/01-aegis-order-book/runs/python/gemini-hydrogen-medium/baseline/solution.py:L283-287` (MatchingEngine._match_order) |
