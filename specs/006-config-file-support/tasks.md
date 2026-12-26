# Tasks: Configuration File Support for Scoring Weights & Feature Check Toggles

**Input**: Design documents from `specs/006-config-file-support/`
**Prerequisites**: `plan.md` (required), `spec.md` (required for user stories), `research.md`, `data-model.md`, `contracts/config-schema.md`, `quickstart.md`

**Tests**: Test tasks are placed **before** their corresponding implementation tasks and marked `[TDD]` (RED-GREEN-REFACTOR).

**Organization**: Tasks are grouped by user story (`US1`–`US5`) to enable independent implementation and testing of each increment.

## Task Format

```text
- [ ] [ID] [markers] [Story?] Description with exact file path
```

**Markers**:
- **[P]**: Can run in parallel (different files, no dependencies on incomplete tasks)
- **[TDD]**: Must follow RED-GREEN-REFACTOR (write test → fail → implement → pass → refactor)
- **[REVIEW]**: Pause for human review before proceeding
- **[SUBAGENT]**: Candidate for parallel subagent dispatch

**Story labels**: `[US1]`–`[US5]` map tasks to user stories from `spec.md` for traceability.

## Path Conventions

- Single project layout: `scripts/code_health.py`, `scripts/_code_health/*.py`, `skills/code-health/scripts/`, `tests/unit/`, `.code-health.toml`, `README.md`.

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: Establish verified test and self-health baselines before modifying analyzer code.

- [x] T001 Verify baseline test suite passes using `uv run --all-extras pytest -q` across `tests/unit/`
- [x] T002 Verify baseline repository self-health score is `>= 90.0` (Grade `A`) using `uv run python scripts/code_health.py scripts --no-git --fail-under 90.0`

**Execution notes**: No special discipline required. Verify baselines pass before starting Phase 2.

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: Core configuration entities, error type, and active-dimension scoring ceiling that block all user stories.

**CRITICAL**: No user story work can begin until this phase is complete.

- [x] T003 [TDD] Add frozen dataclass `FeatureChecks` in `scripts/_code_health/models.py` with all 8 high-level toggles (`git`, `dry`, `srp`, `size`, `complexity`, `clean`, `security`, `framework_rules`, all default `True`), all 24 granular toggles (`concerns`, `external_calls`, `bool_flags`, `lcom4`, `class_methods`, `class_attrs`, `module_structure`, `func_loc`, `func_params`, `nesting`, `class_loc`, `file_loc`, `cyclomatic`, `cognitive`, `returns`, `class_cc`, `docstrings`, `type_annotations`, `exceptions`, `mid_file_imports`, `micro_helpers`, `fixed_index_packing`, `test_assertions`, `ts_ignore`, all default `True`), and helper `enabled(self, check: str, dimension: str | None = None) -> bool` returning `False` if parent dimension is disabled, else the check's boolean value
- [x] T004 [TDD] Add `checks: FeatureChecks = field(default_factory=FeatureChecks)` to `RubricConfig` in `scripts/_code_health/models.py` while keeping all existing field names and defaults intact for backward compatibility
- [x] T005 [TDD] Update `DimensionScores.from_raw(raw, config)` in `scripts/_code_health/models.py` so a dimension is active only when `getattr(config, f"weight_{d}") > 0.0` AND `getattr(config.checks, d) is True`; compute the `< 75.0` worst-dimension ceiling solely over active dimensions, and return composite `100.0` (Grade `A`) when no dimensions are active
- [x] T006 [P] [TDD] Create `scripts/_code_health/config.py` with `ConfigError(ValueError)` (carrying optional `config_path: str | None`) and strict validation helpers rejecting unknown sections/keys, rejecting `bool` where `int` or `float` is expected, and rejecting `int`/`float`/`str` where `bool` is expected

**Execution notes**: Tasks marked `[TDD]` — write focused assertions/tests first, verify they fail, then implement. `T006` (`config.py`) can run in parallel with `T003`–`T005` (`models.py`).

**Checkpoint**: Foundation ready. Get human approval before starting user stories.

---

## Phase 3: User Story 1 - Project & Global Configuration Discovery & Single-Setting CLI Overrides MVP

**Goal**: Automatically discover a single config file with strict first-match-wins precedence (no merging between project and global files) and apply explicit CLI flags as single-setting overrides only.

