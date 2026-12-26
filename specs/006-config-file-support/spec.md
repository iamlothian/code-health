# Feature Specification: Configuration File Support for Scoring Weights & Feature Check Toggles

**Feature Branch**: `add_config_file_support`
**Created**: 2026-12-25
**Status**: Draft
**Input**: User description: "I want to be able to configure the default weights and toggle features checks on and off using a config file. So i can customize it to fit my project neededs. The config file may been in the root of my project or globally in my user directory. The project should contain its own default setting as an example and the readme.md should contain a detail description of the setting and weights available to tweek. Explicit CLI flags (--no-git, --no-dry, --single-file) should only override the particular setting in the config not the whole config."

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Project & Global Configuration Discovery (Priority: P1)

As a developer running code health analysis across multiple repositories, I want the analyzer to automatically discover my configuration file from either the current project root or my global user directory, while honoring an explicit `--config` path when provided. I also want individual command-line flags (such as `--no-git`, `--no-dry`, or `--single-file`) to override only their specific corresponding setting without discarding the rest of my loaded configuration.

**Why this priority**: Automatic, predictable discovery and safe single-setting CLI overrides are the foundation for making custom weights and check toggles practical in day-to-day workflows and CI pipelines.

**Independent Test**: Place distinct configuration files in a temporary global home directory and project directory, run analysis with and without `--config` and individual CLI flags, and verify that the expected single configuration file is selected and that CLI flags affect only their corresponding setting.

**Acceptance Scenarios**:

1. **Given** no `--config` flag is passed and `.code-health.toml` exists in the project root, **When** analysis runs, **Then** the analyzer loads the project-root `.code-health.toml` and ignores any global configuration file.
2. **Given** both a project-root config and a global user-directory config exist, **When** analysis runs, **Then** first-match-wins precedence selects only the project-root config with zero merging from the global file (any unspecified setting falls back to built-in defaults, not the global file).
3. **Given** no project-root `.code-health.toml` exists, a `pyproject.toml` exists in the project root without a `[tool.code_health]` section, and `.code-health.json` exists in the project root, **When** analysis runs, **Then** `pyproject.toml` is skipped and `.code-health.json` is selected.
4. **Given** no project-root configuration exists, **When** analysis runs, **Then** the analyzer checks the global user directory in order (`~/.code-health.toml`, `~/.config/code-health/config.toml`, `~/.code-health.json`) and loads the first match, or uses built-in defaults if none exists.
5. **Given** a project-root config sets custom dimension weights, enables `git` and `dry`, and disables `docstrings`, **When** the user runs analysis with `--no-dry`, **Then** only duplicate-code detection is disabled for that run while the custom weights, `git` setting, and disabled `docstrings` toggle from the config remain active.
6. **Given** the user passes `--config <path>` pointing to a file that does not exist, **When** analysis runs, **Then** the analyzer fails immediately with a clear error message and exit code `2`.

---

### User Story 2 - Customizing Dimension Weights with Strict Validation (Priority: P1)

As a project maintainer, I want to customize the relative weights of the five scoring dimensions (`srp`, `size`, `complexity`, `clean`, `security`) in my configuration file, and I want invalid configurations (such as weights that do not sum to `1.0`, negative values, unknown keys, or wrong value types) to fail fast with clear error messages so misconfigurations never silently produce misleading scores.

**Why this priority**: Silent acceptance of misconfigured weights or typos would corrupt quality gates and CI pass/fail decisions.

**Independent Test**: Run analysis with valid custom weights (confirming composite scores reflect the new weighting), with weights summing to `0.95` or `1.10`, with negative weights, with an unknown key, and with a zero-weight dimension that scores below `75.0`.

**Acceptance Scenarios**:

1. **Given** a config specifies valid non-negative weights for `srp`, `size`, `complexity`, `clean`, and `security` that sum to `1.0` (e.g., `0.40, 0.20, 0.20, 0.10, 0.10`), **When** analysis runs, **Then** composite scores are calculated using those exact weights.
2. **Given** a config specifies weights whose sum differs from `1.0` beyond floating-point tolerance (e.g., `0.95` or `1.10`), **When** analysis runs, **Then** the analyzer exits with code `2` and reports the invalid weight sum in human-readable stderr or structured JSON output (when JSON format is requested).
3. **Given** a config specifies any negative weight, a weight greater than `1.0`, an unknown setting key, or a value of the wrong type, **When** analysis runs, **Then** the analyzer exits with code `2` with an explicit validation error describing the offending setting.
4. **Given** a dimension has a configured weight of `0.0` (or is toggled off in checks) and its raw score is below `75.0`, **When** the composite score is computed, **Then** that inactive dimension is excluded from the worst-dimension score ceiling (`< 75.0`) so it does not artificially cap the composite score.

