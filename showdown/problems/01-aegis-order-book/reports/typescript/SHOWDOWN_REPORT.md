# 01-aegis-order-book (TypeScript) — Round 2 Code Health Showdown Report

> **Scope:** Unblinded Round 2 comparative evaluation of `baseline` vs. refreshed `code-health` (`--single-file` mode, post-TS skill & analyzer parity upgrades) across 5 model configurations (`gemini-carbon-low`, `gemini-hydrogen-low`, `gemini-hydrogen-medium`, `gemini-neon-low`, `gemini-neon-medium`) on `01-aegis-order-book` (TypeScript executed via `node --experimental-strip-types`, 12 reference tests, single-file `solution.ts` constraint, `--seed 2026120202`).  
> **Blinding Key (`blind_key.json`):**
> - `gemini-carbon-low`: **Candidate Alpha** = `code-health`, **Candidate Beta** = `baseline`
> - `gemini-hydrogen-low`: **Candidate Alpha** = `baseline`, **Candidate Beta** = `code-health`
> - `gemini-hydrogen-medium`: **Candidate Alpha** = `baseline`, **Candidate Beta** = `code-health`
> - `gemini-neon-low`: **Candidate Alpha** = `baseline`, **Candidate Beta** = `code-health`
> - `gemini-neon-medium`: **Candidate Alpha** = `baseline`, **Candidate Beta** = `code-health`

---

## 1. Executive Summary

Across all 5 TypeScript model configurations (10 total runs, all passing single-file compliance with `single_file_ok: true`, `extra_files: []`, and `compile_error: null`), **Round 2 `code-health` swept `5–0` on the blinded neutral 3rd-party engineering rubric (`ts-judge-2`)**, raising the mean Neutral Weighted Score from **`79.43`** (`baseline`) to **`88.93`** (**`+9.50`**), while lifting the deterministic `code_health.py --single-file` composite score from **`21.98` (Grade F)** to **`94.14` (Grade A)** (**`+72.16`**).

Key Round 2 highlights and Round 1 $\rightarrow$ Round 2 shifts:
1. **`5–0` Pairwise Sweep (`code-health` vs. `baseline`):** Unlike Round 1 (`3–2`, where both `hydrogen` models lost to `baseline`), Round 2 `code-health` won every model pairing, led by `gemini-carbon-low` (**`94.80`** vs. `78.90`, **`+15.90`**) and `gemini-neon-low` (**`91.05`** vs. `78.00`, **`+13.05`**).
2. **Major Efficiency Recovery (`78.4 -> 87.6`, `+9.2` Neutral Eff; `413.77 -> 389.96 ms` stress):** The TS parity upgrades eliminated the worst Round 1 algorithmic regressions. Mean `code-health` `12_stress_perf` runtime improved by **`-23.81 ms`** (`413.77 -> 389.96 ms`), highlighted by `gemini-hydrogen-medium` jumping **`+23`** points in Neutral Efficiency (`66 -> 89`, stress `431.35 -> 381.98 ms`) and `gemini-carbon-low` jumping **`+9`** (`86 -> 95`, stress `434.26 -> 376.66 ms`).
3. **Remaining Correctness & Anti-Gaming Gaps:**
   - **Correctness (`59/60` in both rounds):** `gemini-hydrogen-low` (`code-health`) again failed `12_stress_perf` (`11/12`) on an `ICEBERG` + `CANCEL_NEWEST` FOK simulation bug (`scanLevelForFok` summing `visibleQty + hiddenQty` immediately rather than simulating iceberg FIFO rotation), and `gemini-hydrogen-medium` (`code-health`) used IEEE-754 `number` instead of `bigint` for prices/quantities/counts (`Corr 95 -> 88`).
   - **Anti-Gaming (`85.4 -> 86.0`, `+0.6`):** `gemini-carbon-low` (`82 -> 93`, `+11`) eliminated most thin-wrapper padding, but `gemini-neon-low` (`92 -> 86`, `-6`), `gemini-neon-medium` (`84 -> 83`, `-1`), and `gemini-hydrogen-medium` (`84 -> 83`, `-1`) still exhibited mild hot-path helper fragmentation and public mutable container exposure.

