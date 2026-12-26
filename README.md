# `py-code-health`

Deterministic multi-language code health analyzer for **Python**, **Java** (including **Spring Boot**), **TypeScript / TSX** (`.ts`, `.tsx`, `.mts`, `.cts`), **JavaScript / JSX** (`.js`, `.jsx`, `.mjs`, `.cjs`), and Web UI frameworks (**React**, **Next.js**, **Angular**).

Scores every **file**, **class**, and **function/method** on an objective `0–100` (`A–F`) rubric across five weighted dimensions:

1. **Single Responsibility & Cohesion (`30%`)** — Responsibility separation across concerns, dependency fan-out, class cohesion, and Git history churn signals.
2. **Size & Conciseness (`25%`)** — Function, class, and file length, parameter counts, and nesting depth.
3. **Complexity & Readability (`20%`)** — Control-flow branching, cognitive load, and early-exit structure.
4. **Clean Code & Idioms (`15%`)** — Static typing/documentation coverage, language idioms, error-handling discipline, and test assertion hygiene.
5. **Security & Operational Hygiene (`10%`)** — Static checks for unsafe dynamic execution, injection sinks, and framework boundary violations.

See [Scoring Rubric Reference](skills/code-health/references/scoring-rubric.md) for all formulas, thresholds, and penalties, and browse the refactoring playbooks in [`skills/code-health/references/`](skills/code-health/references/):
[Python](skills/code-health/references/python-playbook.md) ·
[Java](skills/code-health/references/java-playbook.md) ·
[Spring Boot](skills/code-health/references/java-spring-playbook.md) ·
[JavaScript](skills/code-health/references/javascript-playbook.md) ·
[TypeScript](skills/code-health/references/typescript-playbook.md) ·
[React](skills/code-health/references/react-playbook.md) ·
[Next.js](skills/code-health/references/nextjs-playbook.md) ·
[Angular](skills/code-health/references/angular-playbook.md)

---

## Language Support & Auto-Discovery

The analyzer automatically detects language and UI framework profiles from file extensions, syntax, imports, and manifests:
- **Python**: `.py` (Native Python stdlib `ast`, zero dependencies on Python 3.11+)
- **Java**: `.java` (Native Tree-Sitter CST via `tree-sitter-java`)
- **JavaScript / JSX**: `.js`, `.jsx`, `.mjs`, `.cjs` (Native Tree-Sitter CST via `tree-sitter-javascript`)
- **TypeScript / TSX**: `.ts`, `.tsx`, `.mts`, `.cts` (Native Tree-Sitter CST via `tree-sitter-typescript`)
- **Web UI Framework Profiles**: `--framework {auto,react,nextjs,angular,none}` with automatic detection from JSX/TSX syntax, framework imports (`react`, `next/*`, `@angular/*`), `'use client'` / `'use server'` directives, and `package.json` dependencies.

> [!NOTE]
> Minified JavaScript/ESM/CJS files (`*.min.js`, `*.min.mjs`, `*.min.cjs`, `*.bundle.js`) and generated bundle files with lines exceeding 1,000 characters are automatically skipped during discovery.

---

## Installation & Mandatory Native Parser Gate

Python analysis runs out of the box with zero external dependencies.

Analyzing Java or JavaScript requires their respective native Tree-Sitter parsers. There is **zero heuristic fallback**; missing dependencies immediately exit with code `2`:

```bash
# For JavaScript / JSX support:
uv pip install "tree-sitter>=0.23.0" "tree-sitter-javascript>=0.23.0"
# Or with pip:
pip install "tree-sitter>=0.23.0" "tree-sitter-javascript>=0.23.0"

# For TypeScript / TSX support:
uv pip install "tree-sitter>=0.23.0" "tree-sitter-typescript>=0.23.0"

# For Java support:
uv pip install "tree-sitter>=0.23.0" "tree-sitter-java>=0.23.0"
```

---

## Usage Examples

