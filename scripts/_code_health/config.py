"""Configuration discovery, parsing, normalization, and validation for Code Health."""

from __future__ import annotations

from collections.abc import Mapping, Set
from dataclasses import fields
import json
import math
from pathlib import Path
import tomllib
from typing import Any

from _code_health.models import FeatureChecks, RubricConfig

_PROJECT_CANDIDATES = (".code-health.toml", "pyproject.toml", ".code-health.json")
_GLOBAL_CANDIDATES = (".code-health.toml", ".config/code-health/config.toml", ".code-health.json")
_STRUCTURED_SECTIONS = frozenset({"weights", "checks", "thresholds", "dry"})
_WEIGHT_NAMES = ("srp", "size", "complexity", "clean", "security")
_CHECK_FIELDS = frozenset(f.name for f in fields(FeatureChecks))
_RUBRIC_FIELDS = frozenset(f.name for f in fields(RubricConfig)) - {"checks"}
_DRY_FIELDS = frozenset(name for name in _RUBRIC_FIELDS if name.startswith("dry_"))
_WEIGHT_FIELDS = frozenset(f"weight_{name}" for name in _WEIGHT_NAMES)
_THRESHOLD_FIELDS = _RUBRIC_FIELDS - _DRY_FIELDS - _WEIGHT_FIELDS
_INT_FIELDS = frozenset(f.name for f in fields(RubricConfig) if f.type == "int")
_FLOAT_FIELDS = frozenset(f.name for f in fields(RubricConfig) if f.type == "float")
_BOOL_FIELDS = frozenset(f.name for f in fields(RubricConfig) if f.type == "bool")


class ConfigError(ValueError):
    """Raised when a configuration file cannot be located, parsed, or validated."""

    def __init__(self, message: str, config_path: str | None = None) -> None:
        super().__init__(message)
        self.config_path = config_path


def validate_known_keys(
    mapping: Mapping[str, Any], allowed: Set[str], section: str, config_path: str | None = None
) -> None:
    """Raise ConfigError if mapping contains keys outside allowed."""
    unknown = sorted(set(mapping.keys()) - set(allowed))
    if unknown:
        label = f"section '{section}'" if section else "top-level config"
        raise ConfigError(f"Unknown key(s) in {label}: {', '.join(unknown)}.", config_path)


def validate_bool(value: Any, key: str, config_path: str | None = None) -> bool:
    """Validate that value is strictly a boolean."""
    if not isinstance(value, bool):
        raise ConfigError(
            f"Setting '{key}' must be a boolean (got {type(value).__name__}).", config_path
        )
    return value


def validate_number(
    value: Any, key: str, expected_type: type[int] | type[float], config_path: str | None = None
) -> int | float:
    """Validate that value is a finite number matching expected_type (rejecting bool)."""
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ConfigError(
            f"Setting '{key}' must be a number (got {type(value).__name__}).", config_path
        )
    if expected_type is int and isinstance(value, float):
        raise ConfigError(
            f"Setting '{key}' must be an integer (got float {value!r}).", config_path
        )
    if not math.isfinite(float(value)):
        raise ConfigError(f"Setting '{key}' must be finite (got {value!r}).", config_path)
    return int(value) if expected_type is int else float(value)


def validate_str_list(value: Any, key: str, config_path: str | None = None) -> tuple[str, ...]:
    """Validate that value is a list or tuple of strings and return a tuple."""
    if not isinstance(value, (list, tuple)) or any(not isinstance(item, str) for item in value):
        raise ConfigError(f"Setting '{key}' must be a list of strings.", config_path)
    return tuple(value)


def _read_raw_file(path: Path) -> dict[str, Any]:
    """Read and parse a TOML or JSON config file into a dict with located syntax errors."""
    pstr = str(path)
    try:
        raw = path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as err:
        raise ConfigError(f"Could not read {pstr}: {err}", pstr) from err
    if path.suffix.lower() == ".toml":
        try:
            data = tomllib.loads(raw)
        except tomllib.TOMLDecodeError as err:
            raise ConfigError(f"Invalid TOML in {pstr}: {err}", pstr) from err
        return data
    try:
        data = json.loads(raw)
    except json.JSONDecodeError as err:
        raise ConfigError(
            f"Invalid JSON in {pstr}: {err.msg} (line {err.lineno}, column {err.colno})", pstr
        ) from err
    if not isinstance(data, dict):
        raise ConfigError(f"Config root in {pstr} must be a JSON object.", pstr)
    return data


def _extract_section(data: dict[str, Any], path: Path) -> dict[str, Any]:
    """Extract [tool.code_health] from pyproject.toml or standalone TOML when present."""
    tool_cfg = data.get("tool", {})
    if isinstance(tool_cfg, dict) and isinstance(tool_cfg.get("code_health"), dict):
        return dict(tool_cfg["code_health"])
    if path.name == "pyproject.toml":
        return {}
    return dict(data)


def _has_pyproject_code_health(candidate: Path) -> bool:
    """Return True if pyproject.toml contains [tool.code_health], raising on invalid TOML."""
    parsed = _read_raw_file(candidate)
    tool_cfg = parsed.get("tool")
    return isinstance(tool_cfg, dict) and isinstance(tool_cfg.get("code_health"), dict)


def _find_in_dir(base_dir: Path, candidates: tuple[str, ...]) -> Path | None:
    """Return the first matching config file in base_dir, applying pyproject skip/fail rule."""
    for rel in candidates:
        candidate = base_dir / rel
        if not candidate.is_file():
            continue
        if rel == "pyproject.toml" and not _has_pyproject_code_health(candidate):
            continue
        return candidate
    return None


