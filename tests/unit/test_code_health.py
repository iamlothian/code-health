"""Unit tests for the standalone deterministic Code Health Analyzer (scripts/code_health.py)."""

from __future__ import annotations

import ast
import importlib.util
import json
from pathlib import Path
import sys
from typing import Any

import pytest


def _load_code_health():
    script_path = Path(__file__).resolve().parents[2] / "scripts" / "code_health.py"
    spec = importlib.util.spec_from_file_location("code_health", script_path)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod
    spec.loader.exec_module(mod)
    return mod


def test_clean_small_function_scores_grade_a() -> None:
    ch = _load_code_health()
    code = '''
def calculate_discount(price: float, rate: float) -> float:
    """Compute discounted price."""
    if rate <= 0:
        return price
    return price * (1.0 - rate)
'''
    tree = ast.parse(code)
    fn_node = tree.body[0]
    assert isinstance(fn_node, ast.FunctionDef)
    report = ch.analyze_function_node(
        fn_node,
        code.splitlines(),
        "src/pricing.py",
        is_test=False,
        config=ch.RubricConfig(),
    )
    assert report.scores.grade == "A"
    assert report.scores.composite >= 95.0
    assert report.cyclomatic_complexity == 2
    assert report.findings == []


def test_bloated_complex_function_penalizes_srp_size_complexity_clean_security() -> None:
    ch = _load_code_health()
    body_lines = ["def mega_handler(raw_path, flag=True, a=1, b=2, c=3, d=4):"]
    body_lines.append("    p = Path(raw_path)")
    body_lines.append('    p.write_text("dirty")')
    body_lines.append('    subprocess.run("git checkout " + raw_path, shell=True)')
    body_lines.append("    data = yaml.load(p.read_text())")
    body_lines.append("    console.print(data)")
    for i in range(55):
        body_lines.append(f"    if a == {i}:")
        body_lines.append("        if b > 0:")
        body_lines.append("            if c > 0:")
        body_lines.append("                if d > 0:")
        body_lines.append(f"                    print({i})")
    body_lines.append("    try:")
    body_lines.append("        pass")
    body_lines.append("    except Exception:")
    body_lines.append("        pass")
    code = "\n".join(body_lines)
    tree = ast.parse(code)
    fn_node = tree.body[0]
    assert isinstance(fn_node, ast.FunctionDef)
    report = ch.analyze_function_node(
        fn_node,
        code.splitlines(),
        "src/handler.py",
        is_test=False,
        config=ch.RubricConfig(),
    )
    assert report.scores.srp < 70.0
    assert report.scores.size < 50.0
    assert report.scores.complexity < 50.0
    assert report.scores.clean < 70.0
    assert report.scores.security < 60.0
    assert any("LOC=" in f for f in report.findings)
    assert any("shell=True" in f or "yaml.load" in f for f in report.findings)


def test_cli_decorated_entrypoint_exempts_boolean_defaults_and_allows_6_params() -> None:
    ch = _load_code_health()
    code = '''
@app.command("run")
def run_cmd(a: str, b: str, c: str, d: str, e: bool = False, f: bool = True) -> None:
    """CLI entrypoint."""
    return None
'''
    tree = ast.parse(code)
    fn_node = tree.body[0]
    assert isinstance(fn_node, ast.FunctionDef)
    report = ch.analyze_function_node(
        fn_node,
        code.splitlines(),
        "src/cli.py",
        is_test=False,
        config=ch.RubricConfig(),
    )
    assert report.scores.size == 100.0
    assert not any("bool default" in f for f in report.findings)


def test_lcom4_cohesive_vs_disconnected_class() -> None:
    ch = _load_code_health()
    cohesive_code = "\n".join([
        "class CohesiveService:",
        '    """Single responsibility service."""',
        "    def __init__(self, db: str) -> None:",
        "        self.db = db",
        "    def fetch(self, key: str) -> str:",
        '        """Fetch item."""',
        '        return f"{self.db}:{key}"',
        "    def save(self, key: str, val: str) -> str:",
        '        """Save item."""',
        "        return self.fetch(key) + val",
    ])
    disconnected_code = "\n".join([
        "class DisconnectedGodClass:",
        '    """Does two unrelated things."""',
        "    def a1(self) -> int:",
        '        """Group A1."""',
        "        return self.x + 1",
        "    def a2(self) -> int:",
        '        """Group A2."""',
        "        return self.x + 2",
        "    def b1(self) -> str:",
        '        """Group B1."""',
        "        return self.y.strip()",
        "    def b2(self) -> str:",
        '        """Group B2."""',
        "        return self.y.lower()",
    ])
    c_node = ast.parse(cohesive_code).body[0]
    d_node = ast.parse(disconnected_code).body[0]
    assert isinstance(c_node, ast.ClassDef) and isinstance(d_node, ast.ClassDef)
    c_rep = ch.analyze_class_node(c_node, cohesive_code.splitlines(), "src/svc.py", False, ch.RubricConfig())
    d_rep = ch.analyze_class_node(d_node, disconnected_code.splitlines(), "src/god.py", False, ch.RubricConfig())
    assert c_rep.lcom4 == 1 and c_rep.scores.grade == "A"
    assert d_rep.lcom4 == 2 and d_rep.scores.srp < c_rep.scores.srp
    assert any("LCOM4=2" in f for f in d_rep.findings)


