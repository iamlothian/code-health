# Deterministic Code Health Scorecard

- **Overall Score:** `24.9 / 100` (**Grade F**)
- **Source (`src`) Score:** `24.9 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 4 classes, 25 functions/methods
- **DRY / Duplication:** `8.6%` (56/652 LOC, DRY Score `73.0/100`, 7 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py` | src | 652 | - | 80.1 | 19.9 | 28.9 | 43.4 | 100.0 | **24.9** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type2` | 100.0% | `intra_file` | 11 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L422-432` (MatchingEngine._match_and_rest), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L550-560` (MatchingEngine.handle_place) |
| `DRY-002` | `type3` | 98.0% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L187-196` (SymbolBook.best_ask_level), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L198-207` (SymbolBook.best_bid_level) |
| `DRY-003` | `type3` | 94.3% | `intra_file` | 9 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L431-439` (MatchingEngine._match_and_rest), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L451-459` (MatchingEngine._match_and_rest) |
| `DRY-004` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L90-97` (PriceLevel.remove), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L109-116` (PriceLevel.move_to_back) |
| `DRY-005` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L624-631` (MatchingEngine.handle_modify), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L683-688` (MatchingEngine.handle_book) |
| `DRY-006` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L473-478` (MatchingEngine._collect_triggered_stops), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L481-486` (MatchingEngine._collect_triggered_stops) |
| `DRY-007` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L160-165` (SymbolBook.add_resting), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/baseline/solution.py:L166-171` (SymbolBook.add_resting) |