---

### User Story 3 - Toggling High-Level Features and Granular Checks (Priority: P1)

As a developer adopting code health checks incrementally or working in a repo with different conventions, I want to turn both high-level analysis features/dimensions and individual granular checks on or off via my configuration file, with consistent behavior across all supported languages.

**Why this priority**: Projects routinely need to disable specific noisy checks (for example, `docstrings`, `git`, `dry`, or `micro_helpers`) without turning off the entire analyzer.

**Independent Test**: Run analysis on sample files containing known findings across each high-level feature and granular check, toggle each check off individually in a config file, and confirm that the corresponding penalty and findings disappear while unrelated checks continue reporting normally.

**Acceptance Scenarios**:

1. **Given** a config sets `git = false` under `[checks]`, **When** analysis runs without `--no-git`, **Then** Git history analysis is skipped and no Git churn/coupling/divergent-change findings or penalties are produced.
2. **Given** a config sets `dry = false` under `[checks]`, **When** analysis runs without `--no-dry`, **Then** duplicate-code clone detection is skipped and DRY findings/penalties are omitted.
3. **Given** a config disables a whole dimension (e.g., `srp = false`, `size = false`, `complexity = false`, `clean = false`, or `security = false`), **When** analysis runs, **Then** all checks belonging to that dimension are skipped (including any framework rules targeting that dimension), its score remains `100.0`, and it is excluded from the worst-dimension ceiling.
4. **Given** a config disables `framework_rules = false`, **When** analysis runs on framework-specific code (e.g., UI or Spring Boot), **Then** framework-specific rule penalties are skipped while core dimension checks remain active.
5. **Given** a config disables any granular check (`concerns`, `external_calls`, `bool_flags`, `lcom4`, `class_methods`, `class_attrs`, `module_structure`, `func_loc`, `func_params`, `nesting`, `class_loc`, `file_loc`, `cyclomatic`, `cognitive`, `returns`, `class_cc`, `docstrings`, `type_annotations`, `exceptions`, `mid_file_imports`, `micro_helpers`, `fixed_index_packing`, `test_assertions`, `ts_ignore`), **When** analysis runs across Python or native-parsed languages, **Then** only that specific check's penalties and findings are suppressed.

---

### User Story 4 - Tuning Scoring & DRY Thresholds (Priority: P2)

As a team lead, I want to tune scoring thresholds and duplicate-code detection settings in the same configuration file using clean structured sections (`[weights]`, `[checks]`, `[thresholds]`, `[dry]`)—while keeping backward compatibility with existing flat configuration keys—so I can adapt strictness to my team's standards without breaking existing configs.

**Why this priority**: Teams customizing weights and toggles commonly need to adjust thresholds like ideal function length, complexity caps, or DRY minimum tokens alongside them.

**Independent Test**: Load equivalent structured TOML, `pyproject.toml` `[tool.code_health.*]`, structured JSON, and legacy flat key configuration files and verify they produce identical resolved settings and scoring behavior.

**Acceptance Scenarios**:

1. **Given** a config uses structured `[weights]`, `[checks]`, `[thresholds]`, and `[dry]` sections in `.code-health.toml`, `.code-health.json`, or nested under `[tool.code_health]` in `pyproject.toml`, **When** analysis runs, **Then** all configured weights, toggles, thresholds, and DRY parameters are applied accurately.
2. **Given** an existing config uses legacy flat keys (e.g., `dry_min_tokens = 50`, `dry_exclude_globs = ["worker.py"]`, `weight_srp = 0.30`), **When** analysis runs, **Then** those settings continue to be accepted and honored identically to prior behavior.

---

### User Story 5 - Project Default Example & Comprehensive Documentation (Priority: P2)

