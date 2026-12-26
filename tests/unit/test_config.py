"""Unit and integration tests for configuration file support."""

from __future__ import annotations

import json
import math
from pathlib import Path
import time

import pytest

import code_health as ch
from _code_health.models import DimensionScores, RubricConfig

_EXPECTED_HIGH_LEVEL_TOGGLES = (
    "git",
    "dry",
    "srp",
    "size",
    "complexity",
    "clean",
    "security",
    "framework_rules",
)

_EXPECTED_GRANULAR_TOGGLES = (
    "concerns",
    "external_calls",
    "bool_flags",
    "lcom4",
    "class_methods",
    "class_attrs",
    "module_structure",
    "func_loc",
    "func_params",
    "nesting",
    "class_loc",
    "file_loc",
    "cyclomatic",
    "cognitive",
    "returns",
    "class_cc",
    "docstrings",
    "type_annotations",
    "exceptions",
    "mid_file_imports",
    "micro_helpers",
    "fixed_index_packing",
    "test_assertions",
    "ts_ignore",
)


def test_feature_checks_defaults_and_enabled_helper() -> None:
    """FeatureChecks exposes all 8 high-level and 24 granular toggles defaulting to True."""
    from _code_health.models import FeatureChecks

    checks = FeatureChecks()
    for name in _EXPECTED_HIGH_LEVEL_TOGGLES + _EXPECTED_GRANULAR_TOGGLES:
        assert getattr(checks, name) is True
        assert checks.enabled(name) is True

    assert RubricConfig().checks == checks

    disabled_clean = FeatureChecks(clean=False, docstrings=True)
    assert disabled_clean.enabled("docstrings", "clean") is False
    assert disabled_clean.enabled("docstrings") is True

    disabled_leaf = FeatureChecks(clean=True, docstrings=False)
    assert disabled_leaf.enabled("docstrings", "clean") is False


def test_dimension_scores_ceiling_excludes_inactive_dimensions() -> None:
    """Zero-weight and disabled dimensions do not trigger the < 75.0 ceiling."""
    from _code_health.models import FeatureChecks

    # Security is 0.0 (below 75.0), but weight_security is 0.0 so ceiling must NOT apply.
    cfg_zero_sec = RubricConfig(
        weight_srp=0.35,
        weight_size=0.25,
        weight_complexity=0.20,
        weight_clean=0.20,
        weight_security=0.0,
    )
    ds_zero = DimensionScores.from_raw((100.0, 100.0, 100.0, 100.0, 0.0), cfg_zero_sec)
    assert ds_zero.composite == 100.0
    assert ds_zero.grade == "A"

    # Security is disabled in checks, so ceiling must NOT apply even though weight > 0.
    cfg_off_sec = RubricConfig(checks=FeatureChecks(security=False))
    ds_off = DimensionScores.from_raw((100.0, 100.0, 100.0, 100.0, 20.0), cfg_off_sec)
    assert ds_off.composite == 92.0
    assert ds_off.grade == "A"

    # When all 5 dimensions are disabled in checks, composite is 100.0 Grade A.
    cfg_all_off = RubricConfig(
        checks=FeatureChecks(srp=False, size=False, complexity=False, clean=False, security=False)
    )
    ds_all_off = DimensionScores.from_raw((10.0, 20.0, 30.0, 40.0, 50.0), cfg_all_off)
    assert ds_all_off.composite == 100.0
    assert ds_all_off.grade == "A"


def test_config_error_and_validation_helpers() -> None:
    """ConfigError stores config_path; helpers strictly validate keys, bools, numbers, and lists."""
    from _code_health.config import (
        ConfigError,
        validate_bool,
        validate_known_keys,
        validate_number,
        validate_str_list,
    )

    err = ConfigError("bad value", config_path="my.toml")
    assert isinstance(err, ValueError)
    assert err.config_path == "my.toml"
    assert "bad value" in str(err)

    validate_known_keys({"srp": 0.3}, {"srp", "size"}, "weights", "my.toml")
    with pytest.raises(ConfigError, match="Unknown key"):
        validate_known_keys({"typo": 0.3}, {"srp", "size"}, "weights", "my.toml")

    assert validate_bool(True, "checks.git") is True
    assert validate_bool(False, "checks.dry") is False
    for bad in (1, 0, "true", None):
        with pytest.raises(ConfigError):
            validate_bool(bad, "checks.git")

    assert validate_number(5, "max_ideal_cc", int) == 5
    assert validate_number(0.3, "weights.srp", float) == 0.3
    assert validate_number(1, "weights.srp", float) == 1.0
    for bad_num in (True, False, "5", math.nan, math.inf, -math.inf):
        with pytest.raises(ConfigError):
            validate_number(bad_num, "weights.srp", float)
    with pytest.raises(ConfigError):
        validate_number(5.5, "max_ideal_cc", int)

    assert validate_str_list(["a/*.py", "b.py"], "dry.exclude_globs") == ("a/*.py", "b.py")
    with pytest.raises(ConfigError):
        validate_str_list("a/*.py", "dry.exclude_globs")
    with pytest.raises(ConfigError):
        validate_str_list([123], "dry.exclude_globs")