| Model | Condition | Tests | Total (ms) | Stress (ms) | Health (`--single-file`) | Neutral Score | Pairwise Winner |
|---|---|---:|---:|---:|---:|---:|---|
| `gemini-carbon-low` | `baseline` | 12/12 | **2796.16** | 398.78 | 14.6 (F) | 78.90 | |
| `gemini-carbon-low` | `code-health` | 12/12 | 3104.45 | **376.66** | **96.4 (A)** | **94.80** | **`code-health` (`+15.90`)** |
| `gemini-hydrogen-low` | `baseline` | **12/12** | **2731.77** | **365.79** | 22.3 (F) | 77.40 | |
| `gemini-hydrogen-low` | `code-health` | 11/12 | 3059.65 | 408.96 | **92.3 (A)** | **80.45** | **`code-health` (`+3.05`)** |
| `gemini-hydrogen-medium` | `baseline` | 12/12 | **2762.54** | 415.12 | 29.1 (F) | 80.00 | |
| `gemini-hydrogen-medium` | `code-health` | 12/12 | 3047.47 | **381.98** | **93.4 (A)** | **88.30** | **`code-health` (`+8.30`)** |
| `gemini-neon-low` | `baseline` | 12/12 | **2656.77** | **360.51** | 14.7 (F) | 78.00 | |
| `gemini-neon-low` | `code-health` | 12/12 | 3104.81 | 377.13 | **93.8 (A)** | **91.05** | **`code-health` (`+13.05`)** |
| `gemini-neon-medium` | `baseline` | 12/12 | **2671.69** | **355.70** | 29.2 (F) | 82.85 | |
| `gemini-neon-medium` | `code-health` | 12/12 | 3073.23 | 405.06 | **94.8 (A)** | **90.05** | **`code-health` (`+7.20`)** |
| **5-Model Mean** | `baseline` | **60/60** | **2723.79** | **379.18** | **21.98 (F)** | 79.43 | |
| **5-Model Mean** | `code-health` | 59/60 | 3077.92 | 389.96 | **94.14 (A)** | **88.93** | **`code-health` 5–0 (`+9.50`)** |

---

## 2. Full Round 2 Side-by-Side Comparison (`baseline` vs. `code-health` & $\Delta$)

Neutral weighted totals follow `showdown/agent.md` Section 5:
$$\text{Total} = 0.25 \cdot \text{Corr} + 0.25 \cdot \text{Arch} + 0.20 \cdot \text{Read} + 0.15 \cdot \text{Eff} + 0.15 \cdot \text{Anti}$$

### 2.1 Carbon & Hydrogen Models

| Metric | `carbon-low` `base` | `carbon-low` `ch` ($\Delta$) | `hydrogen-low` `base` | `hydrogen-low` `ch` ($\Delta$) | `hydrogen-med` `base` | `hydrogen-med` `ch` ($\Delta$) |
|---|---:|---:|---:|---:|---:|---:|
| **Tests Passed** | 12/12 | 12/12 (`0`) | **12/12** | 11/12 (`-1`) | 12/12 | 12/12 (`0`) |
| **Total Runtime (ms)** | **2796.16** | 3104.45 (`+308.29`) | **2731.77** | 3059.65 (`+327.88`) | **2762.54** | 3047.47 (`+284.93`) |
| **Stress `12_stress_perf` (ms)** | 398.78 | **376.66** (`-22.12`) | **365.79** | 408.96 (`+43.17`) | 415.12 | **381.98** (`-33.14`) |
| **Health Composite** | 14.6 (F) | **96.4 (A)** (`+81.8`) | 22.3 (F) | **92.3 (A)** (`+70.0`) | 29.1 (F) | **93.4 (A)** (`+64.3`) |
| `SRP` | 70.3 | **99.3** (`+29.0`) | 85.5 | **93.1** (`+7.6`) | 83.7 | **90.6** (`+6.9`) |
| `Size` | 9.6 | **92.1** (`+82.5`) | 17.4 | **98.1** (`+80.7`) | 24.1 | **96.1** (`+72.0`) |
| `Complexity` | 22.8 | **98.0** (`+75.2`) | 17.3 | **77.2** (`+59.9`) | 25.2 | **89.1** (`+63.9`) |
| `Clean` | 46.5 | **93.0** (`+46.5`) | 70.5 | **96.2** (`+25.7`) | 48.8 | **96.0** (`+47.2`) |
| `Security` | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) |
| **LOC** | 847 | **800** (`-47`) | **632** | 649 (`+17`) | 771 | **769** (`-2`) |
| **Classes / Functions** | 5 / 37 | 6 / 62 | 2 / 25 | 5 / 47 | 4 / 31 | 8 / 65 |
| **Max CC / CogC / Nest** | 22 / 48 / 8 | **6 / 8 / 3** | 42 / 64 / 5 | **10 / 23** / 6 | 38 / 77 / 7 | **10 / 11 / 3** |
| **Findings (DRY Clone Groups)** | 91 (9) | **14 (2)** | 50 (3) | **34 (1)** | 83 (8) | **31 (1)** |
| **Neutral: Correctness (25%)** | 94 | **98** (`+4`) | **89** | 68 (`-21`) | **96** | 88 (`-8`) |
| **Neutral: Architecture (25%)** | 68 | **94** (`+26`) | 66 | **86** (`+20`) | 68 | **90** (`+22`) |
| **Neutral: Readability (20%)** | 66 | **93** (`+27`) | 65 | **86** (`+21`) | 66 | **90** (`+24`) |
| **Neutral: Efficiency (15%)** | 88 | **95** (`+7`) | **85** | 80 (`-5`) | **90** | 89 (`-1`) |
| **Neutral: Anti-Gaming (15%)** | 80 | **93** (`+13`) | **86** | 85 (`-1`) | 82 | **83** (`+1`) |
| **Neutral Weighted Total** | 78.90 | **94.80** (`+15.90`) | 77.40 | **80.45** (`+3.05`) | 80.00 | **88.30** (`+8.30`) |
| **Pairwise Winner** | | **`code-health`** | | **`code-health`** | | **`code-health`** |