**Independent Test**: Place distinct config files in temporary global and project directories, run CLI with and without `--config`, `--no-git`, `--no-dry`, and `--single-file`, and verify exact file selection, zero merging, exit code `2` on missing explicit `--config`, and single-setting CLI override isolation.

### Tests for User Story 1 (TDD — write first, verify FAIL)

- [x] T007 [TDD] [US1] Write US1 unit and CLI integration tests in `tests/unit/test_config.py` covering all discovery priority tiers, valid `pyproject.toml` skip when `[tool.code_health]` is absent, malformed auto-discovered `pyproject.toml` failing with exit code `2` and reporting file path + line/column, no-merge isolation between project and global configs, missing explicit `--config` exiting with code `2`, malformed TOML/JSON raising `ConfigError` with file path + location, single-setting override isolation for `--no-git`, `--no-dry`, and `--single-file`, and a lightweight timing assertion confirming average config load overhead is `< 5 ms`

### Implementation for User Story 1

- [x] T008 [US1] Implement `resolve_config_path(explicit_path, project_root, home_dir=None) -> Path | None` in `scripts/_code_health/config.py` enforcing first-match-wins precedence: (1) explicit `--config <path>` (must exist as a regular file; else raise `ConfigError`), (2) project root `.code-health.toml`, (3) project root `pyproject.toml` (skip if valid TOML omits `[tool.code_health]`; if malformed TOML syntax, raise `ConfigError` pointing to the file path and parser line/column instead of skipping), (4) project root `.code-health.json`, (5) `~/.code-health.toml`, (6) `~/.config/code-health/config.toml`, (7) `~/.code-health.json`, (8) `None` (built-in defaults)
- [x] T009 [US1] Implement `load_config(explicit_path=None, project_root=None, home_dir=None) -> RubricConfig` in `scripts/_code_health/config.py` reading only the single resolved file (zero merging between project and global files; unspecified fields fall back to built-in defaults) and supporting standalone TOML (top-level or `[tool.code_health]`), `pyproject.toml` (`[tool.code_health]`), and JSON (`.code-health.json` or explicit `*.json`)
- [x] T010 [US1] Wire `load_config(args.config, project_root=cwd)` into `main()` in `scripts/code_health.py`, re-export `ConfigError`, `FeatureChecks`, `load_config`, and `resolve_config_path` in `__all__`, delegate `_load_custom_config()` to `load_config()` for backward compatibility, and apply `--no-git`, `--no-dry`, and `--single-file` as single-setting overrides (`checks.git = False`, `checks.dry = False`, `single_file_mode = True`) without discarding any other loaded setting
- [x] T011 [US1] Update `CodeHealthRunner.__init__` in `scripts/_code_health/reporting.py` to set `self.use_git = (git_mode != "no-git") and self.cfg.checks.git` and `self.use_dry = (dry_mode != "no-dry") and self.cfg.checks.dry and self.cfg.checks.clean`

**Execution notes**: Write `T007` first and confirm failure before implementing `T008`–`T011`.

**Checkpoint**: User Story 1 (MVP) is independently functional and testable. Get human approval.

---

## Phase 4: User Story 2 - Customizing Dimension Weights with Strict Validation

**Goal**: Support custom dimension weights (`srp`, `size`, `complexity`, `clean`, `security`) with strict sum-to-`1.0` validation, actionable exit-code-`2` error output (stderr and JSON), and exclusion of inactive dimensions from the `< 75.0` worst-dimension ceiling.

**Independent Test**: Run analysis with valid custom weights, invalid sums (`0.95`, `1.10`), negative/`> 1.0` weights, unknown keys, type mismatches, and a zero-weight/disabled dimension scoring below `75.0`.

### Tests for User Story 2 (TDD — write first, verify FAIL)

- [x] T012 [TDD] [US2] Write US2 unit and CLI tests in `tests/unit/test_config.py` covering valid custom weights affecting composite scores, invalid sums (`0.95`, `1.10`), negative and `> 1.0` weights, `NaN`/non-numeric/`bool` weights, unknown sections/keys, type mismatches, exit code `2` in both console and `--format json` modes, and zero-weight / disabled dimension exclusion from the `< 75.0` worst-dimension ceiling (including all 5 dimensions disabled returning `100.0` Grade `A`)

### Implementation for User Story 2