def test_pydantic_model_and_small_class_exempt_from_lcom4() -> None:
    ch = _load_code_health()
    model_code = '''
class UserModel(BaseModel):
    """Pydantic model with validator methods."""
    name: str
    def v1(self) -> str:
        """Validator 1."""
        return "a"
    def v2(self) -> str:
        """Validator 2."""
        return "b"
    def v3(self) -> str:
        """Validator 3."""
        return "c"
'''
    m_node = ast.parse(model_code).body[0]
    assert isinstance(m_node, ast.ClassDef)
    m_rep = ch.analyze_class_node(
        m_node, model_code.splitlines(), "src/models.py", False, ch.RubricConfig()
    )
    assert m_rep.lcom4 == 1
    assert m_rep.scores.grade == "A"


def test_empty_init_py_scores_100(tmp_path: Path) -> None:
    ch = _load_code_health()
    init_file = tmp_path / "src" / "pkg" / "__init__.py"
    init_file.parent.mkdir(parents=True)
    init_file.write_text('"""Package."""\n', encoding="utf-8")
    rep = ch.analyze_file(init_file, tmp_path, {"pkg"}, ch.RubricConfig(), git_stats=None)
    assert rep.scores.composite == 100.0
    assert rep.scores.grade == "A"


def test_cli_single_file_and_folder_and_json_output(tmp_path: Path, capsys: Any) -> None:
    ch = _load_code_health()
    pkg = tmp_path / "sample_pkg"
    pkg.mkdir()
    f1 = pkg / "mod.py"
    f1.write_text(
        '"""Sample module."""\n\ndef add(a: int, b: int) -> int:\n    """Add."""\n    return a + b\n',
        encoding="utf-8",
    )
    # 1. Single file console mode
    rc = ch.main([str(f1), "--no-git"])
    out = capsys.readouterr().out
    assert rc == 0
    assert "mod.py" in out
    assert "add" in out

    # 2. Folder JSON mode + --json-out + --markdown-out
    json_out = tmp_path / "scorecard.json"
    md_out = tmp_path / "report.md"
    rc2 = ch.main(
        [
            str(pkg),
            "--no-git",
            "--format",
            "json",
            "--json-out",
            str(json_out),
            "--markdown-out",
            str(md_out),
        ]
    )
    out2 = capsys.readouterr().out
    data = json.loads(out2)
    assert rc2 == 0 and data["files_count"] == 1
    assert json_out.is_file() and md_out.is_file()
    assert "mod.py" in md_out.read_text(encoding="utf-8")

    # 3. --fail-under gate returns non-zero when threshold exceeds score
    rc3 = ch.main([str(f1), "--no-git", "--fail-under", "101.0"])
    assert rc3 == 1


def test_dataclass_allows_up_to_12_attrs_while_regular_class_penalizes_over_7() -> None:
    ch = _load_code_health()
    fields = "\n".join(f"    f{i}: int" for i in range(10))
    dc_code = f'from dataclasses import dataclass\n\n@dataclass(slots=True)\nclass BigOrder:\n    """Order DTO."""\n{fields}\n'
    reg_assigns = "\n".join(f"        self.f{i} = {i}" for i in range(10))
    reg_code = f'class BigEngine:\n    """Regular class."""\n    def __init__(self) -> None:\n        """Init."""\n{reg_assigns}\n'
    dc_node = ast.parse(dc_code).body[1]
    reg_node = ast.parse(reg_code).body[0]
    assert isinstance(dc_node, ast.ClassDef) and isinstance(reg_node, ast.ClassDef)
    dc_rep = ch.analyze_class_node(dc_node, dc_code.splitlines(), "src/m.py", False, ch.RubricConfig())
    reg_rep = ch.analyze_class_node(reg_node, reg_code.splitlines(), "src/e.py", False, ch.RubricConfig())
    assert not any("self attributes=" in f for f in dc_rep.findings)
    assert any("self attributes=" in f for f in reg_rep.findings)