def test_resolve_config_path_first_match_wins(tmp_path: Path) -> None:
    """Discovery enforces explicit > project root > global home > None with pyproject skip rule."""
    from _code_health.config import ConfigError, resolve_config_path

    proj = tmp_path / "proj"
    home = tmp_path / "home"
    proj.mkdir()
    (home / ".config" / "code-health").mkdir(parents=True)

    # No configs anywhere -> None
    assert resolve_config_path(None, proj, home) is None

    # Global fallback order: ~/.code-health.json < ~/.config/code-health/config.toml < ~/.code-health.toml
    g_json = home / ".code-health.json"
    g_json.write_text("{}", encoding="utf-8")
    assert resolve_config_path(None, proj, home) == g_json

    g_xdg = home / ".config" / "code-health" / "config.toml"
    g_xdg.write_text("", encoding="utf-8")
    assert resolve_config_path(None, proj, home) == g_xdg

    g_toml = home / ".code-health.toml"
    g_toml.write_text("", encoding="utf-8")
    assert resolve_config_path(None, proj, home) == g_toml

    # Valid pyproject.toml WITHOUT [tool.code_health] is skipped
    pyproj = proj / "pyproject.toml"
    pyproj.write_text('[project]\nname = "demo"\n', encoding="utf-8")
    assert resolve_config_path(None, proj, home) == g_toml

    # Project .code-health.json beats global
    p_json = proj / ".code-health.json"
    p_json.write_text("{}", encoding="utf-8")
    assert resolve_config_path(None, proj, home) == p_json

    # Project pyproject.toml WITH [tool.code_health] beats .code-health.json
    pyproj.write_text("[tool.code_health]\nmax_ideal_cc = 7\n", encoding="utf-8")
    assert resolve_config_path(None, proj, home) == pyproj

    # Project .code-health.toml beats pyproject.toml
    p_toml = proj / ".code-health.toml"
    p_toml.write_text("", encoding="utf-8")
    assert resolve_config_path(None, proj, home) == p_toml

    # Explicit --config beats everything; missing explicit raises ConfigError
    explicit = tmp_path / "custom.toml"
    explicit.write_text("", encoding="utf-8")
    assert resolve_config_path(explicit, proj, home) == explicit

    missing = tmp_path / "does_not_exist.toml"
    with pytest.raises(ConfigError, match="not found"):
        resolve_config_path(missing, proj, home)


def test_malformed_configs_raise_with_file_and_location(
    tmp_path: Path, capsys: pytest.CaptureFixture[str], monkeypatch: pytest.MonkeyPatch
) -> None:
    """Malformed TOML/JSON (including auto-discovered pyproject.toml) exits 2 with path and location."""
    from _code_health.config import ConfigError, load_config

    proj = tmp_path / "proj"
    proj.mkdir()
    bad_pyproj = proj / "pyproject.toml"
    bad_pyproj.write_text("[project\nname = 'broken'\n", encoding="utf-8")

    with pytest.raises(ConfigError) as exc_info:
        load_config(None, project_root=proj, home_dir=tmp_path / "home")
    msg = str(exc_info.value)
    assert "pyproject.toml" in msg
    assert "line" in msg.lower()

    monkeypatch.chdir(proj)
    rc = ch.main([str(proj), "--no-git"])
    err_out = capsys.readouterr().err
    assert rc == 2
    assert "Configuration error:" in err_out
    assert "pyproject.toml" in err_out

    bad_json = tmp_path / "bad.json"
    bad_json.write_text('{\n  "weights": \n}', encoding="utf-8")
    with pytest.raises(ConfigError) as json_exc:
        load_config(bad_json, project_root=tmp_path, home_dir=tmp_path / "home")
    assert "bad.json" in str(json_exc.value)
    assert "line" in str(json_exc.value).lower()


