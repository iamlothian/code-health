"""Scorecard parsing, delta aggregation, and blinded judge packet generation."""

from __future__ import annotations

from dataclasses import asdict, dataclass, field
import json
from pathlib import Path
import random
from typing import Any


@dataclass(frozen=True)
class TestOutcome:
    """Result of executing a single black-box stdin/stdout test fixture."""

    name: str
    passed: bool
    elapsed_ms: float
    exit_code: int | None
    failure_detail: str | None = None


@dataclass(frozen=True)
class HealthSummary:
    """Extracted deterministic code health metrics from code_health.py JSON."""

    composite: float
    grade: str
    srp: float
    size: float
    complexity: float
    clean: float
    security: float
    loc: int
    classes_count: int
    functions_count: int
    max_cc: int
    max_cogc: int
    max_nesting: int
    findings_count: int


@dataclass
class RunEvaluation:
    """Full evaluation record for one (model, condition) submission."""

    model: str
    condition: str
    status: str
    solution_path: str | None
    single_file_ok: bool
    extra_files: list[str] = field(default_factory=list)
    tests_passed: int = 0
    tests_total: int = 0
    total_time_ms: float = 0.0
    stress_time_ms: float | None = None
    compile_error: str | None = None
    test_outcomes: list[TestOutcome] = field(default_factory=list)
    health: HealthSummary | None = None


def safe_write_text(target: Path, base_dir: Path, content: str) -> Path:
    """Write text to target after verifying it resolves strictly under base_dir."""
    resolved_base = base_dir.resolve()
    resolved_target = target.resolve()
    if not resolved_target.is_relative_to(resolved_base):
        raise ValueError(f"Refusing write outside allowed root: {resolved_target}")
    resolved_target.parent.mkdir(parents=True, exist_ok=True)
    resolved_target.write_text(content, encoding="utf-8")
    return resolved_target


def parse_health_json(payload: dict[str, Any]) -> HealthSummary:
    """Convert code_health.py JSON output into a compact HealthSummary."""
    scores = payload["scores"]
    file_data = payload["files"][0] if payload.get("files") else {}
    units = list(file_data.get("functions", []))
    for cls in file_data.get("classes", []):
        units.extend(cls.get("methods", []))
    findings = len(file_data.get("findings", [])) + sum(len(u.get("findings", [])) for u in units)
    findings += sum(len(c.get("findings", [])) for c in file_data.get("classes", []))
    return HealthSummary(
        composite=scores["composite"],
        grade=scores["grade"],
        srp=scores["srp"],
        size=scores["size"],
        complexity=scores["complexity"],
        clean=scores["clean"],
        security=scores["security"],
        loc=file_data.get("loc", 0),
        classes_count=payload.get("classes_count", 0),
        functions_count=payload.get("functions_count", 0),
        max_cc=max((u.get("cyclomatic_complexity", 0) for u in units), default=0),
        max_cogc=max((u.get("cognitive_complexity", 0) for u in units), default=0),
        max_nesting=max((u.get("max_nesting", 0) for u in units), default=0),
        findings_count=findings,
    )


def _diff_pair(base: RunEvaluation, heal: RunEvaluation) -> dict[str, Any]:
    """Compute numeric deltas (code-health minus baseline) for a paired model."""
    assert base.health is not None and heal.health is not None
    return {
        "tests_passed_delta": heal.tests_passed - base.tests_passed,
        "composite_delta": round(heal.health.composite - base.health.composite, 1),
        "srp_delta": round(heal.health.srp - base.health.srp, 1),
        "size_delta": round(heal.health.size - base.health.size, 1),
        "complexity_delta": round(heal.health.complexity - base.health.complexity, 1),
        "clean_delta": round(heal.health.clean - base.health.clean, 1),
        "security_delta": round(heal.health.security - base.health.security, 1),
        "loc_delta": heal.health.loc - base.health.loc,
        "max_cc_delta": heal.health.max_cc - base.health.max_cc,
        "max_cogc_delta": heal.health.max_cogc - base.health.max_cogc,
        "findings_delta": heal.health.findings_count - base.health.findings_count,
        "total_time_ms_delta": round(heal.total_time_ms - base.total_time_ms, 2),
    }


