"""Module-level AST, duplicate detection, and git history analyzers."""

from __future__ import annotations

import ast
from collections import defaultdict
from dataclasses import dataclass, field
import importlib
from pathlib import Path
import subprocess

from _code_health.ast_engine import (
    UnitScorer,
    count_effective_loc,
    docstring_lines,
    has_exempt_base,
)
from _code_health.dry_engine import (
    DryAnalyzer,
    PyTokenMeta,
    TokenInterner,
    apply_dry_metrics,
    extract_python_tokens,
)
from _code_health.ir_scorer import UniversalIRScorer
from _code_health.models import (
    AnalysisContext,
    ClassReport,
    DimensionScores,
    FileReport,
    FunctionReport,
    GitFileStats,
    RubricConfig,
    penalty_item,
)
from _code_health.profiles import resolve_active_profiles

_NATIVE_PARSERS: dict[str, tuple[str, str]] = {
    ".java": ("_code_health.java_parser", "parse_java_file"),
    ".js": ("_code_health.js_parser", "parse_javascript_file"),
    ".jsx": ("_code_health.js_parser", "parse_javascript_file"),
    ".mjs": ("_code_health.js_parser", "parse_javascript_file"),
    ".cjs": ("_code_health.js_parser", "parse_javascript_file"),
    ".ts": ("_code_health.ts_parser", "parse_typescript_file"),
    ".tsx": ("_code_health.ts_parser", "parse_typescript_file"),
    ".mts": ("_code_health.ts_parser", "parse_typescript_file"),
    ".cts": ("_code_health.ts_parser", "parse_typescript_file"),
}


@dataclass(frozen=True)
class _ModuleMetrics:
    """Internal bundle of module-level structural metrics."""

    tree: ast.Module
    loc: int
    is_test: bool
    non_exempt_cls: int
    fn_cnt: int
    imp_cnt: int
    mid_imp: int
    gstat: GitFileStats | None
    micro_helpers: int = 0


def _count_single_use_micro_helpers(tree: ast.Module, functions: list[FunctionReport]) -> int:
    """Count private top-level functions (<=3 LOC) referenced at most once in the module."""
    candidates = {
        f.name for f in functions if f.name.startswith("_") and not f.name.startswith("__") and f.loc <= 3
    }
    if not candidates:
        return 0
    counts: dict[str, int] = defaultdict(int)
    for node in ast.walk(tree):
        if isinstance(node, ast.Name) and node.id in candidates:
            counts[node.id] += 1
    return sum(1 for name in candidates if counts[name] <= 1)


def _file_loc_penalty(loc: int, cfg: RubricConfig, language: str = "python") -> tuple[float, list[str]]:
    """Compute file LOC size penalty respecting --single-file mode."""
    base_ideal, base_mid = (750, 1050) if language in {"typescript", "java"} else (600, 900)
    ideal = max(cfg.max_ideal_file_loc, base_ideal) if cfg.single_file_mode else cfg.max_ideal_file_loc
    mid = max(cfg.max_mid_file_loc, base_mid) if cfg.single_file_mode else cfg.max_mid_file_loc
    loc_pen = round(max(0, min(loc, mid) - ideal) * 0.15 + max(0, loc - mid) * 0.25, 1)
    return penalty_item(loc_pen, 1.0, f"Size: file LOC={loc} (>{ideal})", cap=100.0)


def _count_ir_single_use_micro_helpers(ir_mod: object) -> int:
    """Count private or unexported <=4 LOC IR helpers invoked at most once across the module."""
    top_fns = list(getattr(ir_mod, "functions", []))
    classes = list(getattr(ir_mod, "classes", []))
    counts: dict[str, int] = defaultdict(int)
    for fn in top_fns + [m for c in classes for m in getattr(c, "methods", [])]:
        for call in fn.calls:
            counts[call.name.split(".")[-1]] += 1
    top_micro = sum(
        1 for f in top_fns
        if "." not in f.qualname and "export" not in f.modifiers and f.loc <= 4 and counts[f.name] <= 1
    )
    cls_micro = sum(
        1 for c in classes for m in getattr(c, "methods", [])
        if m.name != "constructor" and ("private" in m.modifiers or m.name.startswith("_"))
        and m.loc <= 4 and counts[m.name] <= 1
    )
    return top_micro + cls_micro