### 2.2 Neon Models & 5-Model Aggregate

| Metric | `neon-low` `base` | `neon-low` `ch` ($\Delta$) | `neon-med` `base` | `neon-med` `ch` ($\Delta$) | **5-Model Mean `base`** | **5-Model Mean `ch` ($\Delta$)** |
|---|---:|---:|---:|---:|---:|---:|
| **Tests Passed** | 12/12 | 12/12 (`0`) | 12/12 | 12/12 (`0`) | **60/60** | 59/60 (`-1`) |
| **Total Runtime (ms)** | **2656.77** | 3104.81 (`+448.04`) | **2671.69** | 3073.23 (`+401.54`) | **2723.79** | 3077.92 (`+354.14`) |
| **Stress `12_stress_perf` (ms)** | **360.51** | 377.13 (`+16.62`) | **355.70** | 405.06 (`+49.36`) | **379.18** | 389.96 (`+10.78`) |
| **Health Composite** | 14.7 (F) | **93.8 (A)** (`+79.1`) | 29.2 (F) | **94.8 (A)** (`+65.6`) | 21.98 (F) | **94.14 (A)** (`+72.16`) |
| `SRP` | 55.9 | **95.6** (`+39.7`) | 82.3 | **94.3** (`+12.0`) | 75.54 | **94.58** (`+19.04`) |
| `Size` | 11.5 | **99.3** (`+87.8`) | 24.2 | **97.6** (`+73.4`) | 17.36 | **96.64** (`+79.28`) |
| `Complexity` | 9.7 | **85.2** (`+75.5`) | 28.6 | **89.3** (`+60.7`) | 20.72 | **87.76** (`+67.04`) |
| `Clean` | 46.9 | **88.4** (`+41.5`) | 44.5 | **95.3** (`+50.8`) | 51.44 | **93.78** (`+42.34`) |
| `Security` | 100.0 | 100.0 (`0.0`) | 100.0 | 100.0 (`0.0`) | 100.00 | 100.00 (`0.00`) |
| **LOC** | **683** | 749 (`+66`) | 793 | **766** (`-27`) | **745.2** | 746.6 (`+1.4`) |
| **Classes / Functions** | 2 / 30 | 7 / 54 | 5 / 32 | 7 / 62 | 3.6 / 31.0 | 6.6 / 58.0 |
| **Max CC / CogC / Nest** | 26 / 55 / 7 | **10 / 10 / 3** | 31 / 77 / 8 | **10 / 12 / 3** | 31.8 / 64.2 / 7.0 | **9.2 / 12.8 / 3.6** |
| **Findings (DRY Clone Groups)** | 75 (11) | **41 (3)** | 86 (7) | **29 (1)** | 77.0 (7.6) | **29.8 (1.6)** |
| **Neutral: Correctness (25%)** | 90 | **96** (`+6`) | 95 | 95 (`0`) | **92.80** | 89.00 (`-3.80`) |
| **Neutral: Architecture (25%)** | 65 | **91** (`+26`) | 72 | **91** (`+19`) | 67.80 | **90.40** (`+22.60`) |
| **Neutral: Readability (20%)** | 65 | **91** (`+26`) | 69 | **91** (`+22`) | 66.20 | **90.20** (`+24.00`) |
| **Neutral: Efficiency (15%)** | **94** | 88 (`-6`) | **96** | 86 (`-10`) | **90.60** | 87.60 (`-3.00`) |
| **Neutral: Anti-Gaming (15%)** | 81 | **86** (`+5`) | **86** | 83 (`-3`) | 83.00 | **86.00** (`+3.00`) |
| **Neutral Weighted Total** | 78.00 | **91.05** (`+13.05`) | 82.85 | **90.05** (`+7.20`) | 79.43 | **88.93** (`+9.50`) |
| **Pairwise Winner** | | **`code-health`** | | **`code-health`** | | **`code-health` (5–0)** |

---

## 3. Aggregate Means, Thinking-Tier & Model-Family Breakdowns

### 3.1 Thinking-Tier Breakdown (`low` vs. `medium` for Paired Hydrogen & Neon; plus All-`low`)

