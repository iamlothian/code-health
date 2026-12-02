---
name: code-health
description: Use when writing, reviewing, or refactoring Python, Java (Spring Boot), JavaScript/JSX, TypeScript/TSX, React, Next.js, or Angular code to evaluate deterministic SRP, size, complexity, clean code, and security scorecards and iteratively improve code quality.
---

# Deterministic Multi-Language Code Health

Use this skill to inspect, grade, and iteratively refactor **Python**, **Java** (including **Spring Boot**), **JavaScript / JSX** (`.js`, `.jsx`, `.mjs`, `.cjs`), and **TypeScript / TSX** (`.ts`, `.tsx`, `.mts`, `.cts`) code (including **React**, **Next.js**, and **Angular** profiles) against an objective, deterministic 0–100 engineering rubric across five dimensions:
1. **Single Responsibility & Cohesion (SRP) — 30%**
2. **Size & Readability — 25%**
3. **Complexity & Control Flow — 20%**
4. **Clean Code & Maintainability — 15%**
5. **Security & Boundary Hygiene — 10%**

Every deducted point produces an exact line-numbered finding showing what caused the smell and how much it cost. Python analysis runs out of the box with zero external dependencies on Python 3.11+.

---

## When to Use

- **During Feature Implementation:** After drafting a new function, method, component, or class, run the analyzer on your file with `--no-git` to immediately spot size, complexity, or SRP bloat before writing more code.
- **Before Declaring Done:** Ensure any modified or created files achieve **Grade A ($\ge 90.0$)** with zero critical findings before committing or requesting review.
- **During Refactoring:** Run with `--symbol <name>` or `--only-flagged` to isolate and tackle low-scoring units one by one.
- **In Quality Gates:** Use `--fail-under 90.0` (or `95.0` for high-assurance libraries) in CI or verification scripts to enforce engineering standards objectively.

---

## Quick Reference & Commands

The analyzer scripts are bundled inside this skill's `scripts/` folder:

```bash
# 1. Fast inner-loop check on a single modified file (sub-second AST/CST check)
python <path-to-skill>/scripts/code_health.py path/to/file.py --no-git
python <path-to-skill>/scripts/code_health.py path/to/File.java --no-git
python <path-to-skill>/scripts/code_health.py src/services/auth.ts --no-git

# 2. Focus on a specific class, component, or method
python <path-to-skill>/scripts/code_health.py path/to/file.py --symbol MyClass.process_item --no-git
python <path-to-skill>/scripts/code_health.py path/to/File.java --symbol OrderService.processOrder --no-git

# 3. Quality-gate threshold (exits 1 if score < 90.0) and filter clean methods
python <path-to-skill>/scripts/code_health.py src --only-flagged --fail-under 90.0 --no-git
python <path-to-skill>/scripts/code_health.py src --lang typescript --fail-under 90.0 --no-git

# 4. Multi-language repository scan with Git churn analysis
python <path-to-skill>/scripts/code_health.py src tests --format console

# 5. Language, framework, or DRY override
python <path-to-skill>/scripts/code_health.py src --lang java --framework spring-boot --no-git
python <path-to-skill>/scripts/code_health.py src --lang javascript --no-git
python <path-to-skill>/scripts/code_health.py src --lang typescript --framework react --no-git
python <path-to-skill>/scripts/code_health.py src --framework nextjs --no-git
python <path-to-skill>/scripts/code_health.py src --framework angular --no-git
python <path-to-skill>/scripts/code_health.py src --no-dry --no-git
python <path-to-skill>/scripts/code_health.py script.py --single-file --no-git

# 6. Export JSON and Markdown scorecards
python <path-to-skill>/scripts/code_health.py src tests --json-out scorecard.json --markdown-out HEALTH.md
```

> [!TIP]
> **Locating the script:**
> - Inside this repository: `python scripts/code_health.py`.
> - From global skills (`~/.gemini/config/skills/code-health`): `python ~/.gemini/config/skills/code-health/scripts/code_health.py`.
> - If copied to project `.agents/skills/code-health`: `python .agents/skills/code-health/scripts/code_health.py`.

---

## Language & Framework Auto-Detection

The analyzer automatically detects language and framework context without requiring manual flags:
- **Language Detection:** Inferred from file extensions:
  - `.py` $\to$ Python (stdlib `ast`, zero dependencies)
  - `.java` $\to$ Java
  - `.js`, `.jsx`, `.mjs`, `.cjs` $\to$ JavaScript (ECMAScript / JSX)
  - `.ts`, `.tsx`, `.mts`, `.cts` $\to$ TypeScript / TSX
- **Spring Boot Framework Detection:** Automatically enabled when:
  1. File source contains `org.springframework` imports or Spring annotations (`@RestController`, `@Service`, `@SpringBootApplication`).
  2. Workspace contains `pom.xml`, `build.gradle`, or `build.gradle.kts` referencing `spring-boot` or `org.springframework`.
