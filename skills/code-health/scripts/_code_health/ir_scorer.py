"""Universal 5-Dimension Scorer operating over language-neutral IR models."""

from __future__ import annotations

from typing import Protocol

from _code_health.ir_models import (
    IRClass,
    IRFunction,
    RulePenalty,
)
from _code_health.models import (
    ClassReport,
    DimensionScores,
    FunctionReport,
    RubricConfig,
    penalty_item,
)


class BaseProfileProtocol(Protocol):
    """Protocol for active language and framework profiles."""

    name: str

    def evaluate_function(self, func: IRFunction, parent: IRClass | None) -> list[RulePenalty]:
        """Evaluate architectural rule violations for a function or method."""
        ...

    def evaluate_class(self, cls: IRClass) -> list[RulePenalty]:
        """Evaluate architectural rule violations for a class or record."""
        ...

    def map_concern(self, call_name: str) -> str | None:
        """Map a function/call name to an operational concern category."""
        ...

    def is_entrypoint_func(self, func: IRFunction) -> bool:
        """Check if function is an entrypoint."""
        ...

    def is_test_assert_call(self, call_name: str) -> bool:
        """Determine if a function/method call represents an assertion."""
        ...

    def extra_concerns(self, func: IRFunction) -> set[str]:
        """Collect non-call operational concerns for func."""
        ...

    def requires_explicit_return_type(self, func: IRFunction) -> bool:
        """Return True if func requires an explicit return annotation."""
        ...

    def requires_constructor_docstring(self, cls: IRClass | None) -> bool:
        """Return True if constructors on cls require docstrings."""
        ...

    def is_lcom4_exempt(self, cls: IRClass) -> bool:
        """Return True if cls is exempt from LCOM4 split penalties."""
        ...


def _apply_ir_penalties(
    scores: tuple[float, float, float, float, float], penalties: list[RulePenalty]
) -> tuple[float, float, float, float, float]:
    dims = {"srp": 0, "size": 1, "complexity": 2, "clean": 3, "security": 4}
    adj = list(scores)
    for p in penalties:
        idx = dims.get(p.dimension)
        if idx is not None:
            adj[idx] -= p.penalty_points
    return (adj[0], adj[1], adj[2], adj[3], adj[4])


def _blend_ir_class_methods(
    raw: tuple[float, float, float, float], methods: list[FunctionReport]
) -> tuple[float, float, float, float, float]:
    if not methods:
        return (*raw, 100.0)
    n = len(methods)
    return (
        sum(m.scores.srp for m in methods) / n - (100.0 - raw[0]),
        sum(m.scores.size for m in methods) / n - (100.0 - raw[1]),
        sum(m.scores.complexity for m in methods) / n - (100.0 - raw[2]),
        sum(m.scores.clean for m in methods) / n - (100.0 - raw[3]),
        min(m.scores.security for m in methods),
    )


def _count_ir_asserts(func: IRFunction, profile: BaseProfileProtocol) -> int:
    matched = [c for c in func.calls if profile.is_test_assert_call(c.name)]
    if profile.name in {"javascript", "typescript"}:
        matchers_at_line = {c.lineno for c in matched if c.name.split(".")[-1] != "expect"}
        matched = [c for c in matched if c.name.split(".")[-1] != "expect" or c.lineno not in matchers_at_line]
    return len(matched)


def _score_test_clean_ir(func: IRFunction, profile: BaseProfileProtocol) -> tuple[float, list[str]]:
    is_test_method = (
        func.name.startswith("test")
        or func.name.startswith("should")
        or any(a.name in {"Test", "ParameterizedTest", "RepeatedTest"} for a in func.annotations)
    )
    if not is_test_method:
        return 0.0, []
    asserts = _count_ir_asserts(func, profile)
    p0, f0 = penalty_item(int(asserts == 0), 30.0, "Clean (Test): test has 0 assertions")
    p_many, f_many = penalty_item(asserts - 8, 3.0, f"Clean (Test): {asserts} assertions in single test (>8)", cap=30.0)
    return p0 + p_many, f0 + f_many


def _score_source_type_annotations_ir(
    func: IRFunction, profile: BaseProfileProtocol | None
) -> tuple[float, list[str]]:
    if profile and profile.name == "javascript":
        return 0.0, []
    pen = 0.0
    findings: list[str] = []
    untyped = [p.name for p in func.params if p.type_annotation is None and p.name not in {"self", "cls"}]
    if untyped:
        p_un = min(25.0, len(untyped) * 5.0)
        pen += p_un
        findings.append(f"Clean: {len(untyped)} untyped param(s) ({', '.join(untyped[:3])}) (-{p_un:.1f} pts)")
    needs_ret = profile is None or profile.requires_explicit_return_type(func)
    if needs_ret and func.return_type is None and not func.name.startswith("__"):
        pen += 10.0
        findings.append("Clean: missing return type annotation (-10.0 pts)")
    return pen, findings