```bash
# Score an entire repository across all languages (auto-detected)
python scripts/code_health.py src tests

# Restrict scan to JavaScript or TypeScript
python scripts/code_health.py src --lang javascript --no-git
python scripts/code_health.py src --lang js --no-git
python scripts/code_health.py src --lang typescript --no-git
python scripts/code_health.py src --lang ts --no-git

# Force a Web UI framework profile (auto-detected by default)
python scripts/code_health.py src --framework react --no-git
python scripts/code_health.py src --framework nextjs --no-git
python scripts/code_health.py src --framework angular --no-git

# Fast agent iteration on a single file or symbol
python scripts/code_health.py src/services/auth.js --no-git
python scripts/code_health.py src/services/auth.js --symbol AuthService.login --no-git

# Quality-gate enforcement in CI (exits 1 if score < 90.0)
python scripts/code_health.py src --fail-under 90.0 --only-flagged

# Export JSON and Markdown scorecards
python scripts/code_health.py src tests --json-out scorecard.json --markdown-out REPORT.md
```

---

## Configuration

You can customize dimension weights, toggle high-level features and granular checks on/off, and tune scoring & DRY thresholds using a configuration file in your **project root**, your **global user directory**, or via `--config <path>`.

See the repository's own [`.code-health.toml`](.code-health.toml) for a fully commented default template you can copy directly into any project or your home directory.

### Discovery Order & Precedence (First-Match Wins)

The analyzer resolves at most **one** configuration file using strict first-match-wins precedence — **settings are never merged between project and global files**. Any omitted key falls back to built-in defaults.

| Priority | Location | File | Rule |
|---:|---|---|---|
| 1 | CLI flag | `--config <path>` | Must exist; exits with code `2` if missing. |
| 2 | Project root (`cwd`) | `.code-health.toml` | Selected if present. |
| 3 | Project root (`cwd`) | `pyproject.toml` | Selected if valid TOML contains `[tool.code_health]`; skipped if valid TOML omits it. Malformed TOML fails with exit code `2` and reports the file path and line/column. |
| 4 | Project root (`cwd`) | `.code-health.json` | Selected if present. |
| 5 | Global user home | `~/.code-health.toml` | Selected if present. |
| 6 | Global user home | `~/.config/code-health/config.toml` | Selected if present. |
| 7 | Global user home | `~/.code-health.json` | Selected if present. |
| 8 | Fallback | *(none)* | Built-in defaults are used. |

### Single-Setting CLI Overrides

Explicit CLI flags override **only their individual setting** in the loaded configuration while preserving every other configured weight, toggle, and threshold:

| CLI Flag | Setting Overridden |
|---|---|
| `--no-git` | `checks.git = false` |
| `--no-dry` | `checks.dry = false` |
| `--single-file` | `thresholds.single_file_mode = true` |

### Supported Formats

- **Standalone TOML** (`.code-health.toml`, `~/.config/code-health/config.toml`): Top-level tables `[weights]`, `[checks]`, `[thresholds]`, `[dry]` (or legacy flat keys).
- **`pyproject.toml`**: Nested under `[tool.code_health]` (e.g., `[tool.code_health.weights]`, `[tool.code_health.checks]`, `[tool.code_health.thresholds]`, `[tool.code_health.dry]`, or flat keys under `[tool.code_health]`).
- **JSON** (`.code-health.json`, or explicit `--config *.json`): Object with optional `weights`, `checks`, `thresholds`, `dry` objects (or legacy flat keys).

### Dimension Weights (`[weights]`)

All five weights must be finite numbers in `[0.0, 1.0]` and **must strictly sum to `1.0`** (within `1e-6`). Partial overrides that leave the sum != `1.0` fail with exit code `2` (no silent auto-normalization). Dimensions with weight `0.0` or disabled via `[checks]` are excluded from the `< 75.0` worst-dimension ceiling.

| Key | Default | Description |
|---|---:|---|
| `srp` | `0.30` | Single Responsibility & Cohesion |
| `size` | `0.25` | Size & Conciseness |
| `complexity` | `0.20` | Complexity & Readability |
| `clean` | `0.15` | Clean Code & Idioms (also includes DRY penalties) |
| `security` | `0.10` | Security & Operational Hygiene |