def test_fixed_index_list_packing_penalized_while_dynamic_indexing_clean() -> None:
    ch = _load_code_health()
    packed = "\n".join([
        "class PackedBook:",
        '    """Packs counters into list."""',
        "    def __init__(self) -> None:",
        '        """Init."""',
        "        self.stats = [0, 0]",
        "    def bump(self, px: int) -> None:",
        '        """Update."""',
        "        self.stats[0] += 1",
        "        self.stats[1] = px",
    ])
    dynamic = "\n".join([
        "class DynamicArr:",
        '    """Uses dynamic index."""',
        "    def __init__(self) -> None:",
        '        """Init."""',
        "        self.items = [0, 0]",
        "    def put(self, idx: int, val: int) -> None:",
        '        """Update."""',
        "        self.items[idx] = val",
    ])
    p_node = ast.parse(packed).body[0]
    d_node = ast.parse(dynamic).body[0]
    assert isinstance(p_node, ast.ClassDef) and isinstance(d_node, ast.ClassDef)
    p_rep = ch.analyze_class_node(p_node, packed.splitlines(), "src/p.py", False, ch.RubricConfig())
    d_rep = ch.analyze_class_node(d_node, dynamic.splitlines(), "src/d.py", False, ch.RubricConfig())
    assert any("fixed-index list packing on self.stats" in f for f in p_rep.findings)
    assert not any("fixed-index list packing" in f for f in d_rep.findings)


def test_single_use_micro_helper_sprawl_penalized_while_reused_helpers_clean(tmp_path: Path) -> None:
    ch = _load_code_health()
    helpers = "\n".join(f'def _h{i}(x: int) -> int:\n    return x + {i}\n' for i in range(6))
    single_calls = " + ".join(f"_h{i}(v)" for i in range(6))
    sprawl_code = f'"""Mod."""\n\n{helpers}\ndef run(v: int) -> int:\n    """Run."""\n    return {single_calls}\n'
    reused_calls = " + ".join(f"_h{i}(v) + _h{i}(v + 1)" for i in range(6))
    reused_code = f'"""Mod."""\n\n{helpers}\ndef run(v: int) -> int:\n    """Run."""\n    return {reused_calls}\n'
    f_sprawl = tmp_path / "sprawl.py"
    f_reused = tmp_path / "reused.py"
    f_sprawl.write_text(sprawl_code, encoding="utf-8")
    f_reused.write_text(reused_code, encoding="utf-8")
    r_sprawl = ch.analyze_file(f_sprawl, tmp_path, set(), ch.RubricConfig())
    r_reused = ch.analyze_file(f_reused, tmp_path, set(), ch.RubricConfig())
    assert any("single-use micro-helpers" in f for f in r_sprawl.findings)
    assert not any("single-use micro-helpers" in f for f in r_reused.findings)


def test_single_file_cli_flag_relaxes_file_loc_and_multi_class_bloat(tmp_path: Path, capsys: Any) -> None:
    ch = _load_code_health()
    classes = "\n".join(
        f'class Part{i}:\n    """Part {i}."""\n    def val(self) -> int:\n        """Get."""\n        return {i}\n'
        for i in range(6)
    )
    filler = "\n".join(f"X_{i} = {i}" for i in range(380))
    script = tmp_path / "standalone.py"
    script.write_text(f'"""Standalone tool."""\n\n{classes}\n{filler}\n', encoding="utf-8")
    ch.main([str(script), "--no-git", "--format", "json"])
    norm = json.loads(capsys.readouterr().out)
    ch.main([str(script), "--no-git", "--single-file", "--format", "json"])
    single = json.loads(capsys.readouterr().out)
    assert any("file LOC=" in f for f in norm["files"][0]["findings"])
    assert any("non-model classes" in f for f in norm["files"][0]["findings"])
    assert not any("file LOC=" in f for f in single["files"][0]["findings"])
    assert not any("non-model classes" in f for f in single["files"][0]["findings"])


def test_ts_single_use_micro_helper_sprawl_penalized_while_exports_and_reused_clean(
    tmp_path: Path, capsys: Any
) -> None:
    pytest.importorskip("tree_sitter_typescript")
    ch = _load_code_health()
    priv_helpers = "\n".join(f"function h{i}(x: number): number {{ return x + {i}; }}" for i in range(6))
    exp_helpers = "\n".join(
        f"/** Public helper {i}. */\nexport function h{i}(x: number): number {{ return x + {i}; }}" for i in range(6)
    )
    single_calls = " + ".join(f"h{i}(v)" for i in range(6))
    reused_calls = " + ".join(f"h{i}(v) + h{i}(v + 1)" for i in range(6))

    p_sprawl = tmp_path / "sprawl.ts"
    p_reused = tmp_path / "reused.ts"
    p_export = tmp_path / "exported.ts"
    p_sprawl.write_text(f"{priv_helpers}\nexport function run(v: number): number {{\n  return {single_calls};\n}}\n", encoding="utf-8")
    p_reused.write_text(f"{priv_helpers}\nexport function run(v: number): number {{\n  return {reused_calls};\n}}\n", encoding="utf-8")
    p_export.write_text(f"{exp_helpers}\nexport function run(v: number): number {{\n  return {single_calls};\n}}\n", encoding="utf-8")

    reports = []
    for path in (p_sprawl, p_reused, p_export):
        ch.main([str(path), "--no-git", "--format", "json"])
        reports.append(json.loads(capsys.readouterr().out)["files"][0]["findings"])
    assert any("single-use micro-helpers" in f for f in reports[0])
    assert not any("single-use micro-helpers" in f for f in reports[1])
    assert not any("single-use micro-helpers" in f for f in reports[2])