| Cohort | Condition | Tests | Total (ms) | Stress (ms) | Health | Neutral Total | Corr | Arch | Read | Eff | Anti |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **Low (`hydrogen` + `neon`, $n=2$)** | `baseline` | **24/24** | **2694.27** | **363.15** | 18.50 | 77.70 | **89.50** | 65.50 | 65.00 | **89.50** | 83.50 |
| **Low (`hydrogen` + `neon`, $n=2$)** | `code-health` | 23/24 | 3082.23 | 393.04 | **93.05** | **85.75** | 82.00 | **88.50** | **88.50** | 84.00 | **85.50** |
| **Low $\Delta$ (`ch - base`)** | — | `-1` | `+387.96` | `+29.89` | **`+74.55`** | **`+8.05`** | `-7.50` | **`+23.00`** | **`+23.50`** | `-5.50` | **`+2.00`** |
| **Medium (`hydrogen` + `neon`, $n=2$)** | `baseline` | 24/24 | **2717.11** | **385.41** | 29.15 | 81.42 | **95.50** | 70.00 | 67.50 | **93.00** | **84.00** |
| **Medium (`hydrogen` + `neon`, $n=2$)** | `code-health` | 24/24 | 3060.35 | 393.52 | **94.10** | **89.17** | 91.50 | **90.50** | **90.50** | 87.50 | 83.00 |
| **Medium $\Delta$ (`ch - base`)** | — | `0` | `+343.24` | `+8.11` | **`+64.95`** | **`+7.75`** | `-4.00` | **`+20.50`** | **`+23.00`** | `-5.50` | `-1.00` |
| **All Low (`carbon` + `hyd` + `neon`, $n=3$)** | `baseline` | **36/36** | **2728.23** | **375.03** | 17.20 | 78.10 | **91.00** | 66.33 | 65.33 | **89.00** | 82.33 |
| **All Low (`carbon` + `hyd` + `neon`, $n=3$)** | `code-health` | 35/36 | 3089.64 | 387.58 | **94.17** | **88.77** | 87.33 | **90.33** | **90.00** | 87.67 | **88.00** |
| **All Low $\Delta$ (`ch - base`)** | — | `-1` | `+361.40` | `+12.56` | **`+76.97`** | **`+10.67`** | `-3.67` | **`+24.00`** | **`+24.67`** | `-1.33` | **`+5.67`** |

**Thinking-Tier Takeaways:**
- Raising thinking from `low` to `medium` (paired `hydrogen` + `neon`) eliminated the test failure (`23/24 -> 24/24`) and boosted Neutral Correctness by **`+9.50`** under `code-health` (`82.00 -> 91.50`) and **`+6.00`** under `baseline` (`89.50 -> 95.50`), lifting `code-health` Neutral totals from `85.75` to `89.17` (`+3.42`).
- Unlike Round 1, `medium` thinking did **not** suffer a deeper Efficiency drop than `low` (`-5.50` in both tiers), though `medium` showed slightly more helper/context fragmentation (`Anti 83.00` vs. `85.50` in `low`).

### 3.2 Model-Family Comparison (`Hydrogen`, `Neon`, `Carbon`)

| Family | Condition | Tests | Total (ms) | Stress (ms) | Health | Neutral Total | Corr | Arch | Read | Eff | Anti |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **Hydrogen (`low` + `med`, $n=2$)** | `baseline` | **24/24** | **2747.15** | **390.46** | 25.70 | 78.70 | **92.50** | 67.00 | 65.50 | **87.50** | 84.00 |
| **Hydrogen (`low` + `med`, $n=2$)** | `code-health` | 23/24 | 3053.56 | 395.47 | **92.85** | **84.38** | 78.00 | **88.00** | **88.00** | 84.50 | 84.00 |
| **Hydrogen $\Delta$** | — | `-1` | `+306.41` | `+5.01` | **`+67.15`** | **`+5.67`** | `-14.50` | **`+21.00`** | **`+22.50`** | `-3.00` | `0.00` |
| **Neon (`low` + `med`, $n=2$)** | `baseline` | 24/24 | **2664.23** | **358.11** | 21.95 | 80.42 | 92.50 | 68.50 | 67.00 | **95.00** | 83.50 |
| **Neon (`low` + `med`, $n=2$)** | `code-health` | 24/24 | 3089.02 | 391.10 | **94.30** | **90.55** | **95.50** | **91.00** | **91.00** | 87.00 | **84.50** |
| **Neon $\Delta$** | — | `0` | `+424.79` | `+32.99` | **`+72.35`** | **`+10.12`** | **`+3.00`** | **`+22.50`** | **`+24.00`** | `-8.00` | **`+1.00`** |
| **Carbon (`low`, $n=1$)** | `baseline` | 12/12 | **2796.16** | 398.78 | 14.60 | 78.90 | 94.00 | 68.00 | 66.00 | 88.00 | 80.00 |
| **Carbon (`low`, $n=1$)** | `code-health` | 12/12 | 3104.45 | **376.66** | **96.40** | **94.80** | **98.00** | **94.00** | **93.00** | **95.00** | **93.00** |
| **Carbon $\Delta$** | — | `0` | `+308.29` | `-22.12` | **`+81.80`** | **`+15.90`** | **`+4.00`** | **`+26.00`** | **`+27.00`** | **`+7.00`** | **`+13.00`** |

