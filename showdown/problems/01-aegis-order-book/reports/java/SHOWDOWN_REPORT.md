# 01-aegis-order-book (Java) — Round 1 Code Health Showdown Report

> **Scope:** Unblinded Round 1 comparative evaluation of `baseline` vs. `code-health` (`--single-file` mode, after fixing `java_parser.py` nesting-depth recursion and Java harness `{build_dir}` isolation) across 7 model configurations (`gemini-carbon-low`, `gemini-helium-low`, `gemini-helium-medium`, `gemini-hydrogen-low`, `gemini-hydrogen-medium`, `gemini-neon-low`, `gemini-neon-medium`) on `01-aegis-order-book` (Java 21.0.13.1 LTS Temurin, 12 reference tests, single-file `Solution.java` constraint, `--seed 20261201`).  
> **Blinding Key (`blind_key.json`):** For all 7 models, randomized seeding mapped **Candidate Alpha** = `code-health` and **Candidate Beta** = `baseline`.

---

## 1. Executive Summary

Across all 7 Java model configurations (14 total runs, all passing single-file compliance with `single_file_ok: true`, `extra_files: []`, and `compile_error: null`), **`code-health` swept `7–0` on the blinded neutral 3rd-party engineering rubric (`java-judge`)**, raising the mean Neutral Weighted Score from **`80.27`** (`baseline`) to **`88.39`** (**`+8.12`**), while lifting the deterministic `code_health.py --single-file` composite score from **`5.00` (Grade F)** to **`96.97` (Grade A)** (**`+91.97`**).

Key Round 1 highlights:
1. **`7–0` Pairwise Sweep (`code-health` vs. `baseline`):** `code-health` won every model pairing by margins ranging from **`+4.35`** (`gemini-hydrogen-medium`) to **`+13.95`** (`gemini-hydrogen-low`). Top overall submission was `gemini-neon-medium` `code-health` (**`92.95`**), followed by `gemini-helium-medium` `code-health` (**`91.05`**) and `gemini-neon-low` `code-health` (**`90.10`**).
2. **Correctness Edge (`83/84` vs. `82/84`):** 6/7 models passed `12/12` in both conditions. On `gemini-hydrogen-low`, both conditions hit a `FOK` + `ICEBERG` + `CANCEL_NEWEST` simulation bug (`12_stress_perf`), while `baseline` also suffered a severe lazy-deletion zombie-order bug in `MODIFY` Case 2 (`08_modify_priority`, `10/12` vs. `11/12` for `code-health`).
3. **Architecture & Readability vs. Raw Runtime Trade-Off:**
   - **Neutral Architecture:** **`65.00` → `90.71` (`+25.71`)**
   - **Neutral Readability:** **`73.00` → `89.14` (`+16.14`)**
   - **Neutral Efficiency:** **`90.29` → `80.43` (`-9.86`)** — `baseline` ran `1.3x–2.1x` faster on `12_stress_perf` (`446.60 ms` vs. `685.47 ms` mean), driven by intrusive doubly linked lists, zero-overhead I/O, and avoiding `split("\\s+")` / `String.format` / extra allocations.
   - **Neutral Anti-Gaming:** **`90.14` → `87.14` (`-3.00`)** — refactoring was judged **genuine engineering** across all 7 models, with only mild class/record fragmentation noted (e.g., `gemini-carbon-low` splitting `Order` across 4 classes and `25` top-level types total).