- **UI Framework Detection:** Automatically enabled for JS/TS files when:
  - **React**: `.jsx`/`.tsx` JSX syntax, `react` imports, or `react` in `package.json`.
  - **Next.js**: `next` in `package.json`, `next/*` imports, or `'use client'`/`'use server'` directives.
  - **Angular**: `@angular/core` in `package.json` or `@angular/*` imports on TypeScript files.

### CLI Overrides

Override automatic detection when necessary:
- `--lang {auto,python,java,javascript,js,typescript,ts}`: Restrict discovery to a specific language.
- `--framework {auto,spring-boot,react,nextjs,angular,none}`: Force or disable framework rules (e.g., `--framework none` for vanilla Java/JS/TS).
- `--no-dry`: Disable intra-file and cross-file duplicate code (DRY) detection and Clean Code DRY penalties.
- `--single-file`: Standalone single-file mode (raises ideal file LOC to 600 for Python/JS and 750 for TypeScript/Java, exempts TS `private` methods from public JSDoc checks, and exempts multi-class count when splitting across modules is disallowed).

---

## Mandatory Native Parser Gate (Java, JavaScript & TypeScript Analysis)

To guarantee 100% syntactic precision, Java, JavaScript, and TypeScript code health analysis require their respective native Tree-Sitter parsers (`tree-sitter-java`, `tree-sitter-javascript`, `tree-sitter-typescript`). There is **zero heuristic fallback**.

If a required native parser is missing when analyzing Java, JavaScript, or TypeScript code, the CLI halts with **exit code 2** and emits a clear banner:

```text
[WARNING] Native JavaScript AST parser ('tree-sitter-javascript') is not installed.
To analyze JavaScript files, install the native parser dependencies:
  • uv (ephemeral): uv run --with tree-sitter --with tree-sitter-javascript python scripts/code_health.py <paths>
  • uv (project):   uv pip install "tree-sitter>=0.23.0" "tree-sitter-javascript>=0.23.0"
  • pip:            pip install tree-sitter tree-sitter-javascript
```

In JSON mode (`--format json`), the CLI returns:
```json
{
  "status": "missing_native_parser",
  "language": "javascript",
  "missing_packages": ["tree-sitter", "tree-sitter-javascript"],
  "install_commands": {
    "uv_ephemeral": "uv run --with tree-sitter --with tree-sitter-javascript python scripts/code_health.py",
    "uv_project": "uv pip install 'tree-sitter>=0.23.0' 'tree-sitter-javascript>=0.23.0'",
    "pip": "pip install 'py-code-health[javascript]'"
  },
  "message": "[WARNING] Native JavaScript AST parser ('tree-sitter-javascript') is not installed..."
}
```

> [!IMPORTANT]
> **Pure Python files never trigger the native parser warning.** Python analysis uses the standard library `ast` module with zero external dependencies.

---

## Interpreting Scorecards & Grade Scale

The analyzer outputs:
1. **Header Banner:** Overall composite score (0–100), letter grade (`A`–`F`), and the 5 dimension averages.
2. **Files Table:** Per-file breakdown of LOC, Git commits, dimension scores, and composite grade.
3. **Classes Table:** Per-class LOC, method count, field/attribute count, LCOM4 cohesion score, and grade.
4. **Flagged Functions & Methods Table:**
   - Location: `file:lineno`
   - Symbol: `Class.method` or `function_name`
   - Metrics: `LOC`, `CC` (Cyclomatic Complexity), `CogC` (Cognitive Complexity), `Params`, `Nesting`
   - Dimension Scores & Grade
   - **Exact Penalty Reasons:** Bulleted list detailing every deduction, e.g.:
     - `Size: LOC=48 (>25) (-34.5 pts)`
     - `Complexity: cognitive=14 (>8) (-15.0 pts)`
     - `SRP: mixes 3 concerns (filesystem_io, presentation, serialization) (-12.0 pts)`
     - `Clean: missing return type annotation (-10.0 pts)`
5. **Duplicate Code & DRY Summary Table:**
   - Rendered when clone groups are detected (`[DUPLICATE CODE & DRY SUMMARY]` in console, `## Duplicate Code & DRY Findings` in Markdown, and the `dry` summary plus per-file `duplicated_loc`, `duplication_ratio`, and `dry_score` fields in JSON).
   - Lists `DRY-001..DRY-NNN` with clone type (`type1`, `type2`, `type3`), similarity percentage, scope (`intra_file` or `cross_file`), LOC, and matching `file:Lstart-end (symbol)` occurrences.

### Grade Scale

- **Grade A (90.0 – 100.0):** Healthy, cohesive, clean code. Target for all production code.
  - **High-Assurance Quality Gates (95.0 – 100.0):** For mission-critical libraries, core infrastructure, or strict refactoring runs (`--fail-under 95.0`). Requires zero test smells, strict assertion hygiene, hoisted module imports, and tight LOC limits across all files.
- **Grade B (80.0 – 89.9):** Minor smells or slightly long methods. Easy to polish to Grade A.
- **Grade C (70.0 – 79.9):** Moderate smells (e.g. mixed concerns, high cognitive complexity).
- **Grade D / F (< 70.0):** Architectural violations, God classes, deep nesting, prototype pollution, XSS sinks, SQL injection, or dynamic code execution risks.

---