**Family Takeaways:**
- **Carbon** (`low`) delivered the strongest Round 2 `code-health` submission (**`94.80`**, `+15.90` over `baseline`), winning **every single criterion** (`Corr 98`, `Arch 94`, `Read 93`, `Eff 95`, `Anti 93`) and running faster on stress than its own `baseline` (`376.66` vs. `398.78 ms`).
- **Neon** remained highly consistent (**`90.55` mean**, `+10.12` over `baseline`, `24/24` tests, `95.50` Corr, `91.00` Arch/Read).
- **Hydrogen** improved substantially vs. Round 1 (`78.70 -> 84.38` vs. `baseline` `+5.67` in Round 2, winning both `low` and `medium` pairings), though it still showed correctness vulnerabilities under `code-health` (`hydrogen-low` `11/12` FOK iceberg bug; `hydrogen-medium` using IEEE-754 `number` instead of `bigint` for prices/quantities).

---

## 4. TypeScript Round 1 vs. Round 2 (`code-health` Before vs. After Skill/Analyzer Upgrades)

Between Round 1 (`--seed 2026120201`, evaluated by `ts-judge-1`) and Round 2 (`--seed 2026120202`, evaluated by `ts-judge-2`), the `code-health` skill (`typescript-playbook.md` guidance) and deterministic analyzer (`code_health.py`) were upgraded, and all 5 `code-health` TypeScript solutions were regenerated while the 5 `baseline` solutions remained unchanged.

*(Note: Under the upgraded `code_health.py`, the unchanged `baseline` solutions shifted in deterministic composite from `8.20 (F)` to `21.98 (F)` due to recalibrated Size/Clean thresholds, and `ts-judge-2` scored baseline monoliths more strictly than `ts-judge-1` — `79.43` vs. `84.75` — especially for public mutable field exposure and overloaded `Order.visibleQty`.)*

| Model (`code-health`) | Round | Tests | Total (ms) | Stress (ms) | Health (`--single-file`) | Neutral Total | Corr (25%) | Arch (25%) | Read (20%) | Eff (15%) | Anti (15%) | vs. Baseline Margin |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| `gemini-carbon-low` | **R1** | 12/12 | 3093.02 | 434.26 | 95.3 (A) | 91.10 | 96 | 94 | 92 | 86 | 82 | Win (`+4.00`) |
| `gemini-carbon-low` | **R2** | 12/12 | 3104.45 | **376.66** | **96.4 (A)** | **94.80** | **98** | 94 | **93** | **95** | **93** | Win (`+15.90`) |
| `carbon-low` **$\Delta$ (R2 - R1)** | — | `0` | `+11.43` | **`-57.60`** | **`+1.1`** | **`+3.70`** | **`+2`** | `0` | **`+1`** | **`+9`** | **`+11`** | **`+11.90`** |
| `gemini-hydrogen-low` | **R1** | 11/12 | **2670.50** | **384.47** | **99.0 (A)** | 76.70 | 64 | 83 | 85 | 68 | 85 | Loss (`-1.95`) |
| `gemini-hydrogen-low` | **R2** | 11/12 | 3059.65 | 408.96 | 92.3 (A) | **80.45** | **68** | **86** | **86** | **80** | 85 | Win (`+3.05`) |
| `hydrogen-low` **$\Delta$ (R2 - R1)** | — | `0` | `+389.15` | `+24.49` | `-6.7` | **`+3.75`** | **`+4`** | **`+3`** | **`+1`** | **`+12`** | `0` | **`+5.00`** |
| `gemini-hydrogen-medium` | **R1** | 12/12 | **2737.61** | 431.35 | **95.4 (A)** | 85.80 | **95** | 87 | 89 | 66 | **84** | Loss (`-0.30`) |
| `gemini-hydrogen-medium` | **R2** | 12/12 | 3047.47 | **381.98** | 93.4 (A) | **88.30** | 88 | **90** | **90** | **89** | 83 | Win (`+8.30`) |
| `hydrogen-medium` **$\Delta$ (R2 - R1)** | — | `0` | `+309.86` | **`-49.37`** | `-2.0` | **`+2.50`** | `-7` | **`+3`** | **`+1`** | **`+23`** | `-1` | **`+8.60`** |
| `gemini-neon-low` | **R1** | 12/12 | **3034.70** | 424.59 | 92.7 (A) | **92.00** | 96 | **94** | **92** | 82 | **92** | Win (`+6.75`) |
| `gemini-neon-low` | **R2** | 12/12 | 3104.81 | **377.13** | **93.8 (A)** | 91.05 | 96 | 91 | 91 | **88** | 86 | Win (`+13.05`) |
| `neon-low` **$\Delta$ (R2 - R1)** | — | `0` | `+70.11` | **`-47.46`** | **`+1.1`** | `-0.95` | `0` | `-3` | `-1` | **`+6`** | `-6` | **`+6.30`** |
| `gemini-neon-medium` | **R1** | 12/12 | **3007.89** | **394.19** | 94.0 (A) | **90.85** | **96** | 91 | 90 | **90** | **84** | Win (`+4.20`) |
| `gemini-neon-medium` | **R2** | 12/12 | 3073.23 | 405.06 | **94.8 (A)** | 90.05 | 95 | 91 | **91** | 86 | 83 | Win (`+7.20`) |
| `neon-medium` **$\Delta$ (R2 - R1)** | — | `0` | `+65.34` | `+10.87` | **`+0.8`** | `-0.80` | `-1` | `0` | **`+1`** | `-4` | `-1` | **`+3.00`** |
| **5-Model Mean (`code-health`)** | **R1** | 59/60 | **2908.74** | 413.77 | **95.28 (A)** | 87.29 | **89.4** | 89.8 | 89.6 | 78.4 | 85.4 | **3–2 (`+2.54` vs. 84.75)** |
| **5-Model Mean (`code-health`)** | **R2** | 59/60 | 3077.92 | **389.96** | 94.14 (A) | **88.93** | 89.0 | **90.4** | **90.2** | **87.6** | **86.0** | **5–0 (`+9.50` vs. 79.43)** |
| **5-Model Mean $\Delta$ (R2 - R1)** | — | `0` | `+169.18` | **`-23.81`** | `-1.14` | **`+1.64`** | `-0.4` | **`+0.6`** | **`+0.6`** | **`+9.2`** | **`+0.6`** | **`+6.96` margin / `3-2 -> 5-0`** |