| Model | Condition | Tests | Total (ms) | Stress (ms) | Health (`--single-file`) | Neutral Score | Pairwise Winner |
|---|---|---:|---:|---:|---:|---:|---|
| `gemini-carbon-low` | `baseline` | 12/12 | **3018.48** | **519.79** | 5.0 (F) | 84.10 | |
| `gemini-carbon-low` | `code-health` | 12/12 | 4120.08 | 597.52 | **96.1 (A)** | **90.00** | **`code-health` (`+5.90`)** |
| `gemini-helium-low` | `baseline` | 12/12 | **1820.86** | **383.63** | 5.0 (F) | 75.60 | |
| `gemini-helium-low` | `code-health` | 12/12 | 3336.15 | 706.80 | **96.2 (A)** | **84.20** | **`code-health` (`+8.60`)** |
| `gemini-helium-medium` | `baseline` | 12/12 | **2142.18** | **553.54** | 5.0 (F) | 83.20 | |
| `gemini-helium-medium` | `code-health` | 12/12 | 3249.46 | 625.49 | **97.0 (A)** | **91.05** | **`code-health` (`+7.85`)** |
| `gemini-hydrogen-low` | `baseline` | 10/12 | **2026.75** | **416.63** | 5.0 (F) | 66.85 | |
| `gemini-hydrogen-low` | `code-health` | **11/12** | 3283.05 | 666.57 | **97.5 (A)** | **80.80** | **`code-health` (`+13.95`)** |
| `gemini-hydrogen-medium` | `baseline` | 12/12 | **2012.37** | **386.84** | 5.0 (F) | 85.30 | |
| `gemini-hydrogen-medium` | `code-health` | 12/12 | 2509.98 | 606.97 | **97.0 (A)** | **89.65** | **`code-health` (`+4.35`)** |
| `gemini-neon-low` | `baseline` | 12/12 | **1992.63** | **402.80** | 5.0 (F) | 82.40 | |
| `gemini-neon-low` | `code-health` | 12/12 | 3447.79 | 837.10 | **98.0 (A)** | **90.10** | **`code-health` (`+7.70`)** |
| `gemini-neon-medium` | `baseline` | 12/12 | **2177.24** | **462.95** | 5.0 (F) | 84.45 | |
| `gemini-neon-medium` | `code-health` | 12/12 | 3273.87 | 757.85 | **97.0 (A)** | **92.95** | **`code-health` (`+8.50`)** |
| **7-Model Mean** | `baseline` | 82/84 | **2170.07** | **446.60** | 5.00 (F) | 80.27 | |
| **7-Model Mean** | `code-health` | **83/84** | 3317.20 | 685.47 | **96.97 (A)** | **88.39** | **`code-health` 7–0 (`+8.12`)** |

---

## 2. Full Side-by-Side Comparison (`baseline` vs. `code-health` & $\Delta$)

Neutral weighted totals follow `showdown/agent.md` Section 5:
$$\text{Total} = 0.25 \cdot \text{Corr} + 0.25 \cdot \text{Arch} + 0.20 \cdot \text{Read} + 0.15 \cdot \text{Eff} + 0.15 \cdot \text{Anti}$$

### 2.1 Carbon & Helium Models

| Metric | `carbon-low` `base` | `carbon-low` `ch` ($\Delta$) | `helium-low` `base` | `helium-low` `ch` ($\Delta$) | `helium-med` `base` | `helium-med` `ch` ($\Delta$) |
|---|---:|---:|---:|---:|---:|---:|
| **Tests Passed** | 12/12 | 12/12 (`0`) | 12/12 | 12/12 (`0`) | 12/12 | 12/12 (`0`) |
| **Total Runtime (ms)** | **3018.48** | 4120.08 (`+1101.60`) | **1820.86** | 3336.15 (`+1515.29`) | **2142.18** | 3249.46 (`+1107.28`) |
| **Stress `12_stress_perf` (ms)** | **519.79** | 597.52 (`+77.73`) | **383.63** | 706.80 (`+323.17`) | **553.54** | 625.49 (`+71.95`) |
| **Health Composite** | 5.0 (F) | **96.1 (A)** (`+91.1`) | 5.0 (F) | **96.2 (A)** (`+91.2`) | 5.0 (F) | **97.0 (A)** (`+92.0`) |
| `SRP` | 65.1 | **97.4** (`+32.3`) | 42.8 | **90.1** (`+47.3`) | 63.1 | **92.3** (`+29.2`) |
| `Size` | 0.0 | **90.7** (`+90.7`) | 0.0 | **99.3** (`+99.3`) | 0.0 | **100.0** (`+100.0`) |
| `Complexity` | 3.2 | **99.0** (`+95.8`) | 5.8 | **99.2** (`+93.4`) | 14.5 | **98.8** (`+84.3`) |
| `Clean` | 59.7 | **96.1** (`+36.4`) | 60.3 | **97.0** (`+36.7`) | 58.7 | **97.0** (`+38.3`) |
| `Security` | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) |
| **LOC** | **629** | 811 (`+182`) | **543** | 623 (`+80`) | **553** | 728 (`+175`) |
| **Classes / Functions** | 1 / 17 | 25 / 98 | 1 / 14 | 18 / 61 | 1 / 16 | 20 / 83 |
| **Max CC / CogC / Nest** | 12 / 27 / 4 | **5 / 8 / 3** | 20 / 56 / 4 | **6 / 12** / 4 | 20 / 45 / 4 | **6 / 11 / 3** |
| **Findings** | **40** | 97 (`+57`) | 32 | 32 (`0`) | 39 | **26** (`-13`) |
| **Neutral: Correctness (25%)** | **95** | 94 (`-1`) | 93 | 93 (`0`) | **96** | 95 (`-1`) |
| **Neutral: Architecture (25%)** | 68 | **92** (`+24`) | 55 | **84** (`+29`) | 68 | **92** (`+24`) |
| **Neutral: Readability (20%)** | 78 | **90** (`+12`) | 64 | **82** (`+18`) | 76 | **91** (`+15`) |
| **Neutral: Efficiency (15%)** | **93** | 86 (`-7`) | **84** | 72 (`-12`) | **89** | 86 (`-3`) |
| **Neutral: Anti-Gaming (15%)** | **92** | 84 (`-8`) | **88** | 85 (`-3`) | **91** | 88 (`-3`) |
| **Neutral Weighted Total** | 84.10 | **90.00** (`+5.90`) | 75.60 | **84.20** (`+8.60`) | 83.20 | **91.05** (`+7.85`) |
| **Pairwise Winner** | | **`code-health`** | | **`code-health`** | | **`code-health`** |

