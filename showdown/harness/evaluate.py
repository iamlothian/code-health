"""Language-agnostic evaluation harness for the Code Health Showdown benchmark."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time

_HARNESS_DIR = str(Path(__file__).resolve().parent)
if _HARNESS_DIR not in sys.path:
    sys.path.insert(0, _HARNESS_DIR)

from _reporting import (  # noqa: E402
    HealthSummary,
    RunEvaluation,
    TestOutcome,
    parse_health_json,
    print_summary,
    write_judge_packet,
    write_metrics_report,
)

IGNORED_RUN_ENTRIES = {".gitkeep", "__pycache__"}
CONDITIONS = ("baseline", "code-health")


@dataclass(frozen=True)
class LanguageConfig:
    """Runner and code-health configuration for a single language."""

    name: str
    extension: str
    compile_cmd: list[str] | None
    run_cmd: list[str]
    code_health_lang: str
    filename: str | None = None

    @property
    def expected_filename(self) -> str:
        """Expected source filename inside each run directory."""
        return self.filename or f"solution.{self.extension}"


def find_repo_root(start: Path) -> Path:
    """Walk upward from start to locate the repository root containing scripts/code_health.py."""
    for candidate in (start, *start.parents):
        if (candidate / "scripts" / "code_health.py").is_file():
            return candidate
    raise FileNotFoundError("Could not locate repository root with scripts/code_health.py")


def load_language_config(harness_dir: Path, lang: str) -> LanguageConfig:
    """Load language execution settings from languages.json."""
    raw = json.loads((harness_dir / "languages.json").read_text(encoding="utf-8"))
    if lang not in raw:
        raise ValueError(f"Unsupported language '{lang}'. Supported: {', '.join(sorted(raw))}")
    entry = raw[lang]
    return LanguageConfig(
        name=lang,
        extension=entry["extension"],
        compile_cmd=entry.get("compile_cmd"),
        run_cmd=list(entry["run_cmd"]),
        code_health_lang=entry["code_health_lang"],
        filename=entry.get("filename"),
    )


def discover_test_pairs(tests_dir: Path) -> list[tuple[Path, Path]]:
    """Return sorted (.in, .out) fixture pairs under tests_dir."""
    pairs: list[tuple[Path, Path]] = []
    for in_file in sorted(tests_dir.glob("*.in")):
        out_file = in_file.with_suffix(".out")
        if out_file.is_file():
            pairs.append((in_file, out_file))
    return pairs


def normalize_output(text: str) -> list[str]:
    """Normalize line endings and trailing blank lines for black-box comparison."""
    lines = text.replace("\r\n", "\n").rstrip("\n").split("\n")
    return [] if lines == [""] else lines


def find_first_mismatch(expected_raw: str, actual_raw: str) -> str:
    """Describe the first differing line between expected and actual outputs."""
    exp_lines = normalize_output(expected_raw)
    act_lines = normalize_output(actual_raw)
    for idx, (exp, act) in enumerate(zip(exp_lines, act_lines), start=1):
        if exp != act:
            return f"line {idx}: expected '{exp}', got '{act}'"
    return f"line count mismatch: expected {len(exp_lines)}, got {len(act_lines)}"


class ShowdownEvaluator:
    """Executes black-box test fixtures and code_health scorecards for submissions."""

    def __init__(
        self,
        repo_root: Path,
        lang_cfg: LanguageConfig,
        test_pairs: list[tuple[Path, Path]],
        timeout_sec: float,
    ) -> None:
        self.repo_root = repo_root
        self.lang_cfg = lang_cfg
        self.test_pairs = test_pairs
        self.timeout_sec = timeout_sec

    @staticmethod
    def format_cmd(template: list[str], solution_path: Path, build_dir: Path | None = None) -> list[str]:
        """Substitute command placeholders for a target solution file."""
        mapping = {
            "{python}": sys.executable,
            "{solution}": str(solution_path),
            "{run_dir}": str(solution_path.parent),
            "{build_dir}": str(build_dir) if build_dir is not None else str(solution_path.parent),
        }
        return [mapping.get(part, part) for part in template]

    def compile_solution(self, solution_path: Path, build_dir: Path | None = None) -> str | None:
        """Run optional compilation step and return error text on failure."""
        if not self.lang_cfg.compile_cmd:
            return None
        cmd = self.format_cmd(self.lang_cfg.compile_cmd, solution_path, build_dir)
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
        if proc.returncode != 0:
            return proc.stderr.strip() or proc.stdout.strip() or f"exit {proc.returncode}"
        return None

    def run_single_test(self, run_cmd: list[str], in_path: Path, out_path: Path) -> TestOutcome:
        """Execute one stdin/stdout fixture and return its TestOutcome."""
        stdin_text = in_path.read_text(encoding="utf-8")
        expected_text = out_path.read_text(encoding="utf-8")
        t0 = time.perf_counter()
        try:
            proc = subprocess.run(
                run_cmd, input=stdin_text, capture_output=True, text=True, timeout=self.timeout_sec, check=False
            )
        except subprocess.TimeoutExpired:
            elapsed = round((time.perf_counter() - t0) * 1000.0, 2)
            return TestOutcome(in_path.stem, False, elapsed, None, f"timeout>{self.timeout_sec}s")
        elapsed = round((time.perf_counter() - t0) * 1000.0, 2)
        return self._score_process(in_path.stem, proc, expected_text, elapsed)

    @staticmethod
    def _score_process(
        test_name: str,
        proc: subprocess.CompletedProcess[str],
        expected_text: str,
        elapsed_ms: float,
    ) -> TestOutcome:
        """Compare completed process stdout/exit code against expected fixture output."""
        if proc.returncode != 0:
            err = (proc.stderr or "").strip().splitlines()[:2]
            detail = f"exit={proc.returncode}: {' | '.join(err)}" if err else f"exit={proc.returncode}"
            return TestOutcome(test_name, False, elapsed_ms, proc.returncode, detail)
        if normalize_output(proc.stdout) == normalize_output(expected_text):
            return TestOutcome(test_name, True, elapsed_ms, 0)
        return TestOutcome(test_name, False, elapsed_ms, 0, find_first_mismatch(expected_text, proc.stdout))

    def run_code_health(self, solution_path: Path, stem_out: Path) -> HealthSummary:
        """Invoke scripts/code_health.py on a single solution file and parse the scorecard."""
        cmd = [
            sys.executable,
            str(self.repo_root / "scripts" / "code_health.py"),
            str(solution_path),
            "--no-git",
            "--single-file",
            "--lang",
            self.lang_cfg.code_health_lang,
            "--json-out",
            str(stem_out.with_suffix(".json")),
            "--markdown-out",
            str(stem_out.with_suffix(".md")),
            "--format",
            "json",
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
        if proc.returncode not in (0, 1):
            raise RuntimeError(f"code_health.py failed (exit {proc.returncode}): {proc.stderr.strip()}")
        return parse_health_json(json.loads(proc.stdout))

    @staticmethod
    def inspect_run_dir(run_dir: Path, expected_name: str) -> tuple[Path | None, bool, list[str]]:
        """Inspect a run directory for single-file invariant compliance."""
        if not run_dir.is_dir():
            return None, False, []
        entries = [p for p in sorted(run_dir.iterdir()) if p.name not in IGNORED_RUN_ENTRIES]
        if not entries:
            return None, True, []
        target = run_dir / expected_name
        single_ok = len(entries) == 1 and target.is_file()
        extras = [p.name for p in entries if p.name != expected_name]
        return (target if target.is_file() else None), single_ok, extras

    def evaluate_solution_file(self, record: RunEvaluation, sol_path: Path, stem_out: Path) -> RunEvaluation:
        """Compile, test, and health-score a single solution file."""
        with tempfile.TemporaryDirectory(prefix="showdown_build_") as tmp_dir:
            build_dir = Path(tmp_dir)
            compile_err = self.compile_solution(sol_path, build_dir)
            if compile_err:
                record.status = "compile_error"
                record.compile_error = compile_err
                record.health = self.run_code_health(sol_path, stem_out)
                return record
            run_cmd = self.format_cmd(self.lang_cfg.run_cmd, sol_path, build_dir)
            outcomes = [self.run_single_test(run_cmd, inp, out) for inp, out in self.test_pairs]
        record.test_outcomes = outcomes
        record.tests_passed = sum(1 for t in outcomes if t.passed)
        record.total_time_ms = round(sum(t.elapsed_ms for t in outcomes), 2)
        record.stress_time_ms = next((t.elapsed_ms for t in outcomes if "stress" in t.name), None)
        record.health = self.run_code_health(sol_path, stem_out)
        return record

    def evaluate_run_dir(self, model: str, condition: str, run_dir: Path, scorecard_dir: Path) -> RunEvaluation:
        """Evaluate one (model, condition) directory."""
        expected_file = self.lang_cfg.expected_filename
        sol_path, single_ok, extras = self.inspect_run_dir(run_dir, expected_file)
        if sol_path is None:
            status = "pending" if not extras else "invalid_files"
            return RunEvaluation(model, condition, status, None, single_ok, extras, tests_total=len(self.test_pairs))
        record = RunEvaluation(
            model, condition, "evaluated", str(sol_path), single_ok, extras, tests_total=len(self.test_pairs)
        )
        return self.evaluate_solution_file(record, sol_path, scorecard_dir / f"{model}__{condition}")


def _discover_models(runs_dir: Path, raw_filter: str) -> list[str]:
    """Discover sorted model directories under runs/<lang>/."""
    if not runs_dir.is_dir():
        return []
    wanted = {m.strip() for m in raw_filter.split(",") if m.strip()}
    models = [p.name for p in sorted(runs_dir.iterdir()) if p.is_dir()]
    return [m for m in models if m in wanted] if wanted else models


def _parse_args(argv: list[str] | None) -> argparse.Namespace:
    """Parse CLI arguments for the showdown evaluation harness."""
    parser = argparse.ArgumentParser(description="Evaluate Code Health Showdown runs.")
    parser.add_argument("--problem", default="01-aegis-order-book", help="Problem directory slug.")
    parser.add_argument("--lang", default="python", help="Language key in languages.json.")
    parser.add_argument("--timeout", type=float, default=10.0, help="Per-test timeout in seconds.")
    parser.add_argument("--models", default="", help="Optional comma-separated model filter.")
    parser.add_argument("--solution", type=Path, default=None, help="Optional single-file check path.")
    parser.add_argument("--judge-packet", action="store_true", help="Emit blinded judge_packet.md.")
    parser.add_argument("--seed", type=int, default=20261201, help="RNG seed for blinding order.")
    return parser.parse_args(argv)


def _evaluate_single_solution(
    evaluator: ShowdownEvaluator,
    sol: Path,
    scorecard_dir: Path,
    tests_total: int,
) -> int:
    """Evaluate one explicit solution path and print failure details if any."""
    rec = RunEvaluation("ad-hoc", "single", "evaluated", str(sol), True, tests_total=tests_total)
    ev = evaluator.evaluate_solution_file(rec, sol, scorecard_dir / "ad_hoc__single")
    print_summary([ev])
    for outcome in ev.test_outcomes:
        if not outcome.passed:
            print(f"  FAIL {outcome.name}: {outcome.failure_detail}")
    return 0 if ev.tests_passed == ev.tests_total else 1


def _evaluate_batch(
    evaluator: ShowdownEvaluator,
    problem_dir: Path,
    lang_cfg: LanguageConfig,
    args: argparse.Namespace,
) -> int:
    """Evaluate all discovered (model, condition) runs and emit reports."""
    runs_dir = problem_dir / "runs" / args.lang
    reports_dir = problem_dir / "reports" / args.lang
    scorecard_dir = reports_dir / "scorecards"
    evaluations = [
        evaluator.evaluate_run_dir(model, cond, runs_dir / model / cond, scorecard_dir)
        for model in _discover_models(runs_dir, args.models)
        for cond in CONDITIONS
    ]
    write_metrics_report(reports_dir, args.problem, args.lang, len(evaluator.test_pairs), evaluations)
    print_summary(evaluations)
    if args.judge_packet:
        packet, key = write_judge_packet(reports_dir, evaluations, lang_cfg.code_health_lang, args.seed)
        print(f"Blinded judge packet: {packet} (key: {key})")
    return 0


def main(argv: list[str] | None = None) -> int:
    """CLI entrypoint for evaluating showdown submissions and writing metrics.json."""
    args = _parse_args(argv)
    harness_dir = Path(__file__).resolve().parent
    repo_root = find_repo_root(harness_dir)
    lang_cfg = load_language_config(harness_dir, args.lang)
    problem_dir = repo_root / "showdown" / "problems" / args.problem
    test_pairs = discover_test_pairs(problem_dir / "reference" / "tests")
    scorecard_dir = problem_dir / "reports" / args.lang / "scorecards"
    scorecard_dir.mkdir(parents=True, exist_ok=True)
    evaluator = ShowdownEvaluator(repo_root, lang_cfg, test_pairs, args.timeout)
    if args.solution is not None:
        return _evaluate_single_solution(evaluator, args.solution.resolve(), scorecard_dir, len(test_pairs))
    return _evaluate_batch(evaluator, problem_dir, lang_cfg, args)


if __name__ == "__main__":
    raise SystemExit(main())
