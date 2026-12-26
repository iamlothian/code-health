# Research: Configuration File Support for Scoring Weights & Feature Check Toggles

**Feature**: `006-config-file-support`  
**Date**: 2026-12-25  
**Spec**: [spec.md](./spec.md)

## 1. Config File Formats & Parsing

- **Decision**: Support TOML as the primary format (`.code-health.toml` and `pyproject.toml` under `[tool.code_health]`) with JSON as a fallback (`.code-health.json`), parsed exclusively with Python 3.11+ standard library modules (`tomllib` and `json`).
- **Rationale**: `pyproject.toml` requires Python 3.11+ and `py-code-health` has zero runtime dependencies (`dependencies = []`). Using `tomllib` and `json` avoids introducing YAML/third-party parsers while aligning with the existing `_parse_config_text` convention in `scripts/code_health.py`.
- **Alternatives considered**:
  - *YAML (`.code-health.yml`)*: Rejected because PyYAML is not in the stdlib and would violate the zero-dependency constraint.
  - *TOML only*: Rejected because JSON fallback is explicitly requested and already supported by the existing `--config` loader and tests.
  - *JSON only*: Rejected because TOML supports comments (needed for the self-documenting root `.code-health.toml` example) and integrates naturally with `pyproject.toml`.

## 2. Discovery Order & Precedence (First-Match Wins)

- **Decision**: Resolve at most one configuration file using strict first-match-wins precedence:
  1. Explicit `--config <path>` (must exist; missing file raises `ConfigError` -> exit code `2`).
  2. Project root (`cwd`): `.code-health.toml` → `pyproject.toml` (only if `[tool.code_health]` table is present) → `.code-health.json`.
  3. Global user home directory (`Path.home()`): `~/.code-health.toml` → `~/.config/code-health/config.toml` → `~/.code-health.json`.
  4. Built-in `RubricConfig()` defaults when no file matches.
  Unspecified keys in the selected file fall back to built-in defaults with zero merging between project and global files.
- **Rationale**: Explicitly confirmed by the user. First-match-wins makes configuration deterministic and reproducible across developer machines and CI environments—a repository's config is never silently altered by a developer's global home file. Checking `[tool.code_health]` before selecting `pyproject.toml` prevents unrelated Python project manifests from shadowing `.code-health.json` or global user configs.
- **Alternatives considered**:
  - *Layered merging (defaults < global < project)*: Rejected per user decision; harder to reason about and can cause CI vs. local drift.
  - *Directory upward walk to git root*: Considered, but anchoring project-root discovery to `cwd` matches the CLI's existing target/repo-root behavior (`cwd = Path.cwd()`).

## 3. Single-Setting CLI Overrides

- **Decision**: Apply explicit CLI flags (`--no-git`, `--no-dry`, `--single-file`) as targeted single-setting overrides on top of the loaded `RubricConfig`:
  - `--no-git` overrides only `checks.git = False`
  - `--no-dry` overrides only `checks.dry = False`
  - `--single-file` overrides only `single_file_mode = True`
  All other weights, toggles, and thresholds from the loaded configuration file remain unchanged.
- **Rationale**: Explicitly requested by the user so ad-hoc CLI flags (e.g., running `--no-dry` for a fast local check) never discard custom project weights or disabled rules.
- **Alternatives considered**:
  - *CLI flags forcing fallback to default config*: Rejected explicitly by user requirement.

## 4. Strict Weight & Schema Validation

- **Decision**:
  - Validate that all five dimension weights (`srp`, `size`, `complexity`, `clean`, `security`) are finite numbers (`int`/`float`, rejecting `bool`) in `[0.0, 1.0]` and sum strictly to `1.0` (`abs(total - 1.0) <= 1e-6`).
  - Reject unknown top-level sections, unknown keys, and type mismatches (rejecting `bool` for numeric fields and numeric/string values for boolean toggles; requiring `list[str]` for `dry_exclude_globs`).
  - Raise `ConfigError(ValueError)` on any failure; the CLI exits with code `2`, emitting a human-readable message to `stderr` or a structured JSON error payload (`{"status": "invalid_config", "message": ...}`) to `stdout` when `--format json`.
- **Rationale**: Strict validation prevents silent typos (e.g., `docstrngs = false`) and mathematically skewed composites. Exit code `2` matches the analyzer's existing configuration/environment error convention (see `MissingNativeParserError` in `scripts/code_health.py`).
- **Alternatives considered**:
  - *Auto-normalizing weights to sum to 1.0*: Rejected per user decision in favor of strict sum-to-`1.0` validation.
  - *Ignoring unknown keys with a warning*: Rejected because silent ignores hide misconfigurations in CI quality gates.

## 5. Worst-Dimension Ceiling & Disabled Dimensions

- **Decision**: In `DimensionScores.from_raw(raw, config)`, exclude any dimension where `weight == 0.0` OR `getattr(config.checks, dim_name) is False` from the `< 75.0` worst-dimension ceiling. If all five dimensions are toggled off in `[checks]`, return `100.0` (Grade `A`) cleanly.
- **Rationale**: If a user explicitly disables a dimension or sets its weight to `0.0`, an unfixed finding in that dimension must not cap the composite score at `79.5` or `min_dim + 5.0`.
- **Alternatives considered**:
  - *Applying the ceiling unconditionally to all 5 dimensions*: Rejected because disabling a dimension or zeroing its weight would appear broken to users.

## 6. Module Boundaries, Self-Health & Skill Mirror Parity

- **Decision**:
  - Extract config discovery, parsing, normalization, and validation into a dedicated `scripts/_code_health/config.py` module.
  - Keep `scripts/code_health.py` concise and backward-compatible by delegating `_load_custom_config()` to `load_config()`.
  - Mirror every added/modified Python file under `scripts/` byte-for-byte into `skills/code-health/scripts/`.
- **Rationale**: Preserves SRP, keeps every file under the repository's Grade A (`>= 90.0`) self-health gate, and satisfies `test_skill_scripts_mirror_matches_repo_scripts_byte_for_byte`.
- **Alternatives considered**:
  - *Inlining config parsing/validation inside `scripts/code_health.py`*: Rejected because it would bloat the CLI entry point and reduce SRP/Size scores.