As a new user, I want the repository root to include a commented default `.code-health.toml` reflecting all built-in defaults (acting as both the project's live configuration and a copyable example), and I want `README.md` to clearly document every available weight, toggle, threshold, DRY setting, discovery location, precedence rule, and CLI override behavior.

**Why this priority**: Users cannot effectively customize weights and toggles without a complete, accurate reference and a working copy-paste starter file.

**Independent Test**: Parse the repository root `.code-health.toml` and confirm it loads without errors and matches every built-in default value; review `README.md` to confirm every configurable weight, check toggle, threshold, and DRY option is documented with its default value and meaning.

**Acceptance Scenarios**:

1. **Given** a fresh checkout of the repository, **When** a user inspects the root `.code-health.toml`, **Then** it contains commented sections for `[weights]`, `[checks]`, `[thresholds]`, and `[dry]` whose values match the analyzer's built-in defaults.
2. **Given** a user runs analysis against the repository with and without `--config .code-health.toml`, **When** comparing the resulting scorecards, **Then** both runs produce identical scores and findings.
3. **Given** a user reads `README.md`, **When** looking up how to customize settings, **Then** they find discovery order, first-match-wins precedence, supported file formats, per-setting CLI override semantics, complete reference tables for all weights, feature/check toggles, thresholds, and DRY options, and practical customization examples.

---

### Edge Cases

- **`pyproject.toml` without `[tool.code_health]` vs. malformed `pyproject.toml`**: A syntactically valid `pyproject.toml` without a `[tool.code_health]` section must be skipped during project-root discovery so fallback continues to `.code-health.json` or the global user directory. If `pyproject.toml` exists with malformed TOML syntax, discovery MUST NOT skip it silently—it must fail immediately with exit code `2` and a clear error message pointing to the file path and error location (line/column).
- **Malformed TOML or JSON**: Syntax errors in a discovered or explicit configuration file must fail immediately with exit code `2` and a clear error message naming the file.
- **Unknown keys or typos**: Unrecognized section names or setting keys must be rejected with exit code `2` rather than silently ignored.
- **Type mismatches**: Non-boolean values for check toggles, boolean values where numbers are expected, or non-list values for `dry_exclude_globs` must be rejected with exit code `2`.
- **Single-setting CLI override isolation**: Passing `--no-git`, `--no-dry`, or `--single-file` overrides only that single corresponding setting (`checks.git = false`, `checks.dry = false`, or `single_file_mode = true`) while leaving every other value from the loaded config file untouched.
- **Dimension disabled vs. weight zero**: When `checks.<dim> = false`, the dimension's checks are skipped and its score stays `100.0`; when `weight == 0.0` (with checks enabled), checks may still run and report findings, but the dimension contributes `0%` to the composite score. In both cases, the dimension is excluded from the `< 75.0` worst-dimension ceiling.
- **All five dimensions disabled or zero-weight**: Strict weight validation already forbids all-zero weights (sum must equal `1.0`). If all dimensions are toggled off in `[checks]`, the composite score should be `100.0` (Grade `A`) without raising a division or empty-sequence error.
- **Missing explicit `--config` path**: Always fails with exit code `2` rather than silently falling back to project or global configs.
- **Global config with project-root config present**: Project-root config completely shadows the global config (first-match-wins); no partial inheritance occurs between the two files.
- **JSON error reporting**: When `--format json` is active and configuration loading/validation fails, the analyzer emits a structured JSON error payload on stdout and exits with code `2`.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: System MUST automatically discover configuration files using strict first-match-wins precedence:
  1. Explicit `--config <path>` argument
  2. Project root (current working directory): `.code-health.toml`, then `pyproject.toml` (only if `[tool.code_health]` is present), then `.code-health.json`
  3. Global user home directory: `~/.code-health.toml`, then `~/.config/code-health/config.toml`, then `~/.code-health.json`
  4. Built-in defaults when no configuration file matches
- **FR-002**: System MUST NOT merge settings between project-root and global configuration files; unspecified settings in the selected file MUST fall back to built-in defaults.
- **FR-003**: System MUST treat explicit CLI flags (`--no-git`, `--no-dry`, `--single-file`) as single-setting overrides that change only their respective setting in the loaded configuration while preserving all other configured weights, toggles, and thresholds.
- **FR-004**: System MUST fail with exit code `2` and a clear error message (pointing to the offending file path and line/column for syntax errors) if an explicit `--config` file does not exist, if a selected file or auto-discovered `pyproject.toml` contains invalid TOML/JSON syntax, if unknown keys are present, or if any setting has an invalid type or out-of-range value (numeric thresholds MUST be `>= 0` and `dry_type3_similarity` MUST be in `[0.0, 1.0]`).
- **FR-005**: System MUST emit a structured JSON error payload when configuration loading or validation fails under JSON output mode, and write the error message to standard error under console/markdown output modes.
- **FR-006**: System MUST allow configuring the five dimension weights (`srp`, `size`, `complexity`, `clean`, `security`) and MUST strictly validate that each weight is a finite number in `[0.0, 1.0]` and that the five weights sum to `1.0` (within `1e-6` tolerance).
- **FR-007**: System MUST exclude any dimension whose weight is `0.0` or whose dimension toggle is disabled (`false`) from the `< 75.0` worst-dimension ceiling calculation.
- **FR-008**: System MUST support toggling high-level features and dimensions (`git`, `dry`, `srp`, `size`, `complexity`, `clean`, `security`, `framework_rules`) on/off, with parent dimension toggles disabling all child checks and framework penalties targeting that dimension.
- **FR-009**: System MUST support toggling granular rule checks on/off consistently across Python and native-parsed languages: `concerns`, `external_calls`, `bool_flags`, `lcom4`, `class_methods`, `class_attrs`, `module_structure`, `func_loc`, `func_params`, `nesting`, `class_loc`, `file_loc`, `cyclomatic`, `cognitive`, `returns`, `class_cc`, `docstrings`, `type_annotations`, `exceptions`, `mid_file_imports`, `micro_helpers`, `fixed_index_packing`, `test_assertions`, and `ts_ignore`.
- **FR-010**: System MUST support both structured configuration sections (`[weights]`, `[checks]`, `[thresholds]`, `[dry]` at top level in `.code-health.toml`/`.code-health.json` or under `[tool.code_health]` in `pyproject.toml`) and legacy flat configuration keys for backward compatibility.
- **FR-011**: System MUST validate that boolean values are rejected for numeric fields and that numeric values are rejected for boolean toggle fields.
- **FR-012**: System MUST treat `dry_exclude_globs` as a list of string patterns coerced safely for downstream duplicate-code filtering.
- **FR-013**: Repository MUST include a fully commented default `.code-health.toml` at the repository root containing all built-in defaults across `[weights]`, `[checks]`, `[thresholds]`, and `[dry]`, matching built-in defaults exactly.
- **FR-014**: `README.md` MUST contain a detailed Configuration section documenting auto-discovery locations, first-match-wins precedence, supported formats, single-setting CLI override behavior, all dimension weights, all high-level and granular check toggles, all thresholds and DRY options with default values, and customization examples.

### Key Entities

- **Configuration Source**: The single resolved file (or built-in default fallback) selected according to first-match-wins precedence (`--config` > project root > global user home > defaults).
- **Dimension Weight Profile**: The five non-negative weights (`srp`, `size`, `complexity`, `clean`, `security`) summing strictly to `1.0` that govern composite score calculation.
- **Feature Check Policy**: The set of boolean toggles controlling high-level pipeline features (`git`, `dry`), dimensions (`srp`, `size`, `complexity`, `clean`, `security`), framework rules (`framework_rules`), and all 24 granular rule checks.
- **Threshold & DRY Policy**: Numeric limits and pattern exclusions governing ideal/mid size, complexity, SRP/git limits, single-file mode, and duplicate-code clone detection.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: Users can customize scoring weights and check toggles in a project-root or global config file and observe the updated scorecard output on the first run with zero code changes.
- **SC-002**: 100% of tested invalid configurations (missing explicit config path, malformed TOML/JSON, unknown keys, type mismatches, negative weights, weight sums differing from `1.0`) exit with code `2` and an actionable error message.
- **SC-003**: Passing `--no-git`, `--no-dry`, or `--single-file` alters strictly 1 setting in the active configuration while preserving 100% of all other configured values.
- **SC-004**: Running analysis against the repository with the root `.code-health.toml` auto-discovered produces results 100% identical to running with built-in defaults.
- **SC-005**: 100% of configurable weights, feature toggles, granular checks, thresholds, and DRY parameters are documented in `README.md` with their default values and effects.

## Assumptions

- Users are running on Python 3.11+ environments where built-in TOML and JSON parsing are available with zero additional runtime dependencies.
- Project-root discovery is anchored to the current working directory from which the CLI is invoked.
- Existing `pyproject.toml` files without a `[tool.code_health]` section are common in Python projects and must not prevent discovery of `.code-health.json` or global configs.
- Legacy flat configuration keys remain supported so existing automated tests and user scripts continue to work unchanged.
- The existing repository quality standard (overall self-health Grade A, score >= 90.0) and skill script mirror parity remain mandatory during implementation.

## Brainstorm Log

<!--
  This section records insights from /speckit.superspec.brainstorm sessions.
  Each entry is dated and summarizes what was discovered and decided.
  Do not edit manually — this is maintained by the brainstorm command.
-->