def resolve_config_path(
    explicit_path: Path | None,
    project_root: Path | None = None,
    home_dir: Path | None = None,
) -> Path | None:
    """Resolve at most one config file using strict first-match-wins precedence."""
    if explicit_path is not None:
        if not explicit_path.is_file():
            raise ConfigError(f"Config file not found: {explicit_path}", str(explicit_path))
        return explicit_path
    proj_hit = _find_in_dir(project_root or Path.cwd(), _PROJECT_CANDIDATES)
    if proj_hit is not None:
        return proj_hit
    return _find_in_dir(home_dir or Path.home(), _GLOBAL_CANDIDATES)


def _validate_range(key: str, val: int | float, pstr: str) -> int | float:
    """Validate numeric threshold/DRY bounds (>= 0, and dry_type3_similarity in [0.0, 1.0])."""
    if key == "dry_type3_similarity" and not (0.0 <= float(val) <= 1.0):
        raise ConfigError(f"Setting '{key}' must be between 0.0 and 1.0 (got {val}).", pstr)
    if key not in _WEIGHT_FIELDS and val < 0:
        raise ConfigError(f"Setting '{key}' must be >= 0 (got {val}).", pstr)
    return val


def _coerce_rubric_value(key: str, value: Any, pstr: str) -> Any:
    """Validate and coerce a single RubricConfig field value."""
    if key == "dry_exclude_globs":
        return validate_str_list(value, key, pstr)
    if key in _BOOL_FIELDS:
        return validate_bool(value, key, pstr)
    if key in _INT_FIELDS:
        return _validate_range(key, validate_number(value, key, int, pstr), pstr)
    if key in _FLOAT_FIELDS:
        return _validate_range(key, validate_number(value, key, float, pstr), pstr)
    raise ConfigError(f"Unknown key '{key}'.", pstr)


def _as_table(value: Any, name: str, pstr: str) -> Mapping[str, Any]:
    """Ensure a structured config section value is a mapping."""
    if not isinstance(value, Mapping):
        raise ConfigError(f"Section '{name}' must be a table/object.", pstr)
    return value


def _apply_weights(section: Mapping[str, Any], target: dict[str, Any], pstr: str) -> None:
    validate_known_keys(section, _WEIGHT_NAMES, "weights", pstr)
    for k, v in section.items():
        target[f"weight_{k}"] = validate_number(v, f"weights.{k}", float, pstr)


def _apply_checks(section: Mapping[str, Any], target: dict[str, Any], pstr: str) -> None:
    validate_known_keys(section, _CHECK_FIELDS, "checks", pstr)
    for k, v in section.items():
        target[k] = validate_bool(v, f"checks.{k}", pstr)


def _apply_thresholds(section: Mapping[str, Any], target: dict[str, Any], pstr: str) -> None:
    validate_known_keys(section, _THRESHOLD_FIELDS, "thresholds", pstr)
    for k, v in section.items():
        target[k] = _coerce_rubric_value(k, v, pstr)


def _apply_dry(section: Mapping[str, Any], target: dict[str, Any], pstr: str) -> None:
    allowed = _DRY_FIELDS | {name.removeprefix("dry_") for name in _DRY_FIELDS}
    validate_known_keys(section, allowed, "dry", pstr)
    for k, v in section.items():
        canon = k if k.startswith("dry_") else f"dry_{k}"
        target[canon] = _coerce_rubric_value(canon, v, pstr)


def _normalize_sections(raw_cfg: dict[str, Any], pstr: str) -> tuple[dict[str, Any], dict[str, bool]]:
    """Normalize structured sections and flat legacy keys into RubricConfig/FeatureChecks kwargs."""
    validate_known_keys(raw_cfg, _STRUCTURED_SECTIONS | _RUBRIC_FIELDS, "", pstr)
    rubric_kw: dict[str, Any] = {}
    check_kw: dict[str, bool] = {}
    handlers = {
        "weights": lambda s: _apply_weights(s, rubric_kw, pstr),
        "checks": lambda s: _apply_checks(s, check_kw, pstr),
        "thresholds": lambda s: _apply_thresholds(s, rubric_kw, pstr),
        "dry": lambda s: _apply_dry(s, rubric_kw, pstr),
    }
    for key, val in raw_cfg.items():
        if key in handlers:
            handlers[key](_as_table(val, key, pstr))
        else:
            rubric_kw[key] = _coerce_rubric_value(key, val, pstr)
    return rubric_kw, check_kw


def _validate_weights(cfg: RubricConfig, pstr: str) -> None:
    """Strictly validate each weight is in [0.0, 1.0] and all five sum to 1.0."""
    weights = {name: getattr(cfg, f"weight_{name}") for name in _WEIGHT_NAMES}
    for name, val in weights.items():
        if val < 0.0 or val > 1.0:
            raise ConfigError(
                f"Weight 'weights.{name}' must be between 0.0 and 1.0 (got {val}).", pstr
            )
    total = sum(weights.values())
    if abs(total - 1.0) > 1e-6:
        raise ConfigError(f"Dimension weights must sum to 1.0 (got {total:.4f}).", pstr)


def load_config(
    explicit_path: Path | None = None,
    project_root: Path | None = None,
    home_dir: Path | None = None,
) -> RubricConfig:
    """Resolve, parse, validate, and return RubricConfig with zero merging between files."""
    cfg_path = resolve_config_path(explicit_path, project_root, home_dir)
    if cfg_path is None:
        return RubricConfig()
    pstr = str(cfg_path)
    raw_cfg = _extract_section(_read_raw_file(cfg_path), cfg_path)
    rubric_kw, check_kw = _normalize_sections(raw_cfg, pstr)
    cfg = RubricConfig(**rubric_kw, checks=FeatureChecks(**check_kw))
    _validate_weights(cfg, pstr)
    return cfg
