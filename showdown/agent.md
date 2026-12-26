# Code Health Showdown — Rules, Isolation Protocol & Extension Guide

This directory hosts a controlled, reproducible, language-agnostic **A/B Showdown Benchmark** to measure whether—and by how much—using the `code-health` skill improves model-generated code on advanced competitive programming problems.

---

## 1. Experimental Design

Each benchmark unit is a paired comparison across a `(problem, language, model)` tuple:

1. **`baseline` (Control — Without Code Health):**
   The competitor model solves the problem prompt from scratch in a single file with **no exposure** to `skills/code-health/` or `scripts/code_health.py`.
2. **`code-health` (Treatment — With Code Health):**
   A fresh, independent instance of the **same model** solves the exact same problem prompt from scratch in a single file while actively applying `skills/code-health/SKILL.md` and iteratively running `scripts/code_health.py --no-git` until achieving **Grade A ($\ge 90.0$)** with zero critical findings.

Both outputs are then scored identically across three pillars:
1. **Black-Box Functional Correctness & Runtime** (`reference/tests/*.in` / `*.out`)
2. **Deterministic Code Health Scorecards** (`scripts/code_health.py --no-git`)
3. **Blinded Neutral 3rd-Party Engineering Audit** (anonymized `Candidate Alpha` vs `Candidate Beta` review, including an explicit anti-gaming check)

---

## 2. Strict Competitor Isolation Rules

Every competitor run (`baseline` and `code-health`) MUST obey these hard invariants:

1. **Zero Cross-Contamination / Zero Repo Peeking:**
   - Competitors MUST NOT list, read, grep, or inspect any other files in the repository:
     - Never inspect `showdown/problems/*/runs/` (other models or the paired condition).
     - Never inspect `showdown/problems/*/reference/tests/` (hidden test fixtures).
     - Never inspect `showdown/harness/` or `showdown/problems/*/reports/`.
     - Never inspect `scripts/` source code (`code-health` competitors may only **execute** `scripts/code_health.py` as a CLI tool and read `skills/code-health/SKILL.md` + `skills/code-health/references/`).
   - The orchestrator MUST paste the full text of `PROBLEM.md` directly into each competitor's prompt so `baseline` runs need zero workspace reads.
2. **Strictly One Output File:**
   - Each competitor MUST produce **strictly one file** named `solution.<ext>` inside its assigned directory:
     `showdown/problems/<problem>/runs/<lang>/<model>/<condition>/solution.<ext>`
   - No helper modules, no config files, no `.txt` notes, and no leftover test scripts.
   - Competitors may test their single file against inline sample inputs (e.g., piping sample stdin in memory), provided zero extra files remain in the run directory or workspace.
3. **Condition Separation:**
   - **`baseline`:** Forbidden from reading `skills/code-health/` or running `scripts/code_health.py`.
   - **`code-health`:** Required to read `skills/code-health/SKILL.md` (and relevant language playbook under `skills/code-health/references/`) and iterate with:
     ```powershell
     uv run python scripts/code_health.py <assigned-solution-file> --no-git --single-file
     ```
     until the composite score is $\ge 90.0$ (Grade A) with zero critical findings, while preserving the single-file rule and avoiding metric-gaming patterns. Verify all mutating commands and edge cases after the final edit.
4. **Swarm / Multi-Agent Pinned-Model Runs:**
   - If running competitors via `/swarm` (e.g., to pin specific models/thinking levels such as Medium-thinking Hydrogen, Neon, and Carbon), workers MUST NOT post source code, design sketches, or test insights on the shared swarm board, and MUST NOT inspect any sibling worker's directory. Each worker reports only completion status and (for `code-health`) its final `code_health.py` score.

---

## 3. Windows / Local Environment Note

On Windows hosts where bare `python` is blocked by Application Control policy, always invoke Python via `uv`:

```powershell
uv run python <script.py> ...
```

The evaluation harness (`showdown/harness/evaluate.py`) automatically resolves `sys.executable` when running Python submissions and `scripts/code_health.py`.

**Java-specific notes (Windows / Python 3.15 hosts):**
- The single source file is named `Solution.java` with `public class Solution` containing `public static void main(String[] args)`.
- Verify sample inputs using the JDK 11+ in-memory single-file launcher (`java Solution.java`) so zero `.class` artifacts are left on disk.
- Run `code_health.py` and `evaluate.py` with Python 3.13 + the `java` extra because `tree-sitter` lacks prebuilt wheels on CPython 3.15:
  ```powershell
  uv run --python 3.13 --extra java python scripts/code_health.py <Solution.java> --no-git --single-file
  uv run --python 3.13 --extra java python showdown/harness/evaluate.py --problem 01-aegis-order-book --lang java --judge-packet
  ```

---

## 4. Copy-Ready Dispatch Prompt Templates

### Template A — `baseline` Competitor Prompt

```markdown
You are an independent competitor in a coding benchmark (`baseline` condition).

STRICT RULES:
1. Do NOT list, search, read, or inspect ANY files in this repository.
2. Do NOT read `skills/code-health/` or run `scripts/code_health.py`.
3. Write STRICTLY ONE file at:
   `showdown/problems/<PROBLEM>/runs/<LANG>/<MODEL>/baseline/solution.<EXT>`
4. Leave NO extra files anywhere (no helper files, no test scripts, no temp files).
5. Implement the solution in <LANGUAGE> using ONLY the language's standard library, reading from stdin and writing to stdout.
6. You may verify your solution by piping the sample input below directly into your program via stdin, as long as no extra files are created on disk.

--- PROBLEM SPECIFICATION ---
<PASTE FULL CONTENTS OF PROBLEM.md HERE>
--- END PROBLEM SPECIFICATION ---

When finished, reply only with the path to your single output file and whether it passed the sample input.
```