def _score_source_clean_ir(
    func: IRFunction,
    profile: BaseProfileProtocol | None = None,
    parent: IRClass | None = None,
    config: RubricConfig | None = None,
) -> tuple[float, list[str]]:
    cfg = config or RubricConfig()
    chk = cfg.checks
    findings: list[str] = []
    pen = 0.0
    is_ctor = func.name == "constructor" or (parent is not None and func.name == parent.name)
    ctor_exempt = is_ctor and profile is not None and not profile.requires_constructor_docstring(parent)
    priv_exempt = cfg.single_file_mode and "private" in func.modifiers
    if chk.docstrings and not (ctor_exempt or priv_exempt) and not func.has_docstring and not func.name.startswith("_"):
        p_doc = 5.0 if func.loc <= 10 else 10.0
        pen += p_doc
        findings.append(f"Clean: missing public docstring (-{p_doc:.1f} pts)")
    t_pen, t_findings = _score_source_type_annotations_ir(func, profile) if chk.type_annotations else (0.0, [])
    return pen + t_pen, findings + t_findings


def _check_ir_exceptions(handlers: list) -> tuple[float, list[str]]:
    pen = 0.0
    findings: list[str] = []
    for h in handlers:
        if h.is_broad and h.is_empty:
            pen += 10.0
            findings.append(f"Clean: swallowed broad except Exception at L{h.lineno} (-10.0 pts)")
    return pen, findings


def _score_security_ir(func: IRFunction, is_test: bool) -> tuple[float, list[str]]:
    if is_test:
        return 100.0, []
    findings: list[str] = []
    pen = 0.0
    for call in func.calls:
        if call.name in {"eval", "exec", "pickle.loads", "pickle.load"}:
            pen += 40.0
            findings.append(f"Security: unsafe {call.name}() at L{call.lineno} (-40.0 pts)")
    return 100.0 - pen, findings


_DATA_CLASS_MARKERS = frozenset(
    {"dataclass", "BaseModel", "TypedDict", "NamedTuple", "Entity", "Data", "Value", "Embeddable", "MappedSuperclass", "record"}
)


def _resolve_ir_attr_cap(cls: IRClass, profile: BaseProfileProtocol, cfg: RubricConfig) -> int:
    """Allow up to 12 attributes for annotated data containers, Java records, and pure DTO holders."""
    cls_tags = {a.name.split(".")[-1] for a in cls.annotations} | {b.split(".")[-1] for b in cls.base_types}
    is_ts_data_holder = (
        profile.name == "typescript"
        and not cls.annotations
        and all(m.name == "constructor" for m in cls.methods)
    )
    is_java_data_holder = (
        profile.name == "java"
        and not cls.annotations
        and all(m.name == cls.name for m in cls.methods)
    )
    return cfg.max_ideal_dataclass_attrs if ((cls_tags & _DATA_CLASS_MARKERS) or is_ts_data_holder or is_java_data_holder) else cfg.max_ideal_class_attrs