def test_no_merge_isolation_between_project_and_global(tmp_path: Path) -> None:
    """Project config completely shadows global config with zero merging."""
    from _code_health.config import load_config

    proj = tmp_path / "proj"
    home = tmp_path / "home"
    proj.mkdir()
    home.mkdir()

    (home / ".code-health.toml").write_text(
        "[checks]\ndocstrings = false\n[thresholds]\nmax_ideal_cc = 9\n",
        encoding="utf-8",
    )
    (proj / ".code-health.toml").write_text(
        "[thresholds]\nmax_ideal_params = 6\n",
        encoding="utf-8",
    )
    cfg = load_config(None, project_root=proj, home_dir=home)
    assert cfg.max_ideal_params == 6
    # Values from global config MUST NOT leak into project config
    assert cfg.max_ideal_cc == RubricConfig().max_ideal_cc
    assert cfg.checks.docstrings is True


def test_cli_single_setting_override_preserves_rest_of_config(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """--no-git, --no-dry, and --single-file only override their own setting."""
    from _code_health.config import load_config

    cfg_file = tmp_path / ".code-health.toml"
    cfg_file.write_text(
        "[checks]\ngit = true\ndry = true\ndocstrings = false\n"
        "[thresholds]\nsingle_file_mode = false\nmax_ideal_cc = 7\n"
        "[dry]\nmin_tokens = 60\n",
        encoding="utf-8",
    )
    src = tmp_path / "mod.py"
    src.write_text('def hello(x: int) -> int:\n    return x\n', encoding="utf-8")

    captured: list[RubricConfig] = []
    real_runner = ch.CodeHealthRunner

    class SpyRunner(real_runner):  # type: ignore[misc, valid-type]
        def __init__(self, *args, **kwargs):
            super().__init__(*args, **kwargs)
            captured.append(self.cfg)

    monkeypatch.setattr(ch, "CodeHealthRunner", SpyRunner)
    monkeypatch.chdir(tmp_path)

    # --no-dry only flips checks.dry
    assert ch.main([str(src), "--no-dry"]) == 0
    c_no_dry = captured.pop()
    assert c_no_dry.checks.dry is False
    assert c_no_dry.checks.git is True
    assert c_no_dry.checks.docstrings is False
    assert c_no_dry.single_file_mode is False
    assert c_no_dry.max_ideal_cc == 7
    assert c_no_dry.dry_min_tokens == 60

    # --no-git only flips checks.git
    assert ch.main([str(src), "--no-git"]) == 0
    c_no_git = captured.pop()
    assert c_no_git.checks.git is False
    assert c_no_git.checks.dry is True
    assert c_no_git.checks.docstrings is False
    assert c_no_git.single_file_mode is False
    assert c_no_git.dry_min_tokens == 60

    # --single-file only flips single_file_mode
    assert ch.main([str(src), "--single-file"]) == 0
    c_single = captured.pop()
    assert c_single.single_file_mode is True
    assert c_single.checks.git is True
    assert c_single.checks.dry is True
    assert c_single.checks.docstrings is False
    assert c_single.dry_min_tokens == 60

    # Missing explicit --config exits 2
    assert ch.main([str(src), "--config", str(tmp_path / "missing.toml")]) == 2

    # Lightweight parse timing check (< 5 ms average over 20 loads)
    t0 = time.perf_counter()
    for _ in range(20):
        load_config(cfg_file, project_root=tmp_path, home_dir=tmp_path)
    avg_ms = (time.perf_counter() - t0) / 20.0 * 1000.0
    assert avg_ms < 5.0, f"Average config load time {avg_ms:.2f} ms exceeded 5 ms budget"


def test_custom_weights_and_strict_validation(tmp_path: Path) -> None:
    """Custom weights must be in [0.0, 1.0] and strictly sum to 1.0 (no auto-normalization)."""
    from _code_health.config import ConfigError, load_config

    valid_cfg = tmp_path / "valid.toml"
    valid_cfg.write_text(
        "[weights]\nsrp = 0.40\nsize = 0.20\ncomplexity = 0.20\nclean = 0.10\nsecurity = 0.10\n",
        encoding="utf-8",
    )
    cfg = load_config(valid_cfg, project_root=tmp_path, home_dir=tmp_path)
    assert (cfg.weight_srp, cfg.weight_size, cfg.weight_complexity, cfg.weight_clean, cfg.weight_security) == (
        0.40, 0.20, 0.20, 0.10, 0.10
    )
    # Verify weighted score changes compared to defaults (srp=100, size=80, comp=80, clean=80, sec=80)
    ds_custom = DimensionScores.from_raw((100.0, 80.0, 80.0, 80.0, 80.0), cfg)
    ds_default = DimensionScores.from_raw((100.0, 80.0, 80.0, 80.0, 80.0), RubricConfig())
    assert ds_custom.composite == 88.0
    assert ds_default.composite == 86.0

    # Zero-weight dimension loaded from config does not trigger < 75.0 ceiling
    zero_cfg = tmp_path / "zero.toml"
    zero_cfg.write_text(
        "[weights]\nsrp = 0.35\nsize = 0.25\ncomplexity = 0.20\nclean = 0.20\nsecurity = 0.0\n",
        encoding="utf-8",
    )
    z_loaded = load_config(zero_cfg, project_root=tmp_path, home_dir=tmp_path)
    assert DimensionScores.from_raw((100.0, 100.0, 100.0, 100.0, 10.0), z_loaded).composite == 100.0

    # Partial override summing to 1.10 MUST fail
    partial = tmp_path / "partial.toml"
    partial.write_text("[weights]\nsrp = 0.40\n", encoding="utf-8")
    with pytest.raises(ConfigError, match="1\\.10"):
        load_config(partial, project_root=tmp_path, home_dir=tmp_path)

    # Invalid sums (0.95, 1.10), negative, >1.0, bool, unknown key
    cases = [
        "[weights]\nsrp = 0.30\nsize = 0.25\ncomplexity = 0.20\nclean = 0.15\nsecurity = 0.05\n",
        "[weights]\nsrp = 0.40\nsize = 0.25\ncomplexity = 0.20\nclean = 0.15\nsecurity = 0.10\n",
        "[weights]\nsrp = -0.10\nsize = 0.40\ncomplexity = 0.30\nclean = 0.20\nsecurity = 0.20\n",
        "[weights]\nsrp = 1.20\nsize = 0.0\ncomplexity = 0.0\nclean = 0.0\nsecurity = 0.0\n",
        "[weights]\nsrp = true\n",
        "[weights]\nunknown_dim = 0.10\n",
    ]
    for idx, content in enumerate(cases):
        bad = tmp_path / f"bad_{idx}.toml"
        bad.write_text(content, encoding="utf-8")
        with pytest.raises(ConfigError):
            load_config(bad, project_root=tmp_path, home_dir=tmp_path)


def test_cli_config_error_json_and_stderr_exit_2(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    """CLI exits 2 with stderr message in console mode and structured JSON in --format json mode."""
    bad = tmp_path / "bad_weights.toml"
    bad.write_text(
        "[weights]\nsrp = 0.50\nsize = 0.25\ncomplexity = 0.10\nclean = 0.05\nsecurity = 0.05\n",
        encoding="utf-8",
    )
    src = tmp_path / "a.py"
    src.write_text('"""Doc."""\n', encoding="utf-8")

    rc_console = ch.main([str(src), "--config", str(bad), "--no-git"])
    captured_console = capsys.readouterr()
    assert rc_console == 2
    assert "Configuration error:" in captured_console.err
    assert "0.95" in captured_console.err

    rc_json = ch.main([str(src), "--config", str(bad), "--no-git", "--format", "json"])
    captured_json = capsys.readouterr()
    assert rc_json == 2
    payload = json.loads(captured_json.out)
    assert payload["status"] == "invalid_config"
    assert payload["config_path"] == str(bad)
    assert "0.95" in payload["message"]


def test_python_ast_high_level_and_granular_toggles() -> None:
    """Disabling parent dimensions or granular checks suppresses only their findings/penalties."""
    import ast
    from _code_health.models import FeatureChecks

    noisy_fn = (
        "def messy(a, b, c, d, e, flag=True):\n"
        "    if a:\n"
        "        if b:\n"
        "            if c:\n"
        "                if d:\n"
        "                    return eval('1')\n"
        "    try:\n"
        "        x = open('f').read_text()\n"
        "        print(x)\n"
        "        y = json.loads(x)\n"
        "    except Exception:\n"
        "        pass\n"
        "    if e:\n"
        "        return 1\n"
        "    if flag:\n"
        "        return 2\n"
        "    if a and b:\n"
        "        return 3\n"
        "    return 4\n"
    )
    fn_node = ast.parse(noisy_fn).body[0]
    assert isinstance(fn_node, ast.FunctionDef)

    base = ch.analyze_function_node(fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig())
    assert any("Security:" in f for f in base.findings)
    assert any("bool default" in f for f in base.findings)
    assert any("params=" in f for f in base.findings)
    assert any("nesting depth=" in f for f in base.findings)
    assert any("CC=" in f for f in base.findings)
    assert any("returns=" in f for f in base.findings)
    assert any("docstring" in f for f in base.findings)
    assert any("untyped" in f for f in base.findings)
    assert any("swallowed broad" in f for f in base.findings)

    no_sec = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(security=False))
    )
    assert no_sec.scores.security == 100.0
    assert not any("Security:" in f for f in no_sec.findings)
    assert any("docstring" in f for f in no_sec.findings)

    no_docs = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(docstrings=False))
    )
    assert not any("docstring" in f for f in no_docs.findings)
    assert any("untyped" in f for f in no_docs.findings)

    no_types = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(type_annotations=False))
    )
    assert not any("untyped" in f for f in no_types.findings)
    assert not any("return type" in f for f in no_types.findings)

    no_exc = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(exceptions=False))
    )
    assert not any("swallowed broad" in f for f in no_exc.findings)

    no_size_dim = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(size=False))
    )
    assert no_size_dim.scores.size == 100.0
    assert not any("Size:" in f for f in no_size_dim.findings)

    no_comp_dim = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(complexity=False))
    )
    assert no_comp_dim.scores.complexity == 100.0
    assert not any("Complexity:" in f for f in no_comp_dim.findings)

    no_srp_dim = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(srp=False))
    )
    assert no_srp_dim.scores.srp == 100.0
    assert not any("SRP:" in f for f in no_srp_dim.findings)

    no_clean_dim = ch.analyze_function_node(
        fn_node, noisy_fn.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(clean=False))
    )
    assert no_clean_dim.scores.clean == 100.0
    assert not any("Clean:" in f for f in no_clean_dim.findings)

    # Test assertions toggle
    test_src = "def test_empty():\n    x = 1 + 1\n"
    t_node = ast.parse(test_src).body[0]
    assert isinstance(t_node, ast.FunctionDef)
    t_base = ch.analyze_function_node(t_node, test_src.splitlines(), "tests/test_a.py", True, config=RubricConfig())
    assert any("0 assertions" in f for f in t_base.findings)
    t_off = ch.analyze_function_node(
        t_node, test_src.splitlines(), "tests/test_a.py", True,
        config=RubricConfig(checks=FeatureChecks(test_assertions=False)),
    )
    assert not any("0 assertions" in f for f in t_off.findings)