- [x] T013 [US2] Implement strict dimension weight validation in `scripts/_code_health/config.py`: require each weight in `[weights]` (or flat `weight_*`) to be finite (`math.isfinite`), satisfy `0.0 <= w <= 1.0`, reject `bool` values, and require `abs(sum(weights) - 1.0) <= 1e-6`, raising `ConfigError` with the computed sum on mismatch
- [x] T014 [US2] Verify partial weight overrides (e.g., specifying only `[weights] srp = 0.40` without adjusting others) trigger the strict `abs(sum(weights) - 1.0) <= 1e-6` error rather than silently accepting or auto-normalizing in `scripts/_code_health/config.py`
- [x] T015 [REVIEW] [US2] Implement `ConfigError` handling in `scripts/code_health.py` `main()` returning exit code `2`, writing `Configuration error: <specific actionable message>` to `stderr` in `console`/`markdown` mode, and emitting JSON `{"status": "invalid_config", "config_path": "<path or null>", "message": "<reason>"}` to `stdout` when `--format json`

**Execution notes**: Write `T012` first and confirm failure before implementing `T013`–`T015`. `T015` carries `[REVIEW]` to confirm the exit-code-`2` error contract in both stderr and JSON modes.

**Checkpoint**: User Stories 1 and 2 are independently functional and testable. Get human approval.

---

## Phase 5: User Story 3 - Toggling High-Level Features and Granular Checks

**Goal**: Gate all 8 high-level toggles (`git`, `dry`, `srp`, `size`, `complexity`, `clean`, `security`, `framework_rules`) and all 24 granular rule checks consistently across Python AST, IR, and module-level scorers.

**Independent Test**: Run analysis on sample files containing known findings for each feature/check, disable each toggle individually, and verify only that check's findings and penalties disappear.

### Tests for User Story 3 (TDD — write first, verify FAIL)

- [x] T016 [TDD] [US3] Write US3 tests in `tests/unit/test_config.py` covering all 8 high-level toggles (`git`, `dry`, `srp`, `size`, `complexity`, `clean`, `security`, `framework_rules`) and all 24 granular toggles across Python AST and IR scorers (including verifying `checks.clean = false` suppresses DRY penalties and `checks.<dim> = false` filters framework penalties targeting that dimension)

### Implementation for User Story 3

- [x] T017 [P] [SUBAGENT] [US3] Gate all Python AST checks in `scripts/_code_health/ast_engine.py` via `self.cfg.checks.enabled(...)`: `_score_srp` (`srp`: `concerns`, `external_calls`, `bool_flags`), `_score_size` (`size`: `func_loc`, `func_params`, `nesting`), `_score_complexity` (`complexity`: `cyclomatic`, `cognitive`, `returns`), `_score_clean`/`_score_src_clean`/`_score_test_clean` (`clean`: `docstrings`, `type_annotations`, `exceptions`, `test_assertions`), `analyze_function` (`security`), and `_score_class_structure` (`lcom4`, `class_methods`, `class_attrs`, `class_loc`, `class_cc`, `docstrings`, `fixed_index_packing`)
- [x] T018 [P] [SUBAGENT] [US3] Gate all IR checks in `scripts/_code_health/ir_scorer.py` via `self.cfg.checks.enabled(...)`: `score_function` (`srp`, `size`, `complexity`, `clean`, `security`, granular checks, `profile.evaluate_function` gated on `framework_rules`, plus filtering out any `RulePenalty` whose `p.dimension` is disabled) and `score_class` (`lcom4`, `class_methods`, `class_attrs`, `class_loc`, `class_cc`, `docstrings`, `fixed_index_packing`, `profile.evaluate_class` gated on `framework_rules` and dimension filter)
- [x] T019 [P] [SUBAGENT] [US3] Gate module-level checks in `scripts/_code_health/module_engine.py` via `self.cfg.checks.enabled(...)`: `_score_module` (`file_loc`, `docstrings`, `mid_file_imports`, `micro_helpers`), `_score_module_srp` (`module_structure`, `git` + `srp`), `_score_ir_module` (`git` + `srp`, `file_loc`, `ts_ignore`, `micro_helpers`, `profile.evaluate_module` gated on `framework_rules` and dimension filter), and `analyze_with_stream` (skip local DRY run when `not (self.cfg.checks.dry and self.cfg.checks.clean)`)

**Execution notes**: Write `T016` first and confirm failure. Then `T017`, `T018`, and `T019` touch disjoint engine files and can run in parallel or be dispatched as parallel subagents.

**Checkpoint**: User Stories 1, 2, and 3 are independently functional and testable. Get human approval.

---

## Phase 6: User Story 4 - Tuning Scoring & DRY Thresholds

