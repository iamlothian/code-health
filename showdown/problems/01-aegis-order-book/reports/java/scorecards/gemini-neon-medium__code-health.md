# Deterministic Code Health Scorecard

- **Overall Score:** `97.0 / 100` (**Grade A**)
- **Source (`src`) Score:** `97.0 / 100` (**Grade A**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 18 classes, 65 functions/methods
- **DRY / Duplication:** `3.6%` (23/632 LOC, DRY Score `90.0/100`, 3 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/code-health/Solution.java` | src | 632 | - | 95.3 | 99.8 | 99.7 | 90.0 | 100.0 | **97.0** | **A** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 100.0% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/code-health/Solution.java:L121-126` (RestingOrder.RestingOrder), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/code-health/Solution.java:L483-492` (OrderMatcher.OrderMatcher) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/code-health/Solution.java:L712-718` (OrderBookEngine.handleBook), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/code-health/Solution.java:L722-728` (OrderBookEngine.handleStats) |
| `DRY-003` | `type3` | 98.4% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/code-health/Solution.java:L301-306` (StopBook.pollBuyStops), `showdown/problems/01-aegis-order-book/runs/java/gemini-neon-medium/code-health/Solution.java:L310-315` (StopBook.pollSellStops) |