def test_python_module_git_dry_and_ir_framework_toggles(tmp_path: Path) -> None:
    """Module-level toggles (git, dry, clean, micro_helpers, mid_file_imports) and IR framework_rules work."""
    from _code_health.ir_models import IRCall, IRClass, IRFunction, RulePenalty
    from _code_health.ir_scorer import UniversalIRScorer
    from _code_health.models import FeatureChecks, GitFileStats
    from _code_health.module_engine import ModuleAnalyzer

    mod_file = tmp_path / "src" / "sample.py"
    mod_file.parent.mkdir(parents=True)
    lines = ["x = 1"] * 65 + ["import os"]
    dup_block = [f"    v{i} = payload[{i}] + {i}" for i in range(9)]
    code = (
        "\n".join(lines)
        + "\n\ndef dup_a(payload: list[int]) -> int:\n    \"\"\"A.\"\"\"\n"
        + "\n".join(dup_block)
        + "\n    return v8\n\ndef dup_b(payload: list[int]) -> int:\n    \"\"\"B.\"\"\"\n"
        + "\n".join(dup_block)
        + "\n    return v8\n"
    )
    mod_file.write_text(code, encoding="utf-8")
    gstats = {"src/sample.py": GitFileStats(commits=20, feat_commits=5, cochange_peers=6)}

    base_rep = ModuleAnalyzer(tmp_path, set(), RubricConfig(), gstats).analyze(mod_file)
    assert any("Git Churn:" in f for f in base_rep.findings)
    assert any("mid-file" in f for f in base_rep.findings)
    assert base_rep.duplicate_blocks > 0

    no_git_rep = ModuleAnalyzer(tmp_path, set(), RubricConfig(checks=FeatureChecks(git=False)), gstats).analyze(mod_file)
    assert not any("Git " in f for f in no_git_rep.findings)

    no_mid_rep = ModuleAnalyzer(
        tmp_path, set(), RubricConfig(checks=FeatureChecks(mid_file_imports=False)), gstats
    ).analyze(mod_file)
    assert not any("mid-file" in f for f in no_mid_rep.findings)

    no_dry_rep = ModuleAnalyzer(tmp_path, set(), RubricConfig(checks=FeatureChecks(dry=False)), gstats).analyze(mod_file)
    assert no_dry_rep.duplicate_blocks == 0

    no_clean_rep = ModuleAnalyzer(
        tmp_path, set(), RubricConfig(checks=FeatureChecks(clean=False)), gstats
    ).analyze(mod_file)
    assert no_clean_rep.duplicate_blocks == 0
    assert no_clean_rep.scores.clean == 100.0

    # IR scorer framework_rules + dimension filtering
    class StubProfile:
        name = "stub"

        def evaluate_function(self, func: IRFunction, parent: IRClass | None) -> list[RulePenalty]:
            return [
                RulePenalty("srp", 12.0, "Framework SRP finding"),
                RulePenalty("security", 20.0, "Framework SEC finding"),
            ]

        def evaluate_class(self, cls: IRClass) -> list[RulePenalty]:
            return [RulePenalty("srp", 10.0, "Framework class finding")]

        def map_concern(self, call_name: str) -> str | None:
            return None

        def is_entrypoint_func(self, func: IRFunction) -> bool:
            return False

        def is_test_assert_call(self, call_name: str) -> bool:
            return False

        def extra_concerns(self, func: IRFunction) -> set[str]:
            return set()

        def requires_explicit_return_type(self, func: IRFunction) -> bool:
            return True

        def requires_constructor_docstring(self, cls: IRClass | None) -> bool:
            return True

        def is_lcom4_exempt(self, cls: IRClass) -> bool:
            return False

    fn = IRFunction(
        name="run", qualname="run", lineno=1, end_lineno=5, loc=5, params=[], return_type=None,
        max_nesting=0, cyclomatic_complexity=1, cognitive_complexity=0, returns_count=0,
        calls=[IRCall("eval", lineno=2)], accessed_fields=[], except_handlers=[], is_test=False,
        has_docstring=False,
    )
    ir_base = UniversalIRScorer(RubricConfig(), StubProfile()).score_function(fn, "a.java", False)
    assert any("Framework SRP finding" in f for f in ir_base.findings)
    assert any("Framework SEC finding" in f for f in ir_base.findings)

    ir_no_fw = UniversalIRScorer(
        RubricConfig(checks=FeatureChecks(framework_rules=False)), StubProfile()
    ).score_function(fn, "a.java", False)
    assert not any("Framework " in f for f in ir_no_fw.findings)
    assert any("Security:" in f for f in ir_no_fw.findings)

    ir_no_sec = UniversalIRScorer(
        RubricConfig(checks=FeatureChecks(security=False)), StubProfile()
    ).score_function(fn, "a.java", False)
    assert ir_no_sec.scores.security == 100.0
    assert not any("Framework SEC finding" in f for f in ir_no_sec.findings)
    assert any("Framework SRP finding" in f for f in ir_no_sec.findings)