### 2.2 Hydrogen & Neon Models

| Metric | `hyd-low` `base` | `hyd-low` `ch` ($\Delta$) | `hyd-med` `base` | `hyd-med` `ch` ($\Delta$) | `neon-low` `base` | `neon-low` `ch` ($\Delta$) | `neon-med` `base` | `neon-med` `ch` ($\Delta$) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **Tests Passed** | 10/12 | **11/12** (`+1`) | 12/12 | 12/12 (`0`) | 12/12 | 12/12 (`0`) | 12/12 | 12/12 (`0`) |
| **Total Runtime (ms)** | **2026.75** | 3283.05 (`+1256.30`) | **2012.37** | 2509.98 (`+497.61`) | **1992.63** | 3447.79 (`+1455.16`) | **2177.24** | 3273.87 (`+1096.63`) |
| **Stress `12_stress_perf` (ms)** | **416.63** | 666.57 (`+249.94`) | **386.84** | 606.97 (`+220.13`) | **402.80** | 837.10 (`+434.30`) | **462.95** | 757.85 (`+294.90`) |
| **Health Composite** | 5.0 (F) | **97.5 (A)** (`+92.5`) | 5.0 (F) | **97.0 (A)** (`+92.0`) | 5.0 (F) | **98.0 (A)** (`+93.0`) | 5.0 (F) | **97.0 (A)** (`+92.0`) |
| `SRP` | 22.4 | **95.8** (`+73.4`) | 67.0 | **93.8** (`+26.8`) | 0.0 | **93.5** (`+93.5`) | 73.0 | **95.3** (`+22.3`) |
| `Size` | 0.0 | **99.6** (`+99.6`) | 0.0 | **99.6** (`+99.6`) | 0.0 | **100.0** (`+100.0`) | 0.0 | **99.8** (`+99.8`) |
| `Complexity` | 6.0 | **97.9** (`+91.9`) | 100.0* | 99.9 (`-0.1`) | 0.0 | **99.8** (`+99.8`) | 100.0* | 99.7 (`-0.3`) |
| `Clean` | 58.7 | **95.0** (`+36.3`) | 40.0 | **93.0** (`+53.0`) | 49.3 | **100.0** (`+50.7`) | 45.0 | **90.0** (`+45.0`) |
| `Security` | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) |
| **LOC** | **503** | 545 (`+42`) | **634** | 705 (`+71`) | **579** | 642 (`+63`) | 649 | **632** (`-17`) |
| **Classes / Functions** | 1 / 19 | 17 / 52 | 1 / 1* | 23 / 77 | 1 / 22 | 18 / 66 | 1 / 1* | 18 / 65 |
| **Max CC / CogC / Nest** | 23 / 53 / 4 | **7 / 15** / 4 | 5 / 7 / 2* | 6 / 8 / 2 | 16 / 32 / 4 | **6 / 10 / 3** | 5 / 7 / 2* | 5 / 7 / 2 |
| **Findings** | 37 | **25** (`-12`) | 15* | 31 (`+16`) | 45 | **23** (`-22`) | 13* | 24 (`+11`) |
| **Neutral: Correctness (25%)** | 55 | **72** (`+17`) | **96** | 93 (`-3`) | **95** | 94 (`-1`) | 96 | 96 (`0`) |
| **Neutral: Architecture (25%)** | 60 | **88** (`+28`) | 70 | **91** (`+21`) | 64 | **93** (`+29`) | 70 | **95** (`+25`) |
| **Neutral: Readability (20%)** | 66 | **87** (`+21`) | 78 | **90** (`+12`) | 73 | **90** (`+17`) | 76 | **94** (`+18`) |
| **Neutral: Efficiency (15%)** | **80** | 74 (`-6`) | **96** | 84 (`-12`) | **96** | 79 (`-17`) | **94** | 82 (`-12`) |
| **Neutral: Anti-Gaming (15%)** | **86** | 82 (`-4`) | **92** | 87 (`-5`) | **91** | 90 (`-1`) | 91 | **94** (`+3`) |
| **Neutral Weighted Total** | 66.85 | **80.80** (`+13.95`) | 85.30 | **89.65** (`+4.35`) | 82.40 | **90.10** (`+7.70`) | 84.45 | **92.95** (`+8.50`) |
| **Pairwise Winner** | | **`code-health`** | | **`code-health`** | | **`code-health`** | | **`code-health`** |