**Goal**: Support structured `[thresholds]` and `[dry]` sections alongside legacy flat keys with strict range validation and `dry_exclude_globs` tuple coercion.

**Independent Test**: Load equivalent structured TOML, `pyproject.toml [tool.code_health.*]`, structured JSON, and legacy flat key configs and confirm identical resolved `RubricConfig` instances and scoring behavior.

### Tests for User Story 4 (TDD — write first, verify FAIL)

- [x] T020 [TDD] [US4] Write US4 tests in `tests/unit/test_config.py` verifying equivalence across structured `.code-health.toml`, `pyproject.toml` `[tool.code_health.*]`, structured `.code-health.json`, and legacy flat keys, plus invalid `dry_exclude_globs` and out-of-range threshold error handling (exit code `2`)

### Implementation for User Story 4

- [x] T021 [US4] Implement structured `[thresholds]` and `[dry]` section normalization (accepting short aliases such as `min_tokens` and exact `dry_*` keys), legacy flat key support (`weight_*`, `dry_*`, threshold keys), `dry_exclude_globs` validation (`list[str]` coerced to `tuple[str, ...]`), and range validation (numeric thresholds `>= 0`, `dry_type3_similarity` in `[0.0, 1.0]`) in `scripts/_code_health/config.py`

**Execution notes**: Write `T020` first and confirm failure before implementing `T021`.

**Checkpoint**: User Stories 1–4 are independently functional and testable. Get human approval.

---

## Phase 7: User Story 5 - Project Default Example & Comprehensive Documentation

**Goal**: Ship a commented default `.code-health.toml` at the repository root matching built-in defaults and document every setting, weight, toggle, threshold, and CLI override rule in `README.md`.

**Independent Test**: Parse root `.code-health.toml` and assert equality with default `RubricConfig()`; verify CLI output is identical with and without `--config .code-health.toml`.

### Tests for User Story 5 (TDD — write first, verify FAIL)

- [x] T022 [TDD] [US5] Add default-parity test in `tests/unit/test_config.py` asserting `load_config(Path(".code-health.toml")) == RubricConfig()` and verifying identical CLI JSON output when run against `scripts` with and without `--config .code-health.toml`

### Implementation for User Story 5

- [x] T023 [P] [SUBAGENT] [US5] Create fully commented default `.code-health.toml` at repository root containing all `[weights]`, `[checks]`, `[thresholds]`, and `[dry]` entries matching `RubricConfig()` and `FeatureChecks()` built-in defaults verbatim (per `specs/006-config-file-support/contracts/config-schema.md`)
- [x] T024 [P] [SUBAGENT] [US5] Add comprehensive **Configuration** section to `README.md` documenting auto-discovery locations, first-match-wins precedence (no merge), supported formats (`.code-health.toml`, `pyproject.toml [tool.code_health]`, `.code-health.json`), single-setting CLI override behavior (`--no-git`, `--no-dry`, `--single-file`), complete reference tables for all 5 dimension weights (and strict sum-to-`1.0` rule), all 8 high-level toggles, all 24 granular toggles, all `[thresholds]` and `[dry]` options with default values, error exit code `2` behavior, and practical customization examples

**Execution notes**: Write `T022` first and confirm failure. Then `T023` and `T024` touch disjoint files and can run in parallel or be dispatched as parallel subagents.

**Checkpoint**: All five user stories are independently functional and documented. Get human approval.

---

## Phase 8: Polish & Cross-Cutting Concerns

**Purpose**: Mirror scripts parity, full polyglot test pass, self-health Grade A gate, and quickstart validation.

- [x] T025 Mirror all added and modified Python files from `scripts/` (`code_health.py`, `_code_health/config.py`, `_code_health/models.py`, `_code_health/ast_engine.py`, `_code_health/ir_scorer.py`, `_code_health/module_engine.py`, `_code_health/reporting.py`) byte-for-byte into `skills/code-health/scripts/`
- [x] T026 Run full polyglot test suite via `uv run --all-extras pytest -v` and confirm 100% pass (including `tests/unit/test_config.py` and `test_skill_scripts_mirror_matches_repo_scripts_byte_for_byte`)
- [x] T027 Run repository self-health check via `uv run python scripts/code_health.py scripts tests/unit/test_config.py --no-git --fail-under 90.0` and refactor any new/modified file if needed to remain Grade `A` (`>= 90.0`), re-mirroring `skills/code-health/scripts/` if any `scripts/` file changes
- [x] T028 [REVIEW] Execute remaining manual checks from `specs/006-config-file-support/quickstart.md` (strict weight sum exit code `2` in console and JSON modes, single-setting `--no-dry` override preserving custom config) and present final summary for review