class UniversalIRScorer:
    """Scores IR models across SRP, Size, Complexity, Clean Code, and Security."""

    def __init__(self, config: RubricConfig, profile: BaseProfileProtocol) -> None:
        self.cfg = config
        self.profile = profile

    def score_function(
        self, func: IRFunction, file_path: str, is_test: bool, parent: IRClass | None = None
    ) -> FunctionReport:
        """Evaluate an IRFunction into a FunctionReport."""
        concerns = sorted(
            {c for call in func.calls if (c := self.profile.map_concern(call.name))}
            | self.profile.extra_concerns(func)
        )
        ext_calls = len({c.name for c in func.calls if not self.profile.map_concern(c.name)})
        is_entry = self.profile.is_entrypoint_func(func)

        chk = self.cfg.checks
        s_srp, f_srp = self._score_srp(func, concerns, ext_calls, is_entry, is_test)
        s_size, f_size = self._score_size(func, is_entry, is_test)
        s_comp, f_comp = self._score_complexity(func)
        p_cln, f_cln = self._score_clean_ir(func, is_test, parent)
        skip_ec = self.profile.name in {"javascript", "typescript"}
        p_ex, f_ex = (0.0, []) if (skip_ec or not chk.enabled("exceptions", "clean")) else _check_ir_exceptions(func.except_handlers)
        s_clean = 100.0 - p_cln - p_ex
        s_sec, f_sec = (100.0, []) if (skip_ec or not chk.security) else _score_security_ir(func, is_test)

        raw_pen = self.profile.evaluate_function(func, parent) if chk.framework_rules else []
        penalties = [p for p in raw_pen if getattr(chk, p.dimension, True)]
        raw_scores = (s_srp, s_size, s_comp, s_clean, s_sec)
        final_scores = _apply_ir_penalties(raw_scores, penalties)
        rule_findings = [p.finding for p in penalties]

        return FunctionReport(
            name=func.name,
            qualname=func.qualname,
            file_path=file_path,
            lineno=func.lineno,
            end_lineno=func.end_lineno,
            loc=func.loc,
            params_count=len(func.params),
            max_nesting=func.max_nesting,
            cyclomatic_complexity=func.cyclomatic_complexity,
            cognitive_complexity=func.cognitive_complexity,
            returns_count=func.returns_count,
            concerns=concerns,
            external_calls_count=ext_calls,
            is_test=is_test,
            scores=DimensionScores.from_raw(final_scores, self.cfg),
            findings=f_srp + f_size + f_comp + f_cln + f_ex + f_sec + rule_findings,
        )

    def score_class(self, cls: IRClass, file_path: str, is_test: bool) -> ClassReport:
        """Evaluate an IRClass into a ClassReport blending structure and method scores."""
        methods = [self.score_function(m, file_path, is_test, cls) for m in cls.methods]
        m_cnt = len(cls.methods)
        a_cnt = len(cls.fields)
        total_cc = sum(m.cyclomatic_complexity for m in methods)

        chk = self.cfg.checks
        attr_cap = _resolve_ir_attr_cap(cls, self.profile, self.cfg)
        lcom_excess = 0 if (self.profile.is_lcom4_exempt(cls) or not chk.enabled("lcom4", "srp")) else (cls.lcom4 - 1) * int(m_cnt > 2)
        p_lcom, f_lcom = penalty_item(lcom_excess, 15.0, f"SRP: LCOM4={cls.lcom4} disconnected method groups")
        p_mc, f_mc = penalty_item((m_cnt - self.cfg.max_ideal_class_methods) * int(chk.enabled("class_methods", "srp")), 4.0, f"SRP: methods={m_cnt} (>{self.cfg.max_ideal_class_methods})")
        p_fc, f_fc = penalty_item((a_cnt - attr_cap) * int(chk.enabled("class_attrs", "srp")), 4.0, f"SRP: self attributes={a_cnt} (>{attr_cap})")
        s_srp = 100.0 - p_lcom - p_mc - p_fc

        p_loc, f_loc = penalty_item((cls.loc - self.cfg.max_ideal_class_loc) * int(chk.enabled("class_loc", "size")), 0.4, f"Size: class LOC={cls.loc} (>{self.cfg.max_ideal_class_loc})")
        s_size = 100.0 - p_loc

        p_cc, f_cc = penalty_item((total_cc - self.cfg.max_ideal_class_cc) * int(chk.enabled("class_cc", "complexity")), 1.5, f"Complexity: total class CC={total_cc} (>{self.cfg.max_ideal_class_cc})")
        s_comp = 100.0 - p_cc

        p_doc, f_doc = penalty_item(int(not is_test and not cls.has_docstring) * int(chk.enabled("docstrings", "clean")), 15.0, "Clean: missing class docstring")
        packed = getattr(cls, "packed_list_fields", []) if chk.enabled("fixed_index_packing", "clean") else []
        p_pack, f_pack = penalty_item(
            len(packed), 10.0, f"Clean: fixed-index array packing on this.{', this.'.join(packed)} (use named fields or interface)", cap=20.0
        )
        s_clean = 100.0 - p_doc - p_pack

        raw_struct = (s_srp, s_size, s_comp, s_clean)
        blended = _blend_ir_class_methods(raw_struct, methods)
        raw_pen = self.profile.evaluate_class(cls) if chk.framework_rules else []
        penalties = [p for p in raw_pen if getattr(chk, p.dimension, True)]
        final_scores = _apply_ir_penalties(blended, penalties)
        rule_findings = [p.finding for p in penalties]

        return ClassReport(
            name=cls.name,
            file_path=file_path,
            lineno=cls.lineno,
            end_lineno=cls.end_lineno,
            loc=cls.loc,
            methods_count=m_cnt,
            attrs_count=a_cnt,
            lcom4=cls.lcom4,
            total_cc=total_cc,
            scores=DimensionScores.from_raw(final_scores, self.cfg),
            findings=f_lcom + f_mc + f_fc + f_loc + f_cc + f_doc + f_pack + rule_findings,
            methods=methods,
        )

    def _score_clean_ir(self, func: IRFunction, is_test: bool, parent: IRClass | None) -> tuple[float, list[str]]:
        chk = self.cfg.checks
        if not chk.clean:
            return 0.0, []
        if is_test:
            return _score_test_clean_ir(func, self.profile) if chk.test_assertions else (0.0, [])
        return _score_source_clean_ir(func, self.profile, parent, self.cfg)

    def _score_srp(
        self, func: IRFunction, concerns: list[str], ext_calls: int, is_entry: bool, is_test: bool
    ) -> tuple[float, list[str]]:
        chk = self.cfg.checks
        if is_test or not chk.srp:
            return 100.0, []
        p_c, f_c = penalty_item((len(concerns) - self.cfg.max_ideal_concerns) * int(chk.concerns), 12.0, f"SRP: mixes {len(concerns)} concerns ({', '.join(concerns)})")
        p_ext, f_ext = penalty_item((ext_calls - self.cfg.max_ideal_external_calls) * int(chk.external_calls), 3.0, f"SRP: high external call fan-out={ext_calls} (>{self.cfg.max_ideal_external_calls})", cap=36.0)
        bool_cnt = 0 if is_entry else sum(1 for p in func.params if p.has_default and p.type_annotation == "bool")
        p_bool, f_bool = penalty_item(bool_cnt * int(chk.bool_flags), 6.0, "SRP: boolean flag parameter with default value")
        return 100.0 - p_c - p_ext - p_bool, f_c + f_ext + f_bool

    def _score_size(self, func: IRFunction, is_entry: bool, is_test: bool) -> tuple[float, list[str]]:
        chk = self.cfg.checks
        if not chk.size:
            return 100.0, []
        ideal = self.cfg.max_ideal_func_loc_test if is_test else self.cfg.max_ideal_func_loc_src
        mid = self.cfg.max_mid_func_loc_test if is_test else self.cfg.max_mid_func_loc_src
        r1, r2 = (1.0, 2.0) if is_test else (1.5, 2.5)
        loc_pen = round(max(0, min(func.loc, mid) - ideal) * r1 + max(0, func.loc - mid) * r2, 1) * int(chk.func_loc)
        p_loc, f_loc = penalty_item(loc_pen, 1.0, f"Size: LOC={func.loc} (>{ideal})", cap=100.0)

        max_p = self.cfg.max_entrypoint_params if is_entry else self.cfg.max_ideal_params
        p_prm, f_prm = penalty_item((len(func.params) - max_p) * int(chk.func_params), 6.0, f"Size: params={len(func.params)} (>{max_p})")
        p_nst, f_nst = penalty_item((func.max_nesting - self.cfg.max_ideal_nesting) * int(chk.nesting), 10.0, f"Size: nesting depth={func.max_nesting} (>{self.cfg.max_ideal_nesting})")
        return 100.0 - p_loc - p_prm - p_nst, f_loc + f_prm + f_nst

    def _score_complexity(self, func: IRFunction) -> tuple[float, list[str]]:
        chk = self.cfg.checks
        if not chk.complexity:
            return 100.0, []
        cc = func.cyclomatic_complexity
        cc_pen = (max(0, min(cc, self.cfg.max_mid_cc) - self.cfg.max_ideal_cc) * 4.0 + max(0, cc - self.cfg.max_mid_cc) * 7.0) * int(chk.cyclomatic)
        p_cc, f_cc = penalty_item(cc_pen, 1.0, f"Complexity: CC={cc} (>{self.cfg.max_ideal_cc})", cap=100.0)
        p_cog, f_cog = penalty_item((func.cognitive_complexity - self.cfg.max_ideal_cogc) * int(chk.cognitive), 2.5, f"Complexity: cognitive={func.cognitive_complexity} (>{self.cfg.max_ideal_cogc})")
        p_ret, f_ret = penalty_item((func.returns_count - self.cfg.max_ideal_returns) * int(chk.returns), 4.0, f"Complexity: returns={func.returns_count} (>{self.cfg.max_ideal_returns})")
        return 100.0 - p_cc - p_cog - p_ret, f_cc + f_cog + f_ret