@dataclass(frozen=True, slots=True)
class _TargetMeta:
    resolved: Path
    rel_path: str
    is_test: bool
    gstat: GitFileStats | None


@dataclass
class _GitLogAccumulator:
    """Accumulator for parsing git log commit blocks."""

    commits: dict[str, int] = field(default_factory=lambda: defaultdict(int))
    feats: dict[str, int] = field(default_factory=lambda: defaultdict(int))
    authors: dict[str, str] = field(default_factory=dict)
    cochanges: dict[str, dict[str, int]] = field(default_factory=lambda: defaultdict(lambda: defaultdict(int)))
    radii: dict[str, list[int]] = field(default_factory=lambda: defaultdict(list))

    def record_block(self, lines: list[str]) -> None:
        """Record a single parsed git commit block."""
        header = lines[0].split("|", 2) + ["", ""]
        feat_inc = int(header[2].lower().startswith("feat"))
        files = [ln.replace("\\", "/") for ln in lines[1:]]
        source_files = [
            f for f in files
            if f.endswith((".py", ".java", ".js", ".jsx", ".mjs", ".cjs", ".ts", ".tsx", ".mts", ".cts"))
            and not f.endswith((".d.ts", ".d.mts", ".d.cts"))
        ]
        for f in source_files:
            self.commits[f] += 1
            self.feats[f] += feat_inc
            self.authors.setdefault(f, header[1])
            self.radii[f].append(len(files))
            for peer in set(source_files) - {f}:
                self.cochanges[f][peer] += 1

    def to_stats(self) -> dict[str, GitFileStats]:
        """Convert accumulated counts into per-file GitFileStats."""
        return {
            f: GitFileStats(
                cnt, self.feats[f], sum(1 for c in self.cochanges[f].values() if c >= 3),
                round(sum(self.radii[f]) / len(self.radii[f]), 1), self.authors.get(f, ""),
            )
            for f, cnt in self.commits.items()
        }


def is_test_file_path(rel_path: str) -> bool:
    """Determine generically if a relative POSIX path is a test file."""
    parts = rel_path.replace("\\", "/").split("/")
    fname = parts[-1]
    is_py = fname.startswith("test_") or fname.endswith("_test.py") or fname == "conftest.py"
    is_java = fname.endswith(("Test.java", "Tests.java", "IT.java"))
    is_js = (
        fname.endswith((
            ".test.js", ".spec.js", "_test.js",
            ".test.jsx", ".spec.jsx", "_test.jsx",
            ".test.mjs", ".spec.mjs", ".test.cjs", ".spec.cjs",
        ))
        or (fname.startswith("test_") and fname.endswith((".js", ".jsx", ".mjs", ".cjs")))
    )
    is_ts = (
        fname.endswith((".test.ts", ".spec.ts", "_test.ts", ".test.tsx", ".spec.tsx", "_test.tsx", ".test.mts", ".spec.mts", "_test.mts", ".test.cts", ".spec.cts", "_test.cts"))
        or (fname.startswith("test_") and fname.endswith((".ts", ".tsx", ".mts", ".cts")))
    )
    is_test_dir = bool({"tests", "test", "__tests__"} & set(parts))
    return is_test_dir or is_py or is_java or is_js or is_ts


