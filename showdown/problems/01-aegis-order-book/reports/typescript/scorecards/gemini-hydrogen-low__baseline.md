# Deterministic Code Health Scorecard

- **Overall Score:** `22.3 / 100` (**Grade F**)
- **Source (`src`) Score:** `22.3 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 2 classes, 25 functions/methods
- **DRY / Duplication:** `5.5%` (35/632 LOC, DRY Score `87.0/100`, 3 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts` | src | 632 | - | 85.5 | 17.4 | 17.3 | 70.5 | 100.0 | **22.3** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type3` | 79.7% | `intra_file` | 11 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts:L589-598` (MatchingEngine.processLine), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts:L640-652` (MatchingEngine.processLine), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts:L674-684` (MatchingEngine.processLine) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts:L202-208` (MatchingEngine.addRestingOrder), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts:L390-396` (MatchingEngine.matchOrder) |
| `DRY-003` | `type3` | 92.2% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts:L416-422` (MatchingEngine.matchOrder), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-hydrogen-low/baseline/solution.ts:L434-440` (MatchingEngine.matchOrder) |