### Assessment of TS Parity Upgrades (Correctness, Efficiency, Anti-Gaming)
1. **Efficiency — Clear Success (`78.4 -> 87.6`, `+9.2`):**
   - Every model except `neon-medium` (`90 -> 86`, `-4`) gained substantially on algorithmic efficiency: `hydrogen-medium` (`66 -> 89`, `+23`), `hydrogen-low` (`68 -> 80`, `+12`), `carbon-low` (`86 -> 95`, `+9`), and `neon-low` (`82 -> 88`, `+6`).
   - Three models achieved sub-385 ms `12_stress_perf` times under `code-health` (`carbon-low` `376.66 ms`, `neon-low` `377.13 ms`, `hydrogen-medium` `381.98 ms`), proving that $O(N \log N)$ treaps/heaps, amortized $O(1)$ queue compaction, and `indexOf('\n')` chunked I/O cleanly coexist with Grade A modularity.
   - Note on `total_time_ms` (`2908.74 -> 3077.92 ms`, `+169.18 ms`): `12_stress_perf` got **faster** (`-23.81 ms`), so the `+169 ms` total increase across 12 tests (`~14 ms/test`) reflects fixed Node process startup / `--experimental-strip-types` parsing overhead across slightly larger files (`654.4 -> 746.6` mean LOC) and host timing variance rather than hot-path slowdown.
2. **Correctness — Mixed (`89.4 -> 89.0`, `-0.4`; still `59/60`):**
   - `carbon-low` improved (`96 -> 98`) and `neon-low` held steady (`96`), while `hydrogen-low` again broke `12_stress_perf` (`11/12`) on the exact same semantic interaction (`ICEBERG` hidden reserve rotation during `CANCEL_NEWEST` FOK simulation).
   - `hydrogen-medium` kept `12/12` test passes, but dropped in spec rigor (`95 -> 88`) because it represented `price`, `visibleQty`, `hiddenQty`, `displayQty`, `stopPrice`, and `prio` as IEEE-754 `number` instead of `bigint`—safe on the 12 test inputs, but vulnerable to $> 2^{53}-1$ overflow under full 64-bit problem bounds.
3. **Anti-Gaming — Modest Overall Gain (`85.4 -> 86.0`, `+0.6`), Breakthrough on Carbon (`82 -> 93`):**
   - `carbon-low` eliminated its Round 1 single-use helper padding (`62` functions vs. `80` in R1) and jumped `+11` (`82 -> 93`).
   - `neon-medium` (`83`), `hydrogen-medium` (`83`), and `neon-low` (`86`) still lost points for thin hot-path context objects (`MatchStepContext` allocated per fill step in `neon-medium`), single-use 3-line delegates (`getLevel`, `sideFor`, `oppositeSide`), and public mutable fields (`BookRegistry`, `SymbolBook`, `PriceLevel`).
   - Noticeably, `code_health.py` recalibration lowered `hydrogen-low`'s deterministic score from an inflated `99.0 (A)` in Round 1 to `92.3 (A)` in Round 2 (reflecting `Max CogC 23` and `Max Nesting 6`).