def collect_git_stats(repo_root: Path) -> dict[str, GitFileStats]:
    """Collect commit churn, feat touch count, and co-change coupling per file from git log."""
    try:
        res = subprocess.run(
            ["git", "log", "--no-merges", "--name-only", "--pretty=format:COMMIT:%H|%an|%s"],
            cwd=repo_root, capture_output=True, text=True, check=True, encoding="utf-8", errors="replace",
        )
    except (subprocess.SubprocessError, OSError):
        return {}
    return _parse_git_log_output(res.stdout)


def _parse_git_log_output(stdout: str) -> dict[str, GitFileStats]:
    """Parse git log output into per-file GitFileStats."""
    acc = _GitLogAccumulator()
    for block in stdout.split("COMMIT:"):
        lines = list(filter(None, (ln.strip() for ln in block.splitlines())))
        if len(lines) >= 2:
            acc.record_block(lines)
    return acc.to_stats()


def _import_node_modules(node: ast.AST) -> list[str]:
    """Extract imported module names from an Import or ImportFrom node."""
    if isinstance(node, ast.Import):
        return [a.name for a in node.names]
    if isinstance(node, ast.ImportFrom) and node.module and node.module != "__future__":
        return [node.module]
    return []


def _extract_module_imports(tree: ast.Module, internal_packages: set[str]) -> tuple[list[str], int]:
    """Return (sorted_internal_imports, mid_file_imports_count)."""
    nodes = list(ast.walk(tree))
    pairs = [(getattr(n, "lineno", 1), m) for n in nodes for m in _import_node_modules(n)]
    mid = sum(1 for ln, _ in pairs if ln > 60)
    internal = sorted({m for _, m in pairs if m.split(".")[0] in internal_packages})
    return internal, mid


def _fn_bound(node: ast.FunctionDef | ast.AsyncFunctionDef, prefix: str = "") -> tuple[str, int, int, int]:
    end = getattr(node, "end_lineno", node.lineno) or node.lineno
    qual = f"{prefix}.{node.name}" if prefix else node.name
    return qual, node.lineno, end, end - node.lineno + 1


def _py_block_bounds(tree: ast.Module) -> tuple[tuple[str, int, int, int], ...]:
    """Return bounded (qualname, start_line, end_line, loc) spans for functions and methods."""
    bounds: list[tuple[str, int, int, int]] = []
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            bounds.append(_fn_bound(node))
        elif isinstance(node, ast.ClassDef):
            bounds.extend(_fn_bound(c, node.name) for c in node.body if isinstance(c, (ast.FunctionDef, ast.AsyncFunctionDef)))
    return tuple(bounds)