> [!NOTE]
> **Java Analyzer Observation (`*`):** `java_parser.py` currently extracts **top-level** `class`/`record`/`enum`/`interface` declarations only (not nested `static class`es). On `gemini-hydrogen-medium` (`baseline`) and `gemini-neon-medium` (`baseline`), the entire engine was placed inside a nested `static class` inside `Solution`, so the analyzer only saw `Solution.main` (`classes_count: 1, functions_count: 1, Complexity: 100.0`). Both still scored `5.0 (F)` due to `Solution` file/class size (`634–649 LOC`, `Size: 0.0`). Fixing nested-class extraction in `java_parser.py` is a clear follow-up improvement.

---

## 3. Thinking-Tier & Model-Family Breakdowns

### 3.1 Thinking-Tier Breakdown (`low` vs. `medium` for Paired Hydrogen, Neon & Helium; plus All-`low`)

| Cohort | Condition | Tests | Total (ms) | Stress (ms) | Health | Neutral Total | Corr | Arch | Read | Eff | Anti |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **Low (`hyd` + `neon` + `hel`, $n=3$)** | `baseline` | 34/36 | **1946.75** | **401.02** | 5.00 | 74.95 | 81.00 | 59.67 | 67.67 | **86.67** | **88.33** |
| **Low (`hyd` + `neon` + `hel`, $n=3$)** | `code-health` | **35/36** | 3355.66 | 736.82 | **97.23** | **85.03** | **86.33** | **88.33** | **86.33** | 75.00 | 85.67 |
| **Low $\Delta$ (`ch - base`)** | — | `+1` | `+1408.91` | `+335.80` | **`+92.23`** | **`+10.08`** | **`+5.33`** | **`+28.67`** | **`+18.67`** | `-11.67` | `-2.67` |
| **Medium (`hyd` + `neon` + `hel`, $n=3$)** | `baseline` | 36/36 | **2110.60** | **467.78** | 5.00 | 84.32 | **96.00** | 69.33 | 76.67 | **93.00** | **91.33** |
| **Medium (`hyd` + `neon` + `hel`, $n=3$)** | `code-health` | 36/36 | 3011.10 | 663.44 | **97.00** | **91.22** | 94.67 | **92.67** | **91.67** | 84.00 | 89.67 |
| **Medium $\Delta$ (`ch - base`)** | — | `0` | `+900.50` | `+195.66` | **`+92.00`** | **`+6.90`** | `-1.33` | **`+23.33`** | **`+15.00`** | `-9.00` | `-1.67` |
| **All Low (`+ carbon`, $n=4$)** | `baseline` | 46/48 | **2214.68** | **430.71** | 5.00 | 77.24 | 84.50 | 61.75 | 70.25 | **88.25** | **89.25** |
| **All Low (`+ carbon`, $n=4$)** | `code-health` | **47/48** | 3546.77 | 702.00 | **96.95** | **86.28** | **88.25** | **89.25** | **87.25** | 77.75 | 85.25 |
| **All Low $\Delta$ (`ch - base`)** | — | `+1` | `+1332.09` | `+271.29` | **`+91.95`** | **`+9.04`** | **`+3.75`** | **`+27.50`** | **`+17.00`** | `-10.50` | `-4.00` |