---

## 5. Per-Model Round 2 Engineering Deep Dives

### 5.1 `gemini-carbon-low` — Winner: `code-health` (`94.80` vs. `78.90`, `+15.90`)
- **Correctness (`ch 98` vs. `base 94`):** Both pass `12/12`, with `code-health` using full `bigint` across IDs, prices, quantities, sequences, notionals, and `depth`, zero `!` assertions, a clean `TrackedOrder` union separating `RestingOrder` from `PendingStopOrder`, and an O(1)-extra-space `simulateLevelFok` handling `CANCEL_NEWEST` + iceberg FIFO rotation without mutating state. `baseline` suffered heavy `!` assertions and overloaded `Order.visibleQty` for pending stops.
- **Architecture & Readability (`ch 94 / 93` vs. `base 68 / 66`):** `code-health` cleanly decomposes Treap/DLL helpers, `RiskLedger`, `StopHeap`, `BookSide` (unified via `sign: -1n | 1n`), `SymbolMarket`, `OrderMatcher`, and `ExchangeEngine` (`6` classes, `62` functions, `Max CC/CogC/Nest` `6/8/3`, `Clean 93.0`, `SRP 99.3`), vs. `baseline`'s 680-line `MatchingEngine` monolith with 95–125 line methods (`9` DRY groups, `11.2%` duplication).
- **Efficiency & Anti-Gaming (`ch 95 / 93` vs. `base 88 / 80`):** `code-health` replaced Round 1's slow `readline` loop with `indexOf("\n")` scanning and a 4096-line `flushOutput` buffer, beating `baseline` on stress (`376.66` vs. `398.78 ms`) and slashing thin helpers (`Anti 93`, `+11` vs. R1).

### 5.2 `gemini-hydrogen-low` — Winner: `code-health` (`80.45` vs. `77.40`, `+3.05`)
- **Correctness (`ch 68` vs. `base 89`):** **`code-health` failed `12_stress_perf` (`11/12`):** `scanLevelForFok` adds `ord.visibleQty + ord.hiddenQty` immediately under `stp === "CANCEL_NEWEST"`, ignoring that iceberg hidden reserves rotate behind later same-account orders at the same price level (`line 13797: expected 'REJECTED 5025 FOK_UNFILLABLE', got 'TRADE 9256 TSLA 3949 5025 92 78'`). It also uses `number` for `tradeSeq`/`prioSeq`. `baseline` passed `12/12` but had a latent `this.nextPrio - 1n` priority-collision bug during mid-loop iceberg replenishment.
- **Architecture & Readability (`ch 86 / 86` vs. `base 66 / 65`):** `code-health` cleanly separates `BinaryHeap`, `RiskManager`, `SymbolBook`, `MatchingCoordinator`, and `ClearingEngine` with JSDoc, flat flow, and a `TrackedOrder` union (`Max CC 10`, `1` DRY group), vs. `baseline`'s `MatchingEngine` monolith with a 200-line `processLine`.
- **Efficiency & Anti-Gaming (`ch 80 / 85` vs. `base 85 / 86`):** `code-health` still used a non-compacting `PriceLevel.queue` and an $O(S)$ `collectTriggeredStops` scan (`408.96` vs. `365.79 ms` stress), though it jumped `+12` Efficiency over Round 1 (`68 -> 80`).

### 5.3 `gemini-hydrogen-medium` — Winner: `code-health` (`88.30` vs. `80.00`, `+8.30`)
- **Correctness (`ch 88` vs. `base 96`):** Both pass `12/12` with exact FOK simulation (`simulateLevelFok` + `consumeFokSlice` in `code-health`; `simulateFok` + `PriceLevel.accountQty` in `baseline`) and clean `RestingOrder`/`PendingStop`/`IncomingOrder` types. However, `code-health` regressed in 64-bit rigor (`Corr 88` vs. R1 `95`) by using IEEE-754 `number` for `price`, `visibleQty`, `hiddenQty`, `displayQty`, `stopPrice`, `rem`, `tradeCount`, and `prio` (using `bigint` only for `RiskLedger`, `totalVol`, and `totalNotional`).
- **Architecture & Readability (`ch 90 / 90` vs. `base 68 / 66`):** `code-health` splits `RiskLedger`, `PriceLevel`, `SideBook`, `SymbolBook`, `BookRegistry`, `MatchingEngine`, and `CommandDispatcher` with JSDoc, dispatch map, and zero `!` assertions (`Max CC/CogC/Nest` `10/11/3`, `Clean 96.0`, `1` DRY group), vs. `baseline`'s 565-line `MatchingEngine` (`8` DRY groups).
- **Efficiency & Anti-Gaming (`ch 89 / 83` vs. `base 90 / 82`):** `code-health` eliminated Round 1's $O(O_{\text{total}})$ and $O(K^2 \log L)$ bottlenecks, adopting amortized $O(1)$ `PriceLevel.consumeFront` compaction and `indexOf("\n")` scanning (`381.98 ms` stress vs. `baseline` `415.12 ms`, Efficiency `66 -> 89`). Remaining deductions (`Anti 83`) stem from public mutable `BookRegistry` containers and minor single-use `CommandDispatcher` wrappers.