## The Iterative Refactoring Loop

When writing or refactoring code, follow this 5-step cycle:

```mermaid
flowchart TD
    A["1. Write / Modify Code"] --> B["2. Run Health Check\n(python code_health.py file --no-git)"]
    B --> C{"Composite Score >= 90.0 (Grade A)\n& No Critical Findings?"}
    C -- Yes --> D["4. Run Project Test Suite"]
    C -- No --> E["3. Apply Targeted Refactor\n(Fix Specific Finding Bullets)"]
    E --> B
    D -- Tests Pass --> F["5. Ready to Commit / Review"]
    D -- Tests Fail --> G["Fix Test Regression"] --> D
```

1. **Check Baseline:** Run `python <path-to-skill>/scripts/code_health.py path/to/file --no-git`.
2. **Isolate Worst Offenders:** Look at the Flagged Functions table. If composite is `< 90.0`, pick the lowest scoring function, component, or class.
3. **Apply Targeted Refactor:** Consult the [Scoring Rubric Reference](references/scoring-rubric.md) and open the matching language/framework playbook(s) under `references/` for the file's detected profile (e.g., `typescript-playbook.md` + `react-playbook.md`), then apply the refactoring pattern matching each finding bullet.
4. **Re-check Score:** Re-run the analyzer. Verify that the score increased and findings were resolved.
5. **Verify Behavior & Stateful Invariants:** Run the full project test suite (e.g. `pytest`, `mvn test`, `npm test` / `vitest`) after your **final** edit to guarantee the refactoring preserved behavior. For standalone/greenfield files without an existing suite, test every mutating command and boundary interaction (not just a single happy-path sample). When running TypeScript on strip-only runtimes (`node --experimental-strip-types`, `tsx`, `esbuild`), also run `tsc --noEmit --strict` when available since type-stripping performs zero compile-time checks.

### Refactoring Guardrails (Anti-Gaming & Semantic Integrity)

- **Never game the scorecard:**
  - Never pack unrelated scalar attributes into lists, tuples, arrays, or untyped dicts (`self.stats = [0, 0, 0, -1]`, `this.stats[0]`) to bypass attribute caps — extract a named `@dataclass(slots=True)` or TypeScript `interface`/data holder instead.
  - Never overload a field with dual meanings across different lifecycle phases — model distinct phases with explicit fields or discriminated unions.
  - Never extract trivial 1–4 line single-use pass-through wrappers solely to shave 1 CC or 1 LOC point; extract helpers only when they name a coherent domain invariant or serve $\ge 2$ call sites.
  - Stop refactoring once **Grade A ($\ge 90.0$)** is reached cleanly with zero critical findings — do not distort readable code chasing 98–100.
- **Preserve algorithmic complexity & hot-path invariants:** Never degrade $O(N \log N)$ or $O(1)$ structures into linear scans, per-query `.sort()`, $O(Q^2)$ `Array.shift()` queues, or repeated snapshots to shrink method LOC or class fields; keep read-only query handlers side-effect-free.
- **Preserve object-identity & lazy-deletion invariants:** When refactoring stateful loops (heaps, deques, caches), never mutate an object in place after marking it inactive for lazy deletion if containers may still hold a reference to it — construct a fresh instance or validate a generation/priority token.

---

## References & Playbooks

- [Scoring Rubric Reference](references/scoring-rubric.md): Mathematical formulas, dimension weights, metric thresholds, and penalty rules across all supported languages and frameworks.

### Language Playbooks
- [Python Playbook](references/python-playbook.md) (`python`): Concern separation, class `LCOM4`, complexity reduction, assertion hygiene, and security/exception fixes.
- [Java Playbook](references/java-playbook.md) (`java`): Method/class decomposition, `Javadoc` coverage, switch/stream refactoring, JUnit assertion hygiene, and JDBC/reflection safety.
- [JavaScript Playbook](references/javascript-playbook.md) (`javascript`): JSDoc/default typing, `var`/loose-equality cleanup, `eval`/prototype/timer fixes, and Jest/Vitest/Node `assert` hygiene.
- [TypeScript Playbook](references/typescript-playbook.md) (`typescript`): Explicit parameter/return types, avoiding `any`, empty-interface cleanup, JSDoc coverage, and strict security/test rules.

### Framework Playbooks
- [Spring Boot Playbook](references/java-spring-playbook.md) (`spring-boot`, extends Java): Constructor injection vs. `@Autowired`, controller layering, `@Transactional` scoping, and SQL parameterization.
- [React Playbook](references/react-playbook.md) (`react`, extends JS/TS): Rules of Hooks, extracting `useEffect`/`useState` sprawl into custom hooks, stable JSX keys, and XSS sinks.
- [Next.js Playbook](references/nextjs-playbook.md) (`nextjs`, extends React): App Router `'use client'` boundaries, eliminating server-only imports in client modules, and Server/Client leaf separation.
- [Angular Playbook](references/angular-playbook.md) (`angular`, extends TypeScript): Service extraction from `HttpClient` in components, `DestroyRef`/`takeUntilDestroyed` subscription cleanup, `DomSanitizer` safety, and component decomposition.