def test_ts_fixed_index_array_packing_penalized_while_dynamic_indexing_clean(
    tmp_path: Path, capsys: Any
) -> None:
    pytest.importorskip("tree_sitter_typescript")
    ch = _load_code_health()
    packed = tmp_path / "packed.ts"
    dynamic = tmp_path / "dynamic.ts"
    packed.write_text(
        "/** Packed stats. */\nexport class PackedBook {\n  private stats: number[] = [0, 0];\n"
        "  /** Bump stats. */\n  public bump(px: number): void {\n    this.stats[0] += 1;\n    this.stats[1] = px;\n  }\n}\n",
        encoding="utf-8",
    )
    dynamic.write_text(
        "/** Dynamic array. */\nexport class DynamicArr {\n  private items: number[] = [0, 0];\n"
        "  /** Update slot. */\n  public put(idx: number, val: number): void {\n    this.items[idx] = val;\n  }\n}\n",
        encoding="utf-8",
    )
    ch.main([str(packed), "--no-git", "--format", "json"])
    p_findings = json.loads(capsys.readouterr().out)["files"][0]["classes"][0]["findings"]
    ch.main([str(dynamic), "--no-git", "--format", "json"])
    d_findings = json.loads(capsys.readouterr().out)["files"][0]["classes"][0]["findings"]
    assert any("fixed-index array packing on this.stats" in f for f in p_findings)
    assert not any("fixed-index array packing" in f for f in d_findings)


def test_ts_data_holder_class_allows_12_fields_and_single_file_exempts_private_jsdoc(
    tmp_path: Path, capsys: Any
) -> None:
    pytest.importorskip("tree_sitter_typescript")
    ch = _load_code_health()
    fields = "\n".join(f"  public readonly f{i}: number;" for i in range(10))
    params = ", ".join(f"f{i}: number" for i in range(4))
    assigns = "\n".join(f"    this.f{i} = {i};" for i in range(10))
    ts_file = tmp_path / "holder.ts"
    ts_file.write_text(
        f"/** Data holder. */\nexport class OrderData {{\n{fields}\n  constructor({params}) {{\n{assigns}\n  }}\n}}\n\n"
        "/** Service. */\nexport class Service {\n  private val = 1;\n"
        "  /** Public call. */\n  public readVal(): number {\n    const res = this.helper();\n    return res;\n  }\n"
        "  private helper(): number {\n    return this.val;\n  }\n}\n",
        encoding="utf-8",
    )
    ch.main([str(ts_file), "--no-git", "--format", "json"])
    norm_cls = json.loads(capsys.readouterr().out)["files"][0]["classes"]
    ch.main([str(ts_file), "--no-git", "--single-file", "--format", "json"])
    single_cls = json.loads(capsys.readouterr().out)["files"][0]["classes"]
    assert not any("self attributes=" in f for f in norm_cls[0]["findings"])
    assert any("missing public docstring" in f for f in norm_cls[1]["methods"][1]["findings"])
    assert not any("missing public docstring" in f for f in single_cls[1]["methods"][1]["findings"])


def test_ts_single_file_raises_ideal_file_loc_to_750(tmp_path: Path, capsys: Any) -> None:
    pytest.importorskip("tree_sitter_typescript")
    ch = _load_code_health()
    consts = "\n".join(f"const K_{i}: number = {i};" for i in range(690))
    ts_file = tmp_path / "big_single.ts"
    ts_file.write_text(
        f"{consts}\n/** Entry. */\nexport function main(x: number): number {{\n  return x + K_0;\n}}\n",
        encoding="utf-8",
    )
    ch.main([str(ts_file), "--no-git", "--format", "json"])
    norm = json.loads(capsys.readouterr().out)["files"][0]["findings"]
    ch.main([str(ts_file), "--no-git", "--single-file", "--format", "json"])
    single = json.loads(capsys.readouterr().out)["files"][0]["findings"]
    assert any("file LOC=" in f for f in norm)
    assert not any("file LOC=" in f for f in single)



