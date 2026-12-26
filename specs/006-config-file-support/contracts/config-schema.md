# Contract: Configuration File & CLI Override Schema

**Feature**: `006-config-file-support`  
**Date**: 2026-12-25

## 1. Discovery Resolution Contract (First-Match Wins)

`resolve_config_path(explicit_path, project_root, home_dir=None) -> Path | None`

| Priority | Location | Candidate File(s) | Selection Rule |
|---:|---|---|---|
| 1 | CLI `--config` | `<explicit_path>` | Must exist as a regular file; otherwise raises `ConfigError` (exit `2`). |
| 2 | Project root (`cwd`) | `.code-health.toml` | Selected if file exists. |
| 3 | Project root (`cwd`) | `pyproject.toml` | Selected if valid TOML contains a `[tool.code_health]` table; skipped if valid TOML omits `[tool.code_health]`. If malformed TOML syntax is encountered, raises `ConfigError` (exit `2`) pointing to the file path and error location (line/column). |
| 4 | Project root (`cwd`) | `.code-health.json` | Selected if file exists. |
| 5 | Global home (`~`) | `~/.code-health.toml` | Selected if file exists. |
| 6 | Global home (`~`) | `~/.config/code-health/config.toml` | Selected if file exists. |
| 7 | Global home (`~`) | `~/.code-health.json` | Selected if file exists. |
| 8 | Fallback | *(none)* | Returns `None`; built-in `RubricConfig()` defaults are used. |

**No-Merge Rule**: Only the first matching file is read. Unspecified fields default to built-in values; values from lower-priority files are never merged.

---

## 2. File Format Contract

- **Standalone TOML** (`.code-health.toml`, `~/.config/code-health/config.toml`): Top-level tables `[weights]`, `[checks]`, `[thresholds]`, `[dry]` (or legacy flat keys). If a `[tool.code_health]` table is present, its contents are used instead.
- **`pyproject.toml`**: Reads strictly from `[tool.code_health]` (including nested `[tool.code_health.weights]`, `[tool.code_health.checks]`, `[tool.code_health.thresholds]`, `[tool.code_health.dry]`, or flat keys directly under `[tool.code_health]`).
- **JSON** (`.code-health.json`, or explicit `--config *.json`): Object with optional `weights`, `checks`, `thresholds`, `dry` objects (or legacy flat keys).

### Example (`.code-health.toml`)

```toml
[weights]
srp = 0.30
size = 0.25
complexity = 0.20
clean = 0.15
security = 0.10

[checks]
git = true
dry = true
srp = true
size = true
complexity = true
clean = true
security = true
framework_rules = true
concerns = true
external_calls = true
bool_flags = true
lcom4 = true
class_methods = true
class_attrs = true
module_structure = true
func_loc = true
func_params = true
nesting = true
class_loc = true
file_loc = true
cyclomatic = true
cognitive = true
returns = true
class_cc = true
docstrings = true
type_annotations = true
exceptions = true
mid_file_imports = true
micro_helpers = true
fixed_index_packing = true
test_assertions = true
ts_ignore = true

[thresholds]
max_ideal_func_loc_src = 25
max_mid_func_loc_src = 50
max_ideal_func_loc_test = 40
max_mid_func_loc_test = 75
max_ideal_params = 4
max_entrypoint_params = 6
max_ideal_nesting = 3
max_ideal_cc = 5
max_mid_cc = 10
max_ideal_cogc = 8
max_ideal_returns = 3
max_ideal_concerns = 2
max_ideal_external_calls = 6
max_ideal_class_loc = 200
max_ideal_class_methods = 10
max_ideal_class_attrs = 7
max_ideal_dataclass_attrs = 12
max_ideal_class_cc = 25
max_ideal_file_loc = 350
max_mid_file_loc = 600
max_ideal_micro_helpers = 4
single_file_mode = false
max_ideal_internal_imports = 5
max_ideal_commits = 8

[dry]
min_tokens = 35
min_lines = 5
min_tokens_test = 55
min_lines_test = 8
type3_similarity = 0.70
max_gap_tokens = 12
max_ideal_pct_src = 10.0
max_ideal_pct_test = 15.0
max_penalty_src = 35.0
max_penalty_test = 25.0
exclude_globs = []
```

---

## 3. Single-Setting CLI Override Contract

Explicit CLI flags modify **only** their corresponding field in the loaded `RubricConfig` and preserve every other configured weight, check toggle, threshold, and DRY option:

| CLI Flag | Single Field Overridden |
|---|---|
| `--no-git` | `checks.git = False` |
| `--no-dry` | `checks.dry = False` |
| `--single-file` | `single_file_mode = True` |

Passing `--no-git`, `--no-dry`, or `--single-file` never resets or bypasses the loaded config file.

---

## 4. Error Contract

- **Exit Code**: `2` for all configuration resolution, syntax, and validation errors.
- **Error Location**: Syntax errors (including malformed auto-discovered `pyproject.toml`) MUST include the offending file path and parser location (line/column) in `message`.
- **Console / Markdown Mode (`stderr`)**:
  ```text
  Configuration error: <specific actionable message>
  ```
- **JSON Mode (`stdout` when `--format json`)**:
  ```json
  {
    "status": "invalid_config",
    "config_path": "path/to/config.toml",
    "message": "Dimension weights must sum to 1.0 (got 0.95)."
  }
  ```