class ModuleAnalyzer:
    """Evaluates a Python module/file across AST units, imports, DRY, and git churn."""

    def __init__(
        self,
        repo_root: Path,
        internal_packages: set[str],
        config: RubricConfig,
        git_stats: dict[str, GitFileStats] | None,
        lang_override: str | None = None,
        framework_override: str | None = None,
    ) -> None:
        self.repo_root = repo_root.resolve()
        self.internal_packages = internal_packages
        self.cfg = config
        self.git_stats = git_stats
        self.lang_override = lang_override
        self.framework_override = framework_override

    def analyze(self, file_path: Path) -> FileReport:
        """Analyze a single Python, Java, JS, or TS file including local intra-file DRY."""
        return self.analyze_with_stream(file_path, run_local_dry=True)[0]

    def analyze_with_stream(
        self, file_path: Path, interner: object = None, run_local_dry: bool = True
    ) -> tuple[FileReport, object]:
        """Analyze a file and optionally extract its normalized DRY token stream."""
        resolved = file_path.resolve()
        rel_path = resolved.relative_to(self.repo_root).as_posix() if resolved.is_relative_to(self.repo_root) else resolved.name
        is_test = is_test_file_path(rel_path)
        gstat = self.git_stats.get(rel_path) if self.git_stats else None
        meta = _TargetMeta(resolved, rel_path, is_test, gstat)
        do_dry = run_local_dry and self.cfg.checks.dry and self.cfg.checks.clean
        active_interner = interner if interner is not None else (TokenInterner(self.cfg.dry_exclude_globs) if do_dry else None)
        if resolved.suffix.lower() in _NATIVE_PARSERS:
            report, stream = self._analyze_native(meta, active_interner)
        else:
            report, stream = self._analyze_python(meta, active_interner)
        if do_dry and stream is not None:
            per_file, _ = DryAnalyzer(self.cfg).analyze([stream])  # type: ignore[list-item]
            if report.file_path in per_file:
                report = apply_dry_metrics(report, per_file[report.file_path], self.cfg)
        return report, stream

    def _analyze_python(self, meta: _TargetMeta, interner: object) -> tuple[FileReport, object]:
        raw_text = meta.resolved.read_text(encoding="utf-8", errors="replace")
        lines = raw_text.splitlines()
        tree = ast.parse(raw_text, filename=meta.rel_path)
        if self._is_empty_init(meta.resolved.name, tree, lines):
            return FileReport(meta.rel_path, meta.is_test, 0, [], 0, 0, meta.gstat, DimensionScores.from_raw((100, 100, 100, 100, 100), self.cfg)), None
        classes, functions, non_exempt_cls = self._analyze_units(tree, lines, meta.rel_path, meta.is_test)
        loc = count_effective_loc(tree, lines)
        int_imports, mid_imports = _extract_module_imports(tree, self.internal_packages)
        micro_helpers = 0 if meta.is_test else _count_single_use_micro_helpers(tree, functions)
        m_info = _ModuleMetrics(
            tree, loc, meta.is_test, non_exempt_cls, len(functions), len(int_imports), mid_imports, meta.gstat, micro_helpers
        )
        mod_scores, findings = self._score_module(m_info)
        scores = self._blend_scores(mod_scores, classes, functions)
        stream = None
        if isinstance(interner, TokenInterner):
            stream = extract_python_tokens(tree, raw_text, PyTokenMeta(meta.rel_path, meta.is_test, loc, _py_block_bounds(tree)), interner)
        report = FileReport(meta.rel_path, meta.is_test, loc, int_imports, 0, mid_imports, meta.gstat, scores, findings, classes, functions)
        return report, stream

    def _analyze_native(self, meta: _TargetMeta, interner: object = None) -> tuple[FileReport, object]:
        mod_path, fn_name = _NATIVE_PARSERS[meta.resolved.suffix.lower()]
        parse_fn = getattr(importlib.import_module(mod_path), fn_name)
        ir_mod = parse_fn(meta.resolved, meta.rel_path, meta.is_test, interner=interner)
        stream = getattr(ir_mod, "token_stream", None)
        setattr(ir_mod, "token_stream", None)
        return self._score_ir_module(ir_mod, meta), stream

    def _score_ir_module(self, ir_mod: object, meta: _TargetMeta) -> FileReport:
        resolved, rel_path, is_test, gstat = meta.resolved, meta.rel_path, meta.is_test, meta.gstat
        syntax_errs = getattr(ir_mod, "syntax_errors", [])
        loc = ir_mod.loc  # type: ignore[attr-defined]
        if syntax_errs:
            findings = [f"Syntax: parse error at L{ln}" for ln in syntax_errs]
            return FileReport(rel_path, is_test, loc, [], 0, 0, gstat, DimensionScores.from_raw((0.0, 0.0, 0.0, 0.0, 0.0), self.cfg), findings)

        unit_fns = list(getattr(ir_mod, "functions", [])) + [m for c in getattr(ir_mod, "classes", []) for m in getattr(c, "methods", [])]
        profile = resolve_active_profiles(
            self.repo_root,
            resolved,
            lang_override=self.lang_override,
            framework_override=self.framework_override,
            imports=getattr(ir_mod, "imports", []),
            has_jsx=any(getattr(fn, "jsx_elements_count", 0) > 0 for fn in unit_fns),
            directives=getattr(ir_mod, "directives", []),
        )
        scorer = UniversalIRScorer(self.cfg, profile)
        classes = [scorer.score_class(c, rel_path, is_test) for c in ir_mod.classes]  # type: ignore[attr-defined]
        functions = [scorer.score_function(f, rel_path, is_test) for f in ir_mod.functions]  # type: ignore[attr-defined]

        chk = self.cfg.checks
        srp_pen, g_findings = self._score_git_srp(gstat) if (gstat and chk.enabled("git", "srp")) else (0.0, [])
        p_loc, f_loc = _file_loc_penalty(loc, self.cfg, language=getattr(ir_mod, "language", "python")) if chk.enabled("file_loc", "size") else (0.0, [])
        ts_ig = getattr(ir_mod, "ts_ignore_count", 0) * int(chk.enabled("ts_ignore", "clean"))
        p_ts, f_ts = penalty_item(
            ts_ig, 10.0, f"Clean (TS): {ts_ig} '@ts-ignore'/'@ts-nocheck' directive(s) suppress compiler checks", cap=20.0
        )
        micro_cnt = 0 if is_test else _count_ir_single_use_micro_helpers(ir_mod)
        p_micro, f_micro = penalty_item(
            (micro_cnt - self.cfg.max_ideal_micro_helpers) * int(chk.enabled("micro_helpers", "clean")),
            3.0,
            f"Clean: {micro_cnt} single-use micro-helpers (<=4 LOC, >{self.cfg.max_ideal_micro_helpers}) — avoid artificial fragmentation",
            cap=18.0,
        )

        mod_penalties = profile.evaluate_module(ir_mod) if chk.framework_rules else []
        dim_pens = {"srp": 0.0, "size": 0.0, "clean": 0.0, "security": 0.0}
        mod_findings: list[str] = []
        for p in mod_penalties:
            if p.dimension in dim_pens and getattr(chk, p.dimension, True):
                dim_pens[p.dimension] += p.penalty_points
                mod_findings.append(p.finding)

        mod_scores = (
            100.0 - srp_pen - dim_pens["srp"],
            100.0 - p_loc - dim_pens["size"],
            100.0 - p_ts - p_micro - dim_pens["clean"],
            100.0 - dim_pens["security"],
        )
        scores = self._blend_scores(mod_scores, classes, functions)
        return FileReport(rel_path, is_test, loc, [], 0, 0, gstat, scores, g_findings + f_loc + f_ts + f_micro + mod_findings, classes, functions)

    def _analyze_units(
        self, tree: ast.Module, lines: list[str], rel_path: str, is_test: bool
    ) -> tuple[list[ClassReport], list[FunctionReport], int]:
        scorer = UnitScorer(AnalysisContext(lines, rel_path, is_test, self.cfg))
        class_nodes = [n for n in tree.body if isinstance(n, ast.ClassDef)]
        classes = [scorer.analyze_class(n) for n in class_nodes]
        functions = [scorer.analyze_function(n) for n in tree.body if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))]
        non_exempt_cls = sum(1 for n in class_nodes if not has_exempt_base(n))
        return classes, functions, non_exempt_cls

    def _is_empty_init(self, name: str, tree: ast.Module, lines: list[str]) -> bool:
        doc = docstring_lines(tree)
        has_exec = any(getattr(n, "lineno", 0) not in doc for n in tree.body)
        return name == "__init__.py" and not has_exec and len(lines) <= 10

    def _score_module(self, m: _ModuleMetrics) -> tuple[tuple[float, float, float], list[str]]:
        chk = self.cfg.checks
        srp, f_srp = self._score_module_srp(m)
        p_loc, f_loc = _file_loc_penalty(m.loc, self.cfg) if chk.enabled("file_loc", "size") else (0.0, [])
        no_doc = int(not m.is_test) * int(ast.get_docstring(m.tree) is None) * int(chk.enabled("docstrings", "clean"))
        p_doc, f_doc = penalty_item(no_doc, 10.0, "Clean: missing module docstring")
        p_mid, f_mid = penalty_item(m.mid_imp * int(chk.enabled("mid_file_imports", "clean")), 4.0, f"Clean: {m.mid_imp} mid-file/late import(s)", cap=20.0)
        p_micro, f_micro = penalty_item(
            (m.micro_helpers - self.cfg.max_ideal_micro_helpers) * int(not m.is_test) * int(chk.enabled("micro_helpers", "clean")),
            3.0,
            f"Clean: {m.micro_helpers} single-use micro-helpers (<=3 LOC, >{self.cfg.max_ideal_micro_helpers}) — avoid artificial fragmentation",
            cap=18.0,
        )
        return (srp, 100.0 - p_loc, 100.0 - p_doc - p_mid - p_micro), f_srp + f_loc + f_doc + f_mid + f_micro

    def _score_module_srp(self, m: _ModuleMetrics) -> tuple[float, list[str]]:
        chk = self.cfg.checks
        src_mult = int(not m.is_test) * int(chk.enabled("module_structure", "srp"))
        cls_mult = 0 if self.cfg.single_file_mode else src_mult
        p1, f1 = penalty_item((m.non_exempt_cls - 4) * cls_mult, 3.0, f"SRP: {m.non_exempt_cls} non-model classes in single module")
        p2, f2 = penalty_item((m.fn_cnt - 15) * src_mult, 3.0, f"SRP: {m.fn_cnt} top-level functions in module (>15)")
        p3, f3 = penalty_item((m.imp_cnt - self.cfg.max_ideal_internal_imports) * src_mult, 5.0, f"SRP: imports {m.imp_cnt} internal modules (>{self.cfg.max_ideal_internal_imports})")
        g_pen, g_findings = self._score_git_srp(m.gstat) if (m.gstat and chk.enabled("git", "srp")) else (0.0, [])
        return 100.0 - p1 - p2 - p3 - g_pen, f1 + f2 + f3 + g_findings

    def _score_git_srp(self, gstat: GitFileStats) -> tuple[float, list[str]]:
        p1, f1 = penalty_item(gstat.commits - self.cfg.max_ideal_commits, 2.0, f"Git Churn: {gstat.commits} commits touching file (>{self.cfg.max_ideal_commits})", cap=25.0)
        p2, f2 = penalty_item(gstat.cochange_peers - 3, 3.0, f"Git Coupling: co-changes repeatedly with {gstat.cochange_peers} peer files", cap=15.0)
        p3, f3 = penalty_item(int(gstat.feat_commits >= 4), 10.0, f"Git Divergent Change: modified across {gstat.feat_commits} feature commits")
        return p1 + p2 + p3, f1 + f2 + f3

    def _blend_scores(
        self, mod_scores: tuple[float, ...], classes: list[ClassReport], functions: list[FunctionReport]
    ) -> DimensionScores:
        mod_sec = mod_scores[3] if len(mod_scores) > 3 else 100.0
        units = [(max(1, c.loc), c.scores) for c in classes] + [(max(1, f.loc), f.scores) for f in functions]
        if not units:
            return DimensionScores.from_raw((mod_scores[0], mod_scores[1], 100.0, mod_scores[2], mod_sec), self.cfg)
        total_w = sum(w for w, _ in units)
        u_srp = sum(w * s.srp for w, s in units) / total_w - (100.0 - mod_scores[0])
        u_size = sum(w * s.size for w, s in units) / total_w - (100.0 - mod_scores[1])
        u_comp = sum(w * s.complexity for w, s in units) / total_w
        u_clean = sum(w * s.clean for w, s in units) / total_w - (100.0 - mod_scores[2])
        u_sec = min(s.security for _, s in units) - (100.0 - mod_sec)
        return DimensionScores.from_raw((u_srp, u_size, u_comp, u_clean, u_sec), self.cfg)