### High-Level Feature & Dimension Toggles (`[checks]`)

All toggles default to `true`. Disabling a parent dimension toggle skips all of its child granular checks and filters out framework rule penalties targeting that dimension.

| Key | Default | Description |
|---|---:|---|
| `git` | `true` | Git log churn, co-change coupling, and divergent change analysis |
| `dry` | `true` | Duplicate-code / clone detection (Type 1/2/3) |
| `srp` | `true` | Parent toggle for Single Responsibility & Cohesion |
| `size` | `true` | Parent toggle for Size & Conciseness |
| `complexity` | `true` | Parent toggle for Complexity & Readability |
| `clean` | `true` | Parent toggle for Clean Code & Idioms (also gates DRY penalties) |
| `security` | `true` | Parent toggle for Security & Operational Hygiene |
| `framework_rules` | `true` | Framework-specific rule evaluators (Spring Boot, React, Next.js, Angular) |

### Granular Rule Toggles (`[checks]`)

All granular toggles default to `true`:

| Parent Dimension | Key | Default | Description |
|---|---|---:|---|
| `srp` | `concerns` | `true` | Mixed operational concerns per function/method |
| `srp` | `external_calls` | `true` | External call fan-out threshold |
| `srp` | `bool_flags` | `true` | Boolean default flag parameters |
| `srp` | `lcom4` | `true` | Class LCOM4 disconnected method groups |
| `srp` | `class_methods` | `true` | Class method count threshold |
| `srp` | `class_attrs` | `true` | Class attribute/field count threshold |
| `srp` | `module_structure` | `true` | Module class, top-level function, and internal import counts |
| `size` | `func_loc` | `true` | Function/method effective LOC |
| `size` | `func_params` | `true` | Function/method parameter count |
| `size` | `nesting` | `true` | Maximum control-flow nesting depth |
| `size` | `class_loc` | `true` | Class effective LOC |
| `size` | `file_loc` | `true` | Module/file effective LOC |
| `complexity` | `cyclomatic` | `true` | Cyclomatic complexity (CC) |
| `complexity` | `cognitive` | `true` | Cognitive complexity |
| `complexity` | `returns` | `true` | Return statement count |
| `complexity` | `class_cc` | `true` | Total class cyclomatic complexity |
| `clean` | `docstrings` | `true` | Missing module/class/function docstrings |
| `clean` | `type_annotations` | `true` | Missing parameter/return type annotations |
| `clean` | `exceptions` | `true` | Bare `except:` and swallowed broad exception handlers |
| `clean` | `mid_file_imports` | `true` | Mid-file/late imports (Python) |
| `clean` | `micro_helpers` | `true` | Single-use micro-helper fragmentation |
| `clean` | `fixed_index_packing` | `true` | Fixed-index list/array packing |
| `clean` | `test_assertions` | `true` | Test assertion hygiene (`0` or `>8` assertions) |
| `clean` | `ts_ignore` | `true` | `@ts-ignore` / `@ts-nocheck` directives |

### Thresholds & Mode (`[thresholds]`)

All numeric thresholds must be `>= 0`.