def test_structured_and_flat_thresholds_dry_equivalence_and_ranges(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    """Structured TOML, pyproject, structured JSON, and legacy flat keys match; ranges enforced."""
    from _code_health.config import ConfigError, load_config

    s_toml = tmp_path / "structured.toml"
    s_toml.write_text(
        "[thresholds]\nmax_ideal_cc = 8\n"
        "[dry]\nmin_tokens = 45\ntype3_similarity = 0.80\nexclude_globs = [\"gen/*.py\"]\n",
        encoding="utf-8",
    )
    pyproj = tmp_path / "pyproject.toml"
    pyproj.write_text(
        "[tool.code_health.thresholds]\nmax_ideal_cc = 8\n"
        "[tool.code_health.dry]\nmin_tokens = 45\ntype3_similarity = 0.80\nexclude_globs = [\"gen/*.py\"]\n",
        encoding="utf-8",
    )
    s_json = tmp_path / "structured.json"
    s_json.write_text(
        json.dumps({
            "thresholds": {"max_ideal_cc": 8},
            "dry": {"min_tokens": 45, "type3_similarity": 0.8, "exclude_globs": ["gen/*.py"]},
        }),
        encoding="utf-8",
    )
    flat_json = tmp_path / "flat.json"
    flat_json.write_text(
        json.dumps({
            "max_ideal_cc": 8,
            "dry_min_tokens": 45,
            "dry_type3_similarity": 0.8,
            "dry_exclude_globs": ["gen/*.py"],
        }),
        encoding="utf-8",
    )

    c_toml = load_config(s_toml, project_root=tmp_path, home_dir=tmp_path)
    c_pyproj = load_config(pyproj, project_root=tmp_path, home_dir=tmp_path)
    c_sjson = load_config(s_json, project_root=tmp_path, home_dir=tmp_path)
    c_flat = load_config(flat_json, project_root=tmp_path, home_dir=tmp_path)
    assert c_toml == c_pyproj == c_sjson == c_flat
    assert c_toml.max_ideal_cc == 8
    assert c_toml.dry_min_tokens == 45
    assert c_toml.dry_type3_similarity == 0.8
    assert c_toml.dry_exclude_globs == ("gen/*.py",)

    bad_cases = [
        "[thresholds]\nmax_ideal_cc = -1\n",
        "[dry]\nmin_tokens = -5\n",
        "[dry]\ntype3_similarity = 1.5\n",
        "[dry]\ntype3_similarity = -0.1\n",
        '[dry]\nexclude_globs = "not-a-list"\n',
        "[dry]\nexclude_globs = [123]\n",
    ]
    for idx, content in enumerate(bad_cases):
        bad = tmp_path / f"range_{idx}.toml"
        bad.write_text(content, encoding="utf-8")
        with pytest.raises(ConfigError):
            load_config(bad, project_root=tmp_path, home_dir=tmp_path)

    bad_cli = tmp_path / "range_0.toml"
    rc = ch.main([str(tmp_path), "--config", str(bad_cli), "--no-git"])
    assert rc == 2
    assert "Configuration error:" in capsys.readouterr().err


def test_repo_root_default_config_matches_builtin_defaults(
    capsys: pytest.CaptureFixture[str], monkeypatch: pytest.MonkeyPatch
) -> None:
    """Repository root .code-health.toml loads cleanly and matches RubricConfig() verbatim."""
    from _code_health.config import load_config

    repo_root = Path(__file__).resolve().parents[2]
    root_cfg = repo_root / ".code-health.toml"
    assert root_cfg.is_file(), "Expected default .code-health.toml at repository root"
    assert load_config(root_cfg, project_root=repo_root) == RubricConfig()

    target = str(repo_root / "scripts" / "_code_health" / "config.py")
    monkeypatch.chdir(repo_root)
    assert ch.main([target, "--no-git", "--format", "json"]) == 0
    out_auto = capsys.readouterr().out

    assert ch.main([target, "--no-git", "--config", str(root_cfg), "--format", "json"]) == 0
    out_explicit = capsys.readouterr().out
    assert out_auto == out_explicit


def test_unreadable_non_utf8_config_raises_config_error(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    """Non-UTF-8 config bytes raise ConfigError and exit 2 instead of an unhandled traceback."""
    from _code_health.config import ConfigError, load_config

    bad = tmp_path / "binary.toml"
    bad.write_bytes(b"\xff\xfe\x00\x01")
    with pytest.raises(ConfigError, match="Could not read"):
        load_config(bad, project_root=tmp_path, home_dir=tmp_path)

    src = tmp_path / "a.py"
    src.write_text('"""Doc."""\n', encoding="utf-8")
    rc = ch.main([str(src), "--config", str(bad), "--no-git"])
    assert rc == 2
    assert "Configuration error:" in capsys.readouterr().err


@pytest.mark.parametrize(
    ("flag", "needle"),
    [
        ("concerns", "mixes "),
        ("external_calls", "fan-out="),
        ("bool_flags", "bool default"),
        ("func_loc", "Size: LOC="),
        ("func_params", "Size: params="),
        ("nesting", "nesting depth="),
        ("cyclomatic", "Complexity: CC="),
        ("cognitive", "Complexity: cognitive="),
        ("returns", "Complexity: returns="),
    ],
)
def test_granular_function_toggles_individually(flag: str, needle: str) -> None:
    """Each granular function-level toggle suppresses only its own finding."""
    import ast
    from _code_health.models import FeatureChecks

    body = "\n".join(f"    v{i} = a + {i}" for i in range(20))
    src = (
        "def heavy(a, b, c, d, e, flag=True):\n"
        '    """Doc."""\n'
        "    open('f').read_text()\n"
        "    print(a)\n"
        "    json.loads('[]')\n"
        "    f1(); f2(); f3(); f4(); f5(); f6(); f7()\n"
        "    if a:\n"
        "        if b:\n"
        "            if c:\n"
        "                if d:\n"
        "                    return 1\n"
        "    if e:\n"
        "        return 2\n"
        "    if flag:\n"
        "        return 3\n"
        f"{body}\n"
        "    return 4\n"
    )
    fn_node = ast.parse(src).body[0]
    assert isinstance(fn_node, ast.FunctionDef)
    base = ch.analyze_function_node(fn_node, src.splitlines(), "src/m.py", False, config=RubricConfig())
    assert any(needle in f for f in base.findings), f"Expected '{needle}' in {base.findings}"
    off = ch.analyze_function_node(
        fn_node, src.splitlines(), "src/m.py", False, config=RubricConfig(checks=FeatureChecks(**{flag: False}))
    )
    assert not any(needle in f for f in off.findings)


@pytest.mark.parametrize(
    ("flag", "needle"),
    [
        ("lcom4", "LCOM4="),
        ("class_methods", "SRP: methods="),
        ("class_attrs", "SRP: self attributes="),
        ("class_loc", "Size: class LOC="),
        ("class_cc", "total class CC="),
        ("fixed_index_packing", "fixed-index list packing"),
    ],
)
def test_granular_class_toggles_individually(flag: str, needle: str) -> None:
    """Each granular class-level toggle suppresses only its own finding."""
    import ast
    from _code_health.models import FeatureChecks

    methods = []
    for i in range(11):
        pad = "\n".join(f"        x_{j} = self.a{i} + {j}" for j in range(18))
        methods.append(
            f"    def m{i}(self, v: int) -> int:\n"
            f'        """M{i}."""\n'
            f"        self.a{i} = v\n"
            f"        if v > 0 and v < 10 and v != 5:\n"
            f"            return 1\n"
            f"{pad}\n"
            f"        return self.a{i}\n"
        )
    pack_m = (
        "    def pack(self) -> None:\n"
        '        """Pack."""\n'
        "        self.buf[0] = 1\n"
        "        self.buf[1] = 2\n"
    )
    cls_src = 'class Big:\n    """Doc."""\n' + "\n".join(methods) + "\n" + pack_m
    cls_node = ast.parse(cls_src).body[0]
    assert isinstance(cls_node, ast.ClassDef)
    base = ch.analyze_class_node(cls_node, cls_src.splitlines(), "src/c.py", False, RubricConfig())
    assert any(needle in f for f in base.findings), f"Expected '{needle}' in {base.findings}"
    off = ch.analyze_class_node(
        cls_node, cls_src.splitlines(), "src/c.py", False, RubricConfig(checks=FeatureChecks(**{flag: False}))
    )
    assert not any(needle in f for f in off.findings)


def test_granular_module_and_ts_ignore_toggles(tmp_path: Path) -> None:
    """file_loc, module_structure, micro_helpers, and ts_ignore toggles suppress only their findings."""
    from _code_health.ir_models import IRModule
    from _code_health.models import FeatureChecks
    from _code_health.module_engine import ModuleAnalyzer, _TargetMeta

    # Python module with 360+ LOC, >15 top-level funcs, and >4 single-use micro-helpers
    micros = [f"def _h{i}(x: int) -> int:\n    return x + {i}\n" for i in range(6)]
    funcs = [f"def f{i}(x: int) -> int:\n    \"\"\"F.\"\"\"\n    return x + {i}\n" for i in range(16)]
    filler = [f"VAL_{i} = {i}" for i in range(320)]
    mod_file = tmp_path / "src" / "big.py"
    mod_file.parent.mkdir(parents=True)
    mod_file.write_text('"""Big."""\n' + "\n".join(micros + funcs + filler) + "\n", encoding="utf-8")

    base = ModuleAnalyzer(tmp_path, set(), RubricConfig(), None).analyze(mod_file)
    assert any("Size: file LOC=" in f for f in base.findings)
    assert any("top-level functions" in f for f in base.findings)
    assert any("micro-helpers" in f for f in base.findings)

    for flag, needle in (
        ("file_loc", "Size: file LOC="),
        ("module_structure", "top-level functions"),
        ("micro_helpers", "micro-helpers"),
    ):
        rep = ModuleAnalyzer(tmp_path, set(), RubricConfig(checks=FeatureChecks(**{flag: False})), None).analyze(mod_file)
        assert not any(needle in f for f in rep.findings)

    # ts_ignore toggle on IRModule
    ir_mod = IRModule(
        file_path="src/a.ts", language="typescript", is_test=False, loc=10,
        imports=[], classes=[], functions=[], has_docstring=True, ts_ignore_count=2,
    )
    meta = _TargetMeta(tmp_path / "src" / "a.ts", "src/a.ts", False, None)
    ts_base = ModuleAnalyzer(tmp_path, set(), RubricConfig(), None)._score_ir_module(ir_mod, meta)
    assert any("@ts-ignore" in f for f in ts_base.findings)
    ts_off = ModuleAnalyzer(
        tmp_path, set(), RubricConfig(checks=FeatureChecks(ts_ignore=False)), None
    )._score_ir_module(ir_mod, meta)
    assert not any("@ts-ignore" in f for f in ts_off.findings)

