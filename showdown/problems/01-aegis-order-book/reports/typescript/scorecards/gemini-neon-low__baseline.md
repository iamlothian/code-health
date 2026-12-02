# Deterministic Code Health Scorecard

- **Overall Score:** `14.7 / 100` (**Grade F**)
- **Source (`src`) Score:** `14.7 / 100` (**Grade F**)
- **Tests (`tests`) Score:** `100.0 / 100` (**Grade A**)
- **Scope:** 1 files (1 source, 0 test), 2 classes, 30 functions/methods
- **DRY / Duplication:** `11.1%` (76/683 LOC, DRY Score `65.0/100`, 11 group(s))

## File Scorecard

| File | Kind | LOC | Commits | SRP | Size | Complexity | Clean | Security | Score | Grade |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|:---:|
| `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts` | src | 683 | - | 55.9 | 11.5 | 9.7 | 46.9 | 100.0 | **14.7** | **F** |

## Duplicate Code & DRY Findings

| Group | Type | Similarity | Scope | LOC | Occurrences |
|---|---|---:|---|---:|---|
| `DRY-001` | `type2` | 100.0% | `intra_file` | 10 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L56-65` (BinaryHeap.push), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L82-91` (BinaryHeap.pop) |
| `DRY-002` | `type2` | 100.0% | `intra_file` | 9 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L445-453` (MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L461-469` (MatchingEngine.collectTriggeredStops) |
| `DRY-003` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L175-182` (MatchingEngine.removeFromLevel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L197-204` (MatchingEngine.moveToBackOfLevel) |
| `DRY-004` | `type1` | 100.0% | `intra_file` | 8 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L162-169` (MatchingEngine.appendToLevel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L205-212` (MatchingEngine.moveToBackOfLevel) |
| `DRY-005` | `type1` | 100.0% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L271-277` (MatchingEngine.canFillFok), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L666-672` (MatchingEngine.formatSideBook) |
| `DRY-006` | `type3` | 98.8% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L439-445` (MatchingEngine.collectTriggeredStops), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L455-461` (MatchingEngine.collectTriggeredStops) |
| `DRY-007` | `type3` | 91.1% | `intra_file` | 7 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L683-689` (MatchingEngine.handleBook), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L694-700` (MatchingEngine.handleStats) |
| `DRY-008` | `type2` | 100.0% | `intra_file` | 6 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L576-582` (MatchingEngine.handlePlace), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L648-653` (MatchingEngine.handleModify) |
| `DRY-009` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L362-366` (MatchingEngine.matchAndRest), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L595-599` (MatchingEngine.handleCancel) |
| `DRY-010` | `type2` | 100.0% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L322-326` (MatchingEngine.canFillFok), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L393-397` (MatchingEngine.matchAndRest) |
| `DRY-011` | `type3` | 90.2% | `intra_file` | 5 | `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L586-591` (MatchingEngine.handleCancel), `showdown/problems/01-aegis-order-book/runs/typescript/gemini-neon-low/baseline/solution.ts:L611-616` (MatchingEngine.handleModify) |