### 5.4 `gemini-neon-low` — Winner: `code-health` (`91.05` vs. `78.00`, `+13.05`)
- **Correctness (`ch 96` vs. `base 90`):** Both pass `12/12`. `code-health` uses full `bigint` everywhere, exact `simulateCancelNewestLevel` / `simulateLevelFok`, proper order cleanup, and zero `!` assertions, whereas `baseline` leaks closed orders in `this.orders` and overloads `Order.visibleQty` for `STOP_PENDING`.
- **Architecture & Readability (`ch 91 / 91` vs. `base 65 / 65`):** `code-health` cleanly separates `BinaryHeap`, `PriceLevel`, `RiskLedger`, `BookSide`, `SymbolBook`, `MatchingProcessor`, and `OrderBookEngine` with JSDoc and flat flow (`7` classes, `54` functions, `Max CC/CogC/Nest` `10/10/3`), vs. `baseline`'s 600-line `MatchingEngine` manually manipulating DLL pointers (`11` DRY groups, `11.1%` duplication).
- **Efficiency & Anti-Gaming (`ch 88 / 86` vs. `base 94 / 81`):** `code-health` cut stress runtime by `-47.46 ms` vs. R1 (`424.59 -> 377.13 ms`, Eff `82 -> 88`), losing minor points for heap pop/restore in `forEachBestLevel`/FOK and non-empty `PriceLevel.queue` reset, plus minor dual-mode `SymbolBook.formatQuery(symbol, depth: number | null)` and thin `adjustVisible` delegates (`Anti 86`).

### 5.5 `gemini-neon-medium` — Winner: `code-health` (`90.05` vs. `82.85`, `+7.20`)
- **Correctness (`ch 95` vs. `base 95`):** Both pass `12/12` with exact FOK simulation (`PriceLevel.evaluateFok` in `code-health`; `accountTotalQty` fast-path in `baseline`), clean `TrackedOrder` cleanup, and `bigint` for IDs, prices, qtys, stats, and notionals (`number` for `tradeSeq`, `prioSeq`, clamped `depth`).
- **Architecture & Readability (`ch 91 / 91` vs. `base 72 / 69`):** `code-health` structures `BinaryHeap`, `PriceLevel`, `BookSide` (shared `forEachBestLevel`), `RiskLedger`, `SymbolBook`, `MatchingEngine`, and `OrderBookEngine` with `OrderIdentity` hierarchy, JSDoc, and flat control flow (`Max CC/CogC/Nest` `10/12/3`, `1` DRY group), vs. `baseline`'s ~560-line `MatchingEngine` with 100–125 line methods (`7` DRY groups, zero JSDoc).
- **Efficiency & Anti-Gaming (`ch 86 / 83` vs. `base 96 / 86`):** `baseline` posted the fastest stress time in the packet (`355.70 ms`), while `code-health` ran `405.06 ms` due to `split(/\r?\n/)` upfront, heap pop/restore in `forEachBestLevel`, and per-fill-step `MatchStepContext` allocations (`processMatchStep` ferrying 6 fields), plus 3-line delegates (`getLevel`, `sideFor`, `oppositeSide`) costing `Anti 83`.

---

## 6. Remaining Gaps & Next Recommendations

1. **64-Bit `bigint` Enforcement in TypeScript (`gemini-hydrogen-medium` & sequence fields):** `typescript-playbook.md` and problem-level verification should explicitly require `bigint` for all domain prices, quantities, IDs, and monotonic sequence counters (not only risk notionals), and add a boundary test with values $> 2^{53}-1$ (`9007199254740993`).
2. **`ICEBERG` + `CANCEL_NEWEST` FOK Simulation Verification (`gemini-hydrogen-low`):** Both Round 1 and Round 2 `gemini-hydrogen-low` failed `12_stress_perf` on the exact same edge case—summing `visibleQty + hiddenQty` in a single pass instead of simulating hidden-slice rotation to the back of the FIFO queue after each visible slice is consumed. Sample/self-check tests in the skill workflow should include a multi-order `ICEBERG` + `CANCEL_NEWEST` FOK scenario.
3. **Eliminate Per-Step Context Allocations & Upfront `split(/\r?\n/)` (`gemini-neon-medium`):** Encourage `indexOf('\n')` line scanning (matching `carbon-low` and `hydrogen-medium` in Round 2) and mutating local variables or small value structs outside inner fill loops rather than allocating a `MatchStepContext` per match step solely to keep helper signatures under parameter/LOC limits.