def compute_paired_deltas(evaluations: list[RunEvaluation]) -> dict[str, dict[str, Any]]:
    """Aggregate paired deltas for all models with both baseline and code-health runs."""
    by_model: dict[str, dict[str, RunEvaluation]] = {}
    for ev in evaluations:
        by_model.setdefault(ev.model, {})[ev.condition] = ev
    deltas: dict[str, dict[str, Any]] = {}
    for model, pair in sorted(by_model.items()):
        base, heal = pair.get("baseline"), pair.get("code-health")
        if base and heal and base.health and heal.health:
            deltas[model] = _diff_pair(base, heal)
    return deltas


def _format_candidate_section(label: str, ev: RunEvaluation, code_lang: str, code_text: str) -> str:
    """Format one blinded candidate section for judge_packet.md."""
    stress_str = f"{ev.stress_time_ms:.1f} ms" if ev.stress_time_ms is not None else "N/A"
    return "\n".join([
        f"### {label}",
        f"- **Black-Box Tests:** {ev.tests_passed}/{ev.tests_total} passed",
        f"- **Total Time:** {ev.total_time_ms:.1f} ms | **Stress Time:** {stress_str}",
        f"- **Single-File Compliant:** {ev.single_file_ok}",
        "",
        f"```{code_lang}",
        code_text.rstrip(),
        "```",
        "",
    ])


def _pair_ready_models(evaluations: list[RunEvaluation]) -> dict[str, dict[str, RunEvaluation]]:
    """Group evaluated submissions by model, keeping only complete A/B pairs."""
    by_model: dict[str, dict[str, RunEvaluation]] = {}
    for ev in evaluations:
        if ev.status == "evaluated" and ev.solution_path:
            by_model.setdefault(ev.model, {})[ev.condition] = ev
    return {m: p for m, p in sorted(by_model.items()) if "baseline" in p and "code-health" in p}


def write_judge_packet(
    reports_dir: Path,
    evaluations: list[RunEvaluation],
    code_lang: str,
    seed: int,
) -> tuple[Path, Path]:
    """Write blinded Candidate Alpha/Beta packet and unblinding key for neutral review."""
    rng = random.Random(seed)
    sections = ["# Blinded Neutral 3rd-Party Judging Packet\n"]
    blind_key: dict[str, dict[str, str]] = {}
    for model, pair in _pair_ready_models(evaluations).items():
        order = ["baseline", "code-health"]
        rng.shuffle(order)
        blind_key[model] = {"Candidate Alpha": order[0], "Candidate Beta": order[1]}
        sections.append(f"## Model: `{model}`\n")
        for label, cond in (("Candidate Alpha", order[0]), ("Candidate Beta", order[1])):
            ev = pair[cond]
            assert ev.solution_path is not None
            code = Path(ev.solution_path).read_text(encoding="utf-8")
            sections.append(_format_candidate_section(label, ev, code_lang, code))
    packet_path = safe_write_text(reports_dir / "judge_packet.md", reports_dir, "\n".join(sections))
    key_path = safe_write_text(reports_dir / "blind_key.json", reports_dir, json.dumps(blind_key, indent=2) + "\n")
    return packet_path, key_path


def write_metrics_report(
    reports_dir: Path,
    problem: str,
    lang: str,
    tests_total: int,
    evaluations: list[RunEvaluation],
) -> Path:
    """Serialize evaluation outcomes and paired deltas to metrics.json."""
    payload = {
        "problem": problem,
        "language": lang,
        "tests_total": tests_total,
        "runs": [asdict(ev) for ev in evaluations],
        "paired_deltas": compute_paired_deltas(evaluations),
    }
    return safe_write_text(reports_dir / "metrics.json", reports_dir, json.dumps(payload, indent=2) + "\n")


def print_summary(evaluations: list[RunEvaluation]) -> None:
    """Print a concise console table summarizing all evaluated and pending runs."""
    header = f"{'Model':<24} {'Cond':<12} {'Status':<10} {'Tests':<8} {'Time(ms)':<10} {'Health':<10} {'1-File'}"
    print(header)
    print("-" * len(header))
    for ev in evaluations:
        tests_s = f"{ev.tests_passed}/{ev.tests_total}"
        health_s = f"{ev.health.composite:.1f} ({ev.health.grade})" if ev.health else "-"
        print(
            f"{ev.model:<24} {ev.condition:<12} {ev.status:<10} "
            f"{tests_s:<8} {ev.total_time_ms:<10.1f} {health_s:<10} {ev.single_file_ok}"
        )