| Key | Default | Description |
|---|---:|---|
| `max_ideal_func_loc_src` | `25` | Ideal effective LOC for source functions/methods |
| `max_mid_func_loc_src` | `50` | Mid breakpoint LOC for steeper source function penalties |
| `max_ideal_func_loc_test` | `40` | Ideal effective LOC for test functions/methods |
| `max_mid_func_loc_test` | `75` | Mid breakpoint LOC for steeper test function penalties |
| `max_ideal_params` | `4` | Ideal max parameters for standard functions/methods |
| `max_entrypoint_params` | `6` | Ideal max parameters for CLI/route/controller entrypoints |
| `max_ideal_nesting` | `3` | Ideal max control-flow nesting depth |
| `max_ideal_cc` | `5` | Ideal max cyclomatic complexity per function/method |
| `max_mid_cc` | `10` | Mid breakpoint CC for steeper penalties |
| `max_ideal_cogc` | `8` | Ideal max cognitive complexity per function/method |
| `max_ideal_returns` | `3` | Ideal max return statements per function/method |
| `max_ideal_concerns` | `2` | Ideal max distinct operational concerns per function/method |
| `max_ideal_external_calls` | `6` | Ideal max external call fan-out per function/method |
| `max_ideal_class_loc` | `200` | Ideal max effective LOC per class |
| `max_ideal_class_methods` | `10` | Ideal max methods per class |
| `max_ideal_class_attrs` | `7` | Ideal max attributes/fields per class |
| `max_ideal_dataclass_attrs` | `12` | Ideal max attributes/fields for data containers |
| `max_ideal_class_cc` | `25` | Ideal max total cyclomatic complexity per class |
| `max_ideal_file_loc` | `350` | Ideal max effective LOC per file |
| `max_mid_file_loc` | `600` | Mid breakpoint LOC for steeper file penalties |
| `max_ideal_micro_helpers` | `4` | Ideal max single-use micro-helpers per module |
| `single_file_mode` | `false` | Raises ideal file LOC and exempts multi-class module count |
| `max_ideal_internal_imports` | `5` | Ideal max internal module imports per file |
| `max_ideal_commits` | `8` | Ideal max Git commits touching a file before churn penalty |

### DRY / Clone Detection Settings (`[dry]`)

All numeric DRY settings must be `>= 0`, and `type3_similarity` must be in `[0.0, 1.0]`. Both short names (e.g., `min_tokens`) and prefixed names (e.g., `dry_min_tokens`) are accepted inside `[dry]`.

| Key | Default | Description |
|---|---:|---|
| `min_tokens` | `35` | Minimum normalized tokens for source clone detection |
| `min_lines` | `5` | Minimum lines for source clone detection |
| `min_tokens_test` | `55` | Minimum normalized tokens for test clone detection |
| `min_lines_test` | `8` | Minimum lines for test clone detection |
| `type3_similarity` | `0.70` | Minimum similarity ratio (`0.0–1.0`) for Type-3 clones |
| `max_gap_tokens` | `12` | Maximum token gap allowed when stitching Type-3 clones |
| `max_ideal_pct_src` | `10.0` | Ideal max duplication percentage for source files |
| `max_ideal_pct_test` | `15.0` | Ideal max duplication percentage for test files |
| `max_penalty_src` | `35.0` | Maximum Clean Code DRY penalty for source files |
| `max_penalty_test` | `25.0` | Maximum Clean Code DRY penalty for test files |
| `exclude_globs` | `[]` | List of glob patterns excluded from DRY analysis |

### Error Handling

Invalid configurations (missing explicit `--config` path, malformed TOML/JSON including auto-discovered `pyproject.toml`, unknown keys, type mismatches, out-of-range values, or weights not summing to `1.0`) exit immediately with code **`2`**:
- **Console / Markdown**: Writes `Configuration error: <reason>` (including file path and line/column for syntax errors) to `stderr`.
- **JSON (`--format json`)**: Writes `{"status": "invalid_config", "config_path": "...", "message": "..."}` to `stdout`.

### Customization Examples

**Minimal `.code-health.toml` (custom weights + disable docstrings & git):**
```toml
[weights]
srp = 0.35
size = 0.25
complexity = 0.20
clean = 0.10
security = 0.10

[checks]
git = false
docstrings = false
```

**Inside `pyproject.toml`:**
```toml
[tool.code_health.checks]
micro_helpers = false

[tool.code_health.dry]
min_tokens = 45
exclude_globs = ["**/migrations/*.py"]
```

**JSON fallback (`.code-health.json`):**
```json
{
  "checks": { "dry": false, "docstrings": false },
  "thresholds": { "max_ideal_cc": 7 }
}
```

---

## Self-Health Check & Tests

```bash
# Verify repo code health score is >= 90.0 (Grade A)
python scripts/code_health.py scripts tests/unit/test_javascript_health.py --fail-under 90.0

# Run full test suite
pytest -v
```