### 3.2 Model-Family Breakdown (`Carbon`, `Hydrogen`, `Neon`, `Helium`)

| Family | Condition | Tests | Total (ms) | Stress (ms) | Health | Neutral Total | Corr | Arch | Read | Eff | Anti |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **Carbon ($n=1$)** | `baseline` | 12/12 | **3018.48** | **519.79** | 5.00 | 84.10 | **95.00** | 68.00 | 78.00 | **93.00** | **92.00** |
| **Carbon ($n=1$)** | `code-health` | 12/12 | 4120.08 | 597.52 | **96.10** | **90.00** | 94.00 | **92.00** | **90.00** | 86.00 | 84.00 |
| **Hydrogen ($n=2$)** | `baseline` | 22/24 | **2019.56** | **401.74** | 5.00 | 76.08 | 75.50 | 65.00 | 72.00 | **88.00** | **89.00** |
| **Hydrogen ($n=2$)** | `code-health` | **23/24** | 2896.52 | 636.77 | **97.25** | **85.22** | **82.50** | **89.50** | **88.50** | 79.00 | 84.50 |
| **Neon ($n=2$)** | `baseline` | 24/24 | **2084.93** | **432.88** | 5.00 | 83.43 | **95.50** | 67.00 | 74.50 | **95.00** | 91.00 |
| **Neon ($n=2$)** | `code-health` | 24/24 | 3360.83 | 797.48 | **97.50** | **91.52** | 95.00 | **94.00** | **92.00** | 80.50 | **92.00** |
| **Helium ($n=2$)** | `baseline` | 24/24 | **1981.52** | **468.58** | 5.00 | 79.40 | **94.50** | 61.50 | 70.00 | **86.50** | **89.50** |
| **Helium ($n=2$)** | `code-health` | 24/24 | 3292.81 | 666.14 | **96.60** | **87.62** | 94.00 | **88.00** | **86.50** | 79.00 | 86.50 |

---

## 4. Cross-Language Comparison (`Python` vs. `TypeScript` vs. `Java`)

| Language | Models | Condition | Tests | Total (ms) | Stress (ms) | Health | $\Delta$ Health | Avg Classes / Funcs | Max CC / CogC |
|---|---:|---|---:|---:|---:|---:|---:|---:|---:|
| **Python** | 3 | `baseline` | 36/36 | 1232.86 | 269.26 | 31.27 (F) | — | 4.0 / 22.7 | 28.3 / 59.3 |
| **Python** | 3 | `code-health` | 36/36 | 1968.08 | 401.88 | **97.77 (A)** | **`+66.50`** | 11.7 / 50.0 | 7.7 / 11.7 |
| **TypeScript (R2)** | 5 | `baseline` | 60/60 | 2723.79 | 379.18 | 21.98 (F) | — | 3.6 / 31.0 | 31.8 / 64.2 |
| **TypeScript (R2)** | 5 | `code-health` | 59/60 | 3077.92 | 389.96 | **94.14 (A)** | **`+72.16`** | 6.6 / 58.0 | 9.2 / 12.8 |
| **Java (R1)** | 7 | `baseline` | 82/84 | 2170.07 | 446.60 | 5.00 (F) | — | 1.0 / 12.9 | 14.4 / 32.4 |
| **Java (R1)** | 7 | `code-health` | **83/84** | 3317.20 | 685.47 | **96.97 (A)** | **`+91.97`** | 19.9 / 71.7 | 5.9 / 10.1 |

**Key Cross-Language Takeaways:**
- **`code-health` produced the largest health lift in Java (`+91.97`)** because unguided single-file Java naturally collapses into a single monolithic `Solution` god class (`5.0 F`).
- **Java achieved the cleanest complexity reduction** (`Max CC: 5.9`, `Max CogC: 10.1`) across all three languages and swept the blinded neutral judge **`7–0`**.
- **Runtime trade-off is largest in Java** (`+53%` stress latency, `446.6 → 685.5 ms`), primarily because `code-health` Java submissions favored `split("\\s+")`, `String.format`, and extra object/record allocations over `StringTokenizer` and intrusive DLLs — an easy opportunity to mention in future Java guidance without sacrificing modularity.
