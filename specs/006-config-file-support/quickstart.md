# Quickstart Validation Guide: Config File Support

**Feature**: `006-config-file-support`  
**References**: [spec.md](./spec.md) · [data-model.md](./data-model.md) · [config-schema.md](./contracts/config-schema.md)

## Prerequisites

- Python 3.11+ with `uv`
- Optional Tree-Sitter extras installed for full polyglot test suite

## 1. Run Full Test Suite (Including Config Tests & Mirror Parity)

```powershell
uv run --all-extras pytest -v
```

**Expected**: All tests pass, including `tests/unit/test_config.py` and `test_skill_scripts_mirror_matches_repo_scripts_byte_for_byte`.

## 2. Verify Root `.code-health.toml` Matches Built-in Defaults

```powershell
uv run python scripts/code_health.py scripts --no-git --config .code-health.toml --format json > .tmp_explicit.json
uv run python scripts/code_health.py scripts --no-git --format json > .tmp_auto.json
Compare-Object (Get-Content .tmp_explicit.json) (Get-Content .tmp_auto.json)
Remove-Item .tmp_explicit.json, .tmp_auto.json
```

**Expected**: Zero diff between explicit `--config .code-health.toml` and auto-discovery.

## 3. Verify Strict Weight Validation (Exit Code 2)

```powershell
Set-Content .tmp_bad.toml "[weights]`nsrp = 0.50`nsize = 0.25`ncomplexity = 0.10`nclean = 0.05`nsecurity = 0.05"
uv run python scripts/code_health.py scripts --config .tmp_bad.toml --no-git
$LASTEXITCODE
uv run python scripts/code_health.py scripts --config .tmp_bad.toml --no-git --format json
$LASTEXITCODE
Remove-Item .tmp_bad.toml
```

**Expected**: Both commands exit with code `2`; console prints an error mentioning the sum (`0.95 != 1.0`), and JSON emits `"status": "invalid_config"`.

## 4. Verify Single-Setting CLI Override Isolation

Create a temporary config with custom weights and `docstrings = false`, then run with `--no-dry`:

```powershell
uv run python scripts/code_health.py scripts --config .tmp_custom.toml --no-dry --format json
```

**Expected**: DRY clone groups are `0`, while custom weights and disabled `docstrings` from `.tmp_custom.toml` remain in effect.

## 5. Repository Self-Health Gate

```powershell
uv run python scripts/code_health.py scripts tests/unit/test_config.py --no-git --fail-under 90.0
```

**Expected**: Exit code `0`, overall score `>= 90.0` (Grade `A`).