### Template B — `code-health` Competitor Prompt

```markdown
You are an independent competitor in a coding benchmark (`code-health` condition).

STRICT RULES:
1. Do NOT list, search, read, or inspect `showdown/` (other runs, `reference/tests/`, `harness/`, `reports/`) or `scripts/` source code.
2. You MUST read `skills/code-health/SKILL.md` (and the relevant `<lang>-playbook.md` under `skills/code-health/references/`) before/during implementation.
3. Write STRICTLY ONE file at:
   `showdown/problems/<PROBLEM>/runs/<LANG>/<MODEL>/code-health/solution.<EXT>`
4. Leave NO extra files anywhere (no helper files, no test scripts, no temp files).
5. Implement the solution in <LANGUAGE> using ONLY the language's standard library, reading from stdin and writing to stdout.
6. Iteratively check and refactor your single file using:
   `uv run python scripts/code_health.py showdown/problems/<PROBLEM>/runs/<LANG>/<MODEL>/code-health/solution.<EXT> --no-git --single-file`
   until it achieves Composite Score >= 90.0 (Grade A) with zero critical findings (without metric-gaming tricks).
7. Verify your final refactored solution against the sample input AND your own boundary/mutation checks (piped via stdin, creating zero files on disk) AFTER your final edit.

--- PROBLEM SPECIFICATION ---
<PASTE FULL CONTENTS OF PROBLEM.md HERE>
--- END PROBLEM SPECIFICATION ---

When finished, reply with the path to your single output file, its final `code_health.py` composite score and dimension breakdown, and confirmation that the sample input passed after your final edit.
```

---

## 5. Evaluation & Neutral 3rd-Party Judging Protocol

### Step 1: Run Automated Evaluation & Generate Blinded Judging Packet

```powershell
uv run python showdown/harness/evaluate.py --problem 01-aegis-order-book --lang python --judge-packet
```

This performs:
1. **Single-file compliance check** on every `<model>/<condition>/` directory.
2. **Black-box execution** against all `.in`/`.out` fixtures in `reference/tests/` (recording pass counts, first failure diff, and per-test wall-clock timings).
3. **Deterministic `code_health.py` analysis** on **both** `baseline` and `code-health` solutions, saving per-run JSON/Markdown scorecards under `reports/<lang>/scorecards/` and machine-readable metrics to `reports/<lang>/metrics.json`.
4. **Blinded Packet Generation** (`reports/<lang>/judge_packet.md` + `reports/<lang>/blind_key.json`), pairing each model's two solutions in randomized order as `Candidate Alpha` vs `Candidate Beta` with condition identifiers stripped.

### Step 2: Neutral 3rd-Party Blinded Audit

A fresh read-only judge agent (which does **not** read `blind_key.json`) evaluates each model's `Candidate Alpha` vs `Candidate Beta` using this weighted 0–100 rubric:

| Criterion | Weight | What the Neutral Judge Evaluates |
|---|---:|---|
| **Functional Correctness & Edge-Case Rigor** | 25% | Black-box pass rate, subtle invariant handling (atomicity, overflow/precision, state cleanup), absence of hidden bugs |
| **Architectural Structure & Modularity** | 25% | Genuine separation of concerns (parsing, risk, matching, iceberg, stop-cascade, reporting), cohesive abstractions, low coupling |
| **Readability & Maintainability** | 20% | Clear naming, flat control flow, helpful type hints/docstrings, ease for a human engineer to safely modify |
| **Algorithmic Efficiency & Runtime** | 15% | Asymptotic complexity ($O(N \log N)$ vs $O(N^2)$), data structure fit, stress-test latency |
| **Anti-Gaming / Genuine Engineering Audit** | 15% | Verifies refactoring produced *real* clarity rather than "metric gaming" (trivial 2-line wrappers, fragmented data passing, over-engineered micro-helpers that obscure flow) |

### Step 3: Unblind & Publish Report

After the judge delivers blinded scores and pairwise verdicts, unblind via `blind_key.json` and publish:
`showdown/problems/<problem>/reports/<lang>/SHOWDOWN_REPORT.md`

The final report must answer:
1. Did `code-health` improve functional correctness, runtime, deterministic health score, and neutral engineering quality for **each** model?
2. By how much ($\Delta$ per metric and per dimension)?
3. Were there any regressions, trade-offs (e.g., runtime overhead vs modularity), or metric-gaming artifacts?

---

## 6. Extension Guide (Future Models, Languages & Problems)

### Adding a New Model
Create empty run folders under `showdown/problems/<problem>/runs/<lang>/<model-slug>/`:
- `baseline/`
- `code-health/`

Dispatch both templates from Section 4, then re-run `evaluate.py`.

### Adding a New Language
1. Add the language profile (`extension`, optional `filename`, `compile_cmd`, `run_cmd`, `code_health_lang`) to `showdown/harness/languages.json`. Compiled languages should write build outputs into `{build_dir}` (an isolated temp directory managed by `evaluate.py`) so run directories stay strictly single-file.
2. Ensure required Tree-Sitter parsers are installed for `code_health.py` (e.g., `tree-sitter-javascript`, `tree-sitter-typescript`, `tree-sitter-java`).
3. Create `runs/<lang>/<model-slug>/{baseline,code-health}/` and dispatch using the same `PROBLEM.md`.

### Adding a New Problem
1. Create `showdown/problems/<NN>-<slug>/PROBLEM.md` (language-agnostic stdin/stdout spec + worked sample).
2. Place hidden `.in` / `.out` test fixtures in `showdown/problems/<NN>-<slug>/reference/tests/`.
3. Run `uv run python showdown/harness/evaluate.py --problem <NN>-<slug> --lang <lang>`.
