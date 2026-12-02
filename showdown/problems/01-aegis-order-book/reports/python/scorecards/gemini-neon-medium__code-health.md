# Deterministic Code Health Scorecard

- **Overall Score:** `96.6 / 100` (**Grade A**)
- **Source (`src`) Score:** `96.6 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 13 classes, 56 functions/methods
- **DRY / Duplication:** `3.0%` (18/590 LOC, DRY Score `91.0/100`, 2 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/code-health/solution.py` | src | 590 | - | 96.3 | 99.8 | 95.5 | 91.0 | 100.0 | **96.6** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 91.8% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/code-health/solution.py:L626-630` (OrderBookEngine.handle_modify), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/code-health/solution.py:L648-653` (OrderBookEngine.handle_book), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/code-health/solution.py:L660-666` (OrderBookEngine.handle_stats) |
| `DRY-002` | `type3` | 81.8% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/code-health/solution.py:L65-70` (Order.to_modify_request), `showdown/problems/01-aegis-order-book/runs/python/gemini-neon-medium/code-health/solution.py:L88-93` (StopOrder.to_limit_request) |
