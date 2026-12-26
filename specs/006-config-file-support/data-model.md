# Data Model: Configuration File Support

**Feature**: `006-config-file-support`  
**Date**: 2026-12-25  
**Spec**: [spec.md](./spec.md)

## Entities & Types

### 1. `ConfigError(ValueError)` (`scripts/_code_health/config.py`)

Domain exception raised whenever a configuration file cannot be located (when passed explicitly via `--config`), parsed, or validated.

- Caught by CLI `main()`:
  - Under `--format json`: writes `{"status": "invalid_config", "config_path": "<path or null>", "message": "<reason>"}` to `stdout`, returns exit code `2`.
  - Under `console`/`markdown`: writes `Configuration error: <reason>` to `stderr`, returns exit code `2`.

---

### 2. `FeatureChecks` (`scripts/_code_health/models.py`)

Frozen dataclass representing all boolean feature, dimension, and granular rule toggles. All fields default to `True`.

#### High-Level Pipeline, Dimension & Framework Toggles (8 fields)

| Field | Default | Scope / Effect |
|---|---:|---|
| `git` | `True` | Enables Git log churn, co-change coupling, and divergent-change analysis. |
| `dry` | `True` | Enables duplicate-code / clone detection (Type 1/2/3). |
| `srp` | `True` | Parent toggle for Single Responsibility & Cohesion dimension. |
| `size` | `True` | Parent toggle for Size & Conciseness dimension. |
| `complexity` | `True` | Parent toggle for Complexity & Readability dimension. |
| `clean` | `True` | Parent toggle for Clean Code & Idioms dimension (also gates DRY penalties). |
| `security` | `True` | Parent toggle for Security & Operational Hygiene dimension. |
| `framework_rules` | `True` | Enables language/UI framework-specific rule evaluators (Spring Boot, React, Next.js, Angular, etc.). |

#### Granular Rule Toggles (24 fields)

| Parent Dimension | Field | Default | Checks Controlled |
|---|---|---:|---|
| `srp` | `concerns` | `True` | Mixed operational concerns detection per function/method. |
| `srp` | `external_calls` | `True` | External call fan-out penalty. |
| `srp` | `bool_flags` | `True` | Boolean default flag parameter penalty. |
| `srp` | `lcom4` | `True` | Class LCOM4 disconnected component penalty. |
| `srp` | `class_methods` | `True` | Class method count threshold penalty. |
| `srp` | `class_attrs` | `True` | Class attribute/field count threshold penalty. |
| `srp` | `module_structure` | `True` | Python module class/function/internal-import count penalties. |
| `size` | `func_loc` | `True` | Function/method effective LOC penalty. |
| `size` | `func_params` | `True` | Function/method parameter count penalty. |
| `size` | `nesting` | `True` | Maximum control-flow nesting depth penalty. |
| `size` | `class_loc` | `True` | Class effective LOC penalty. |
| `size` | `file_loc` | `True` | Module/file effective LOC penalty. |
| `complexity` | `cyclomatic` | `True` | Cyclomatic complexity (CC) penalty. |
| `complexity` | `cognitive` | `True` | Cognitive complexity penalty. |
| `complexity` | `returns` | `True` | Return statement count penalty. |
| `complexity` | `class_cc` | `True` | Total class cyclomatic complexity penalty. |
| `clean` | `docstrings` | `True` | Missing module/class/function docstring penalties. |
| `clean` | `type_annotations` | `True` | Missing parameter/return type annotation penalties. |
| `clean` | `exceptions` | `True` | Bare `except:` and swallowed broad exception handler penalties. |
| `clean` | `mid_file_imports` | `True` | Mid-file/late import penalty (Python). |
| `clean` | `micro_helpers` | `True` | Single-use micro-helper fragmentation penalty. |
| `clean` | `fixed_index_packing` | `True` | Fixed-index list/array packing penalty. |
| `clean` | `test_assertions` | `True` | Test assertion hygiene (0 or >8 assertions) penalty. |
| `clean` | `ts_ignore` | `True` | `@ts-ignore` / `@ts-nocheck` directive penalty. |

#### Helper Method

```python
def enabled(self, check: str, dimension: str | None = None) -> bool:
    """Return False if parent dimension is disabled, else the check's boolean value."""
    if dimension is not None and not bool(getattr(self, dimension)):
        return False
    return bool(getattr(self, check))
```

---

### 3. `RubricConfig` (`scripts/_code_health/models.py`)

Existing frozen dataclass extended with:

```python
checks: FeatureChecks = field(default_factory=FeatureChecks)
```

All existing weight, threshold, and DRY fields retain their current names and defaults for full backward compatibility.

#### Active Dimension Ceiling Rule (`DimensionScores.from_raw`)

A dimension `d` in `("srp", "size", "complexity", "clean", "security")` is **active** if and only if:
- `getattr(config, f"weight_{d}") > 0.0`, AND
- `getattr(config.checks, d) is True`.

The worst-dimension ceiling (`if min_dim < 75.0: weighted = min(weighted, min_dim + 5.0, 79.5)`) is computed solely over **active** dimensions. If no dimensions are active (all 5 toggled off), `composite` is `100.0` (Grade `A`).

---

## Structured-to-Flat Mapping

| Structured Section & Key | Internal Target | Type | Default |
|---|---|---|---|
| `[weights].srp` | `RubricConfig.weight_srp` | `float` | `0.30` |
| `[weights].size` | `RubricConfig.weight_size` | `float` | `0.25` |
| `[weights].complexity` | `RubricConfig.weight_complexity` | `float` | `0.20` |
| `[weights].clean` | `RubricConfig.weight_clean` | `float` | `0.15` |
| `[weights].security` | `RubricConfig.weight_security` | `float` | `0.10` |
| `[checks].<field>` | `FeatureChecks.<field>` | `bool` | `True` |
| `[thresholds].<field>` | `RubricConfig.<field>` (non-weight, non-dry fields) | `int` / `bool` | existing default |
| `[dry].<field>` | `RubricConfig.dry_<field>` (or exact `dry_*` key) | `int` / `float` / `list[str]` | existing default |

Legacy flat top-level keys (e.g., `weight_srp`, `dry_min_tokens`, `dry_exclude_globs`) continue to be accepted directly in both TOML (`[tool.code_health]` or top-level) and JSON.

---

## Validation Invariants

1. **No unknown sections or keys**: Any unrecognized section or field name raises `ConfigError`.
2. **Strict boolean/numeric separation**: `bool` is rejected where `int` or `float` is expected; `int`/`float`/`str` is rejected where `bool` is expected.
3. **Strict finite non-negative weights**: Each weight must be finite (`math.isfinite`), `0.0 <= w <= 1.0`.
4. **Strict weight sum**: `abs(sum(weights) - 1.0) <= 1e-6`.
5. **`dry_exclude_globs`**: Must be a list/tuple of strings (coerced to `tuple[str, ...]`).
6. **Non-negative thresholds**: Numeric threshold fields must be `>= 0` (and `dry_type3_similarity` in `[0.0, 1.0]`).
