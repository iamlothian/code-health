# Implementation Plan: Configuration File Support for Scoring Weights & Feature Check Toggles

**Branch**: `add_config_file_support` | **Date**: 2026-12-25 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `/specs/006-config-file-support/spec.md`

## Summary

Add zero-dependency configuration file support to `py-code-health` so users can customize the five dimension weights (strictly validated to sum to `1.0`), toggle all 8 high-level features/dimensions/framework rules and 24 granular rule checks on/off, and tune scoring & DRY thresholds. Config discovery uses first-match-wins precedence (`--config` → project root `.code-health.toml` / `pyproject.toml [tool.code_health]` / `.code-health.json` → global home `~/.code-health.toml` / `~/.config/code-health/config.toml` / `~/.code-health.json` → built-in defaults), with explicit CLI flags (`--no-git`, `--no-dry`, `--single-file`) overriding only their individual setting. Deliverables also include a commented default `.code-health.toml` at the repo root, comprehensive `README.md` documentation, `skills/code-health/scripts/` byte-for-byte mirror parity, and unit/integration tests.

## Technical Context

**Language/Version**: Python 3.11+ (stdlib `tomllib`, `json`, `pathlib`, `dataclasses`, `math`)  
**Primary Dependencies**: Zero runtime dependencies (`dependencies = []`); dev/test uses `pytest>=8.0.0` and optional `tree-sitter-*` extras for polyglot tests  
**Storage**: Local filesystem config files (TOML / JSON)  
**Testing**: `pytest` via `uv run --all-extras pytest -v`  
**Target Platform**: Cross-platform CLI (Windows, Linux, macOS)  
**Project Type**: Single-project standalone CLI and importable Python analyzer  
**Performance Goals**: Config resolution, parsing, and validation overhead `< 5 ms` per CLI invocation  
**Constraints**: Zero new runtime dependencies; strict sum-to-`1.0` weight validation (exit code `2`); single-setting CLI overrides; overall repo self-health score `>= 90.0` (Grade `A`); byte-for-byte `skills/code-health/scripts/` mirror parity  
**Scale/Scope**: 1 new module (`config.py`), 6 modified analyzer files, mirrored skill scripts, 1 root example config, `README.md` documentation, 1 new test module (`test_config.py`)

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

> **Note**: `.specify/memory/constitution.md` is currently an unfilled template. Gates below reflect established repository conventions verified from `pyproject.toml`, `README.md`, and the existing test suite.

| Gate | Pre-Design | Post-Design | Status |
|---|---|---|---|
| Zero runtime dependencies (`tomllib` + `json` only) | Pass | Pass | ✅ |
| Python 3.11+ compatibility | Pass | Pass | ✅ |
| Deterministic scoring & strict validation (exit code `2` on invalid config) | Pass | Pass | ✅ |
| Backward compatibility with existing flat keys & `_load_custom_config()` | Pass | Pass | ✅ |
| Repository self-health Grade `A` (`>= 90.0`) | Pass | Pass | ✅ |
| `skills/code-health/scripts/` byte-for-byte mirror parity | Pass | Pass | ✅ |

## Project Structure

### Documentation (this feature)

```text
specs/006-config-file-support/
├── plan.md                        # This file (/speckit-plan output)
├── research.md                    # Phase 0 design decisions
├── data-model.md                  # Phase 1 entity & validation model
├── quickstart.md                  # Phase 1 validation guide
├── contracts/
│   └── config-schema.md           # Phase 1 config schema, precedence, CLI & error contract
└── checklists/
    └── requirements.md            # Spec quality checklist
```

### Source Code (repository root)

```text
.code-health.toml                  # [NEW] Commented default config example (repo's own config)
README.md                          # [MODIFY] Detailed Configuration section

scripts/
├── code_health.py                 # [MODIFY] CLI load_config(), ConfigError exit 2, single-setting overrides
└── _code_health/
    ├── config.py                  # [NEW] ConfigError, resolve_config_path, parse/normalize/validate, load_config
    ├── models.py                  # [MODIFY] FeatureChecks dataclass, RubricConfig.checks, active-dim ceiling
    ├── ast_engine.py              # [MODIFY] Gate UnitScorer checks via cfg.checks.enabled(...)
    ├── ir_scorer.py               # [MODIFY] Gate UniversalIRScorer + framework_rules + dimension filtering
    ├── module_engine.py           # [MODIFY] Gate module/git/ts_ignore/micro_helpers/framework/local DRY checks
    └── reporting.py               # [MODIFY] Honor cfg.checks.git and cfg.checks.dry & cfg.checks.clean

skills/code-health/scripts/        # [NEW/MODIFY] Byte-for-byte mirror of scripts/**/*.py

tests/unit/
└── test_config.py                 # [NEW] Discovery, precedence, validation, CLI overrides, toggles, parity
```

**Structure Decision**: Reuse the existing single-project `scripts/_code_health/` package layout, isolating configuration logic in `scripts/_code_health/config.py` to preserve SRP and Grade A self-health.

## Complexity Tracking

No constitution violations.