**Execution notes**: All tests, mirror parity, and Grade A self-health check must pass before completing `T028`.

---

## Requirements & Success Criteria Coverage

| Spec ID | Covering Task(s) |
|---|---|
| `FR-001` | `T007`, `T008` |
| `FR-002` | `T007`, `T009` |
| `FR-003` | `T007`, `T010`, `T011` |
| `FR-004` | `T006`, `T007`, `T012`, `T013`, `T015`, `T021` |
| `FR-005` | `T012`, `T015`, `T028` |
| `FR-006` | `T012`, `T013`, `T014` |
| `FR-007` | `T005`, `T012` |
| `FR-008` | `T003`, `T011`, `T016`, `T017`, `T018`, `T019` |
| `FR-009` | `T003`, `T016`, `T017`, `T018`, `T019` |
| `FR-010` | `T009`, `T020`, `T021` |
| `FR-011` | `T006`, `T012`, `T013` |
| `FR-012` | `T020`, `T021` |
| `FR-013` | `T022`, `T023` |
| `FR-014` | `T024` |
| `SC-001` | `T007`–`T019` |
| `SC-002` | `T007`, `T012`, `T015`, `T020`, `T028` |
| `SC-003` | `T007`, `T010`, `T011`, `T028` |
| `SC-004` | `T022`, `T023` |
| `SC-005` | `T024` |

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: No dependencies — start immediately.
- **Foundational (Phase 2)**: Depends on Setup — **BLOCKS** all user stories (`T003`–`T006`).
- **User Story 1 (Phase 3, P1 — MVP)**: Depends on Phase 2.
- **User Story 2 (Phase 4, P1)**: Depends on Phase 2 (sequences after US1 on shared files `config.py`, `code_health.py`, `test_config.py`).
- **User Story 3 (Phase 5, P1)**: Depends on Phase 2 (`FeatureChecks` in `models.py`). Scorer edits `T017`, `T018`, `T019` run in parallel.
- **User Story 4 (Phase 6, P2)**: Depends on Phase 2 and US1/US2 `config.py` loader foundation.
- **User Story 5 (Phase 7, P2)**: Depends on US1–US4 schema; `T023` (`.code-health.toml`) and `T024` (`README.md`) run in parallel.
- **Polish (Phase 8)**: Depends on all user stories being complete.

### Within Each User Story

1. `[TDD]` test tasks MUST be written and confirmed FAIL before implementation.
2. Core model/validation logic before CLI integration.
3. `[REVIEW]` tasks pause for human review.
4. Story checkpoint approved before moving to next priority.

### Parallel Opportunities

- **Phase 2**: `T006` (`config.py`) alongside `T003`–`T005` (`models.py`).
- **Phase 5 (US3)**: `T017` (`ast_engine.py`), `T018` (`ir_scorer.py`), and `T019` (`module_engine.py`) (`[P] [SUBAGENT]`).
- **Phase 7 (US5)**: `T023` (`.code-health.toml`) and `T024` (`README.md`) (`[P] [SUBAGENT]`).

---

## Superpowers Execution

### Execution Discipline by Marker

- **[TDD]**: Follow RED-GREEN-REFACTOR. Write test → run (must fail) → implement → run (must pass) → refactor if needed.
- **[SUBAGENT]**: Dispatch to a parallel subagent when available; otherwise implement sequentially in the current session.
- **[REVIEW]**: Pause execution. Present completed work to user. Wait for explicit approval before continuing.
- **[P]**: Execute independent tasks in parallel where possible.

### Checkpoint Protocol

At every phase boundary:
1. Summarize what was completed in this phase.
2. Run applicable tests.
3. Report test results.
4. Ask user: "Phase [N] complete. Proceed to Phase [N+1]?"
5. Only continue after explicit user approval.

---

## Notes

- Zero runtime dependencies: use only Python 3.11+ stdlib (`tomllib`, `json`, `pathlib`, `dataclasses`, `math`).
- Keep functions concise and cohesive to preserve Grade `A` (`>= 90.0`) self-health across every new and modified module.
- Always mirror changes in `scripts/**/*.py` byte-for-byte into `skills/code-health/scripts/` before running the final test suite.
