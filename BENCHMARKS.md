# tdfa-jvm — Benchmarks

All numbers below are from committed artifacts in `benchmarks/` unless noted.
Environment: JDK 26.0.2, macOS arm64 (Apple M-series; single-user laptop —
machine drifts ±30 % between runs; every claim here is min-of-N or JMH
single-shot, and the important comparisons are engine-vs-engine in the same
run). Every table with a re2j column was re-run whole on 2026-11-27, on
re2j 1.9 and the engine of that date (§7's streaming table has no re2j column
and keeps its 2026-11-06 run). The re-run moved this library's own ratios on
the rebar corpus — the note under §3 says how much, and why it is not the
machine.

Lane note: the 2026-11-27 re-run captured every table on the current default
lane — the JUR-parity reading the root facade has compiled to since the
flip (the artifacts it replaced were pre-flip, in the RE2-lane default that
the `tdfa-re2j` surface now spells). Since 2026-11-06 the landing gate
additionally carries two codepoint-lane rows compiled through the
`:re2j` surface (`re2jFindAllWide`, `re2jScanWideNoMatch` — review item
C46), so ORIGIN_SIM and the codepoint trigger/raw scans are gated on
every PR.

Measurement-context note: tables captured before the 2026-08 module
restructure (the sub-10 ns anchored-match era) are preserved in this file's
git history. Absolute ns values are not comparable across that boundary —
third-party engines drift with the machine too; the engine-vs-engine ratios
within one run are the durable claims.

Reproduce:

```bash
# ParameterizedShortInputBench: the jmh jar the task builds, run direct and warm —
#   java -jar benchmarks/micro/build/libs/*-jmh.jar ParameterizedShortInputBench -wi 5 -i 5
./gradlew :benchmarks:micro:jmh -PjmhInclude='ShortFindBench'                 # short-input search
./gradlew :benchmarks:micro:jmh -PjmhInclude='StreamingBench'                 # streaming vs String surface
./scripts/bench-rebar.sh fast|accurate                                          # rebar corpus
# LogExtractMacro / CompileLatencyMacro: classpath per scripts/bench-rebar.sh, then
#   java io.github.jemmix.tdfa.bench.LogExtractMacro
#   java io.github.jemmix.tdfa.bench.CompileLatencyMacro
./scripts/bench-regression.sh                                                   # landing gate vs baselines
```

JMH runs use the Gradle jmh task defaults (1 fork, 2 warmup + 2 measurement
iterations) — except §1. With ~1 s single-shot iterations (50 M ops each),
2 + 2 stops that suite before the ASM tier is JIT-compiled: a cell reads
~40 ns for three iterations and drops to its compiled level on the next, so
the task's score averages two states. The §1 artifact is the jmh jar run
direct with 5 warm-up + 5 measurement iterations; 21 of its 25 cells then
hold within ±5 %, and the exception that matters is discussed under §1.

## 1. Anchored short inputs — `ParameterizedShortInputBench` (JMH, ns/op)

Tight loop over `matches()`, per-single-match time via OperationsPerInvocation.
Artifact: `benchmarks/results-anchored-jmh.txt` (2026-11-27, JDK 26.0.2,
re2j 1.9; the jmh jar run direct with 5 warm-up + 5 measurement iterations,
for the reason given above the tables).

| Engine | `(a\|b)*c` | `(\w+)\s+(\w+)` | IPv4 | `abc` | `(a+)+b` ReDoS¹ |
|---|---:|---:|---:|---:|---:|
| tdfa-jvm ASM | **23.6** | **49.0** | **33.5** | **39.0** | **40.4** |
| tdfa-jvm VM | 73.6 | 123.9 | 137.2 | 39.4 | 175.1 |
| java.util.regex | 104.8 | 40.3 | 57.6 | 31.3 | 1,798.0 |
| re2j 1.9 | 219.1 | 427.8 | 356.2 | 81.1 | 835.4 |
| reggie | 275.0 | 17.2 | 11.2 | 0.04² | 4.9 |

¹ 20 × `a` + `c`. `java.util.regex` pays its quadratic backtracking here
(~1.8 µs — the number a fabricated self-race row once hid); we and re2j are
linear by construction.
² Reggie special-cases literal patterns to `String.indexOf` (SIMD). We do this
too when the whole pattern is one literal (disclosed in README) — but not
per-alternative branch; that is the single-algorithm tradeoff.

**vs re2j: ASM is 2.1–21× faster on every anchored shape (geomean 8.2×);
VM 2.1–4.8× (geomean 3.0×).** ASM's `(a|b)*c` cell is bimodal within one
fork — 13.6 ns in seven of ten iterations, ~38 ns in two — and the table
carries JMH's mean; on its 13.6 ns state the ratio there is 16×.

**vs java.util.regex: ahead on both tiers on the geomean — ASM 0.34× /
VM 0.91× jur — but not on most rows.** ASM wins `(a|b)*c`, IPv4 and the
ReDoS row and loses `(\w+)\s+(\w+)` (49 vs 40 ns) and the literal (39 vs
31 ns); VM wins two rows and loses three. The ReDoS row carries the
geomean: without it VM is 1.6× jur and ASM 0.67×.

**The 2026-11-27 re-run moved this library's cells too.** Against the
2026-10-01 artifact, VM is +40 % on `(\w+)\s+(\w+)` and +52 % on `abc`;
ASM is 2.5× slower on the ReDoS row (25 ns for two iterations, then 40 for
the other eight — a state change, not wobble) and 13–24 % faster on IPv4
and `(\w+)\s+(\w+)`. re2j's cells are 5–27 % lower and reggie's 4–12 %
lower — a faster machine this time. The SafeRE anchored suite shows the
same two tdfa moves since 2026-11-08 (§8).

## 2. Short-input search — `ShortFindBench` (JMH SingleShotTime, ns/op)

Unanchored `Matcher.find()` on 30–65-char inputs — the regime where lazy NFA
engines usually win and per-call overhead dominates. Artifact:
`benchmarks/results-shortfind-jmh.txt` (re-run 2026-11-27 on re2j 1.9;
single-shot cells wobble ±30 % run-to-run — within-run engine ratios are the
durable claims).

| shape | jur | re2j | reggie | VM | ASM |
|---|---:|---:|---:|---:|---:|
| literal find | 80.1 | 184.6 | 13.2 | 30.7 | **30.4** |
| `(?i)sherlock` | 32.7 | 288.2 | 11.5 | 65.2 | **34.6** |
| `\bword\b` | 197.7 | 480.7 | 41.0 | 77.7 | **75.6** |
| `\p{L}{2,}` (Cyrillic) | 29.5 | 283.1 | 79.8 | **64.7** | 65.5 |
| `[а-яА-ЯёЁ]{4,}` | 56.4 | 317.4 | 4.3 | 78.7 | **21.5** |
| `"[^"]{5,20}"` | 39.7 | 460.8 | 30.4 | 89.2 | **49.2** |
| IPv4 extract | 137.8 | 1,212.8 | 108.0 | 180.8 | **86.2** |
| `(a\|b)*c` find | 156.1 | 417.9 | 540.3 | 81.2 | **55.6** |
| email no-match | 363.5 | 1,573.2 | 255.0 | 1,077.8 | **924.6** |
| literal no-match | 38.3 | 35.7 | 11.4 | **25.8** | 26.0 |
| **geomean** | | | | 1.11× jur | **0.76× jur** |

Bold: this library's faster tier on the row. Geomean vs re2j: VM 0.25×,
ASM 0.17×.

**ASM beats `java.util.regex` on the geomean** (0.76×); the wide dispatch
index (2026-11-03, [`docs/wide-dispatch-index.md`](docs/wide-dispatch-index.md))
removed the unicode wide-class walk penalty — the `\p{L}{2,}` row's walk
term measured 3.7× faster per codepoint, and what remains on that row is
the short-input per-call floor (compare literal no-match, where our bare
floor already beats jur), not class scanning. The rows jur still wins on
per-call work: `(?i)` folding and dense-candidate no-match scans; on the
16 KB scan regimes the unicode wide-class rows sit at ~1.0–1.7× jur
after the sim→trigger live-set handoff collapsed the ladder's double
pass (2026-11-06, wide-dispatch-index addendum), and the shapes where
jur has no first-char shortcut stay wins by 2–3 orders of magnitude.

## 3. rebar corpus — `RebarBench` (110 scenarios, full haystacks, 5 engines)

Count-verified against `java.util.regex`; interleaved passes. Artifacts:
`benchmarks/results-rebar-fast.txt`, `benchmarks/results-rebar-accurate.txt`
(captured 2026-11-27, JDK 26.0.2, re2j 1.9).

- Scan geomean vs re2j (artifact SUMMARY lines): **VM 0.64×** (fast) /
  **0.63×** (accurate); ASM **0.77×** / **0.86×**.
- Scan geomean vs jur: **VM 0.95×** (fast) / **0.99×** (accurate); ASM
  1.15× / 1.34×.
- Per-row (accurate artifact; scan rows only — the one `[compile]`-tagged
  scenario is not a scan — where both engines printed a number, so
  count-divergent `*` cells are out; ties within ±5%): VM vs re2j
  **64 W / 11 T / 17 L** (92 rows); VM vs jur **36 W / 9 T / 64 L**
  (109 rows). Losses cluster in unicode wide classes.
- **dictionary is a 52× WIN vs jur** (319 vs 16,465 ms/MB — the Sep-2
  interning/hash-cons rounds), i1095-ascii is a win (7.65 vs 18.4 ms/MB),
  lexer-veryl narrowed 12× → 2.3×.
- Literal search `"Twain"` (16 MB): **~0.4 ns/char** — `String.indexOf`
  intrinsic path, re2j parity. The unicode-class rows the wide dispatch
  index serves (`\p{L}`-shaped scans: ASM 2,063 vs jur 146 ms/MB on
  pLbraced-nonbmp, a micro-row-dominated cell; post-index walks and scans
  ride one-load dispatch — see
  [`docs/wide-dispatch-index.md`](docs/wide-dispatch-index.md) for the
  16 KB-regime table) remain the evidence gap.

**The 2026-11-27 re-run moved this library's own ratios**: against re2j
from 0.47× to 0.63× (VM) and 0.69× to 0.86× (ASM), against jur from 0.76×
to 0.99× and 1.11× to 1.34×. It is neither the machine nor re2j 1.9. On the
82 scan rows numeric in both accurate artifacts, reggie — a third-party
engine pinned to one commit — holds its ratios to jur and to re2j within
7 %, and re2j 1.9 times jur as 1.8 did (the machine was ~35 % faster for
jur, re2j and reggie alike this time; for this library ~20 %). The corpus
is unchanged since 2026-08-18. What changed is this library's
match-time code — 168 commits touch it between the September artifact and
#206. Where it went is unattributed; the windows to bisect are next — the
answer is recorded one section down.

### Where the slowdown could have happened

`33524959` (2026-09-04, the last rebar artifact) … `41774d77` (#206,
2026-11-25) is the whole range. The dated artifacts split it in two:

- **The scan-corpus ratios** were last measured good on 2026-09-04, and
  the SafeRE scan rows have barely moved since 2026-11-08 (#173: ASM/jur
  1.79× then, 1.86× now) — so that drift most likely entered in
  `33524959..7c3d4730`, 142 commits. Among them: the literal-prefix scan
  (#23), the single-compile ladder (2026-09-13), the budget checks
  (#6–#8, #22), prefix needle v2 (#125), the TRIGGER rung merge (#137),
  the wide dispatch index (#147) and the sim→trigger handoff (#169).
- **The compile cost and the anchored `abc` / ReDoS cells** were still at
  their old values on 2026-11-07/08 — the QuickBench baseline was last
  written at #172, and SafeRE anchored `abc` read 27 ns at #173 — so that
  part entered in `400c77e3..41774d77`, 26 commits. The densest cluster
  is 2026-11-12..14: the dialect refactor that made the runner and the ASM
  tier read the terminator set as data (C3–C6), meaning resolution and the
  symbolic atoms moving out of the parser into a resolver (#186–#188), the
  assertion family (#189), and `usePattern` on the ASM tier (#190). After
  it: the compile-time fork rules (#195, #200, #202) and the grapheme
  family (#196, #197).

### Where it actually went (2026-12-06, closed)

Same-day, same-harness endpoint pairs (QuickBench's compile rows drift
with the environment — the same #172 commit read **+28 %** against its
own month-old baseline — so only fresh-vs-fresh pairs carry signal)
plus a per-stage probe over 20 K compiles attributed the reproducible
part: **the ENGINE stage, 136 → 215 µs (#172 → main)** — emission,
classload, verification of the generated engine class, which the
region/bounds delegates (#181–#197) had taken 1348 → 2044 bytes.
Landing: [`docs/generated-engine-base.md`](docs/generated-engine-base.md)
— the cold forwarding family moved to a shared `DelegateEngineBase`
superclass (delegate-mode classfiles 2044 → 368 bytes), plus #224's
word-gate constant-first reordering. ENGINE 215 → 50 µs, total ASM
compile 595 → 375 µs — under the #172 baseline. QuickBench cells vs
pre-fix main: compile.asm −11 %, compile.re2j −13 %, compile.vm −47 %;
the anchored short-input cell −58 %.

**The scan-corpus half, closed the same day** (the QuickBench scan rows
are prefix-strategy shapes and could not see it;
[`docs/scan-corpus-regression.md`](docs/scan-corpus-regression.md)):
a same-day rebar pair isolated the drift to the non-prefix scan ladder
— the words rows 2.5–5× — from two window-1 causes: the lane flip's
terminator set turning `positionFlags`' UNCONDITIONAL line computation
into a top self-time frame for word-gate-only patterns (fixed:
`needsLineFlags` now gates it off `posFlagDeps`, −14 % on the words
rows, `Terminators.isUnit` gone from the profile), and #97's search-DFA
memo deletion replacing one-load scan dispatch with the raw live-set
simulation (the dominant remaining ~2–3× on those rows — open in
TODO.md, a design decision, not a patch).

## 4. Log-pipeline extraction — `LogExtractMacro` (200 k logfmt lines)

`Matcher.find()` + group capture per line; cold = first 10 k calls, warm =
min-of-5 × 100 k lines. Artifact: `benchmarks/results-logextract-macro.txt`.

| query | jur | re2j | VM | ASM |
|---|---:|---:|---:|---:|
| `ip=(\d+\.\d+\.\d+\.\d+)` | 377.9 | 1,363.8 | 229.0 | **137.3** |
| `user_id=(\d+).*?status=(\d+)` | 247.3 | 4,803.2 | 490.9 | **209.4** |
| `path=(/[a-z0-9/]+)` | 202.8 | 1,865.7 | 302.1 | **170.3** |
| `[a-z]+@[a-z]+\.[a-z]{3}` (no-match) | **1,278.9** | 3,141.0 | 1,511.9 | 1,502.8 |

**Literal-prefix scan (2026-09-29):** the first three rows ride the new
`PREFIX` strategy — every match must start with the DFA's required literal
chain (`ip=`, `user_id=`, `path=/`, detected at compile), so `String.indexOf`
(the intrinsified vectorized scan) enumerates exactly the possible starts
and an exact walk confirms each hit. This closed the old 2–4× gap: ASM is
ahead of `java.util.regex` on every prefix row (0.36–0.85× jur); VM is
ahead on `ip=` (0.61×) and behind on the two longer prefixes (1.5–2.0×).
A failed-walk budget falls back to the origin-sim/trigger ladder on
dense-hit adversarial shapes. The no-match row (class-shaped, no literal
prefix) is unchanged — jur keeps its ~1.2× edge there. **VM ≈ ASM warm**
is no longer universal on this suite: the ASM extract leaf is 1.7–2.3×
faster than the interpreter's walk at prefix hits. No ASM cold penalty.

**Prefix needle v2 — fold-aware, `\b`-gated chains (2026-10-30):** chain
detection now runs THROUGH case-fold steps (the `(?i)i` group {I, i, İ..ı}
is one one-unit step; a class range likewise) and picks the longest
case-stable run inside the chain as the needle, at its fixed offset from
the match start — `(?i)ip=\d+` searches for `=` at offset 2, `(?i)ERROR:
code=` for `: ` at offset 5. Word-boundary gates no longer decline the
chain (on the start state's mask or on chain exits' required masks): the
candidate walk already evaluates them at the candidate position, so
`\berror\b` searches for `error` directly. Non-word gates (`^`, `\A`,
`$`-family) still belong to the restart ladder. QuickBench, 16 KB
haystacks, control-normalized, same machine before/after (the ops are
oracle-checked against `java.util.regex` in both runs):

| shape | before | after | |
|---|---:|---:|---|
| `(?i)ip=\d+` find, no match | 13,230 | 55 | ~240× |
| `\bxylophone\b` find, no match | 10,079 | 467 | ~22× |
| `\bsinging\b` findAll, dense | 16,921 | 2,402 | ~7× |

The fold row was the trigger-sim's live-set scan before (every char, every
state); it is one vectorized `indexOf` now. The dense `\b` row still pays a
gate-evaluating walk per hit — the budget fallback keeps it linear — but
indexOf replaces the per-find trigger scan. Chains that fold all the way
through (`(?i)kelvin`) still have no needle: every step varies, and a
single `indexOf` cannot enumerate 2^k variants.

## 5. Backend comparison — ASM vs VM, and when to pick which

Same strategy, different walk executor (conformance-tested). Per-shape
ASM/VM from §2:

| workload | ASM/VM time | why |
|---|---:|---|
| Cyrillic class walk (`lettersRu`) | **0.27×** | generated per-state switch dispatch vs table loads |
| `(a\|b)*c` find | **0.69×** | same |
| IPv4 capture extract | **0.48×** | register ops inlined as straight-line bytecode vs interpreted |
| bounded-span extract | **0.55×** | same |
| scan rows (literal / no-match) | 0.97–1.01× | strategy is shared; both delegate |

**0.27–0.69× on capture-dense walks; parity on scan-dominated rows where
both backends take the same delegate path.** The
costs: compile (§6), one classload per pattern (cold start), metaspace
proportional to live patterns (unloaded with the pattern — verified 10
k-pattern probe).

## 6. Compile latency — `CompileLatencyMacro` (µs/pattern)

Six-pattern mix (the `SafeReCompileBench` shapes plus QuickBench's compile
pattern), four engines. Artifact: `benchmarks/results-compile-latency.txt`
(2026-11-27). Cold is each pattern's first compile in a fresh JVM, one child
JVM per engine; warm is the fastest of five measured rounds × 500 compiles
after five warm-up rounds, rounds interleaved engine-round-robin.

| | tdfa VM | tdfa ASM | java.util.regex | re2j 1.9 |
|---|---:|---:|---:|---:|
| warm | 224 | 409 | 0.8 | 1.7 |
| cold, mean of the mix's first compiles | 10,530 | 12,492 | 263 | 1,457 |
| cold, the very first compile | 48,286 | 52,641 | 423 | 7,910 |

Eager determinization and, for ASM, emission and a classload per pattern:
130–510× the lazy engines warm, which compile these shapes in under 2 µs,
and 7–47× cold. **This library's warm cost is not a plateau** — the artifact
prints its rounds: from the first measured round (~2,500 compiles in) to the
twelfth (~8,000), VM goes 224 → 391 µs and ASM 409 → 966, while
`java.util.regex` and re2j settle toward 0.5 µs and 2 µs. (QuickBench's
compile rows, which the landing gate compares, are control-normalized
scores, not times: its log prints the raw ~300 µs.) Dictionary-scale
patterns cost more (see the rebar artifacts); this is the known price of
the linear-time guarantee, tracked in TODO.md.

## 7. Streaming input — `StreamingBench` (JMH SingleShotTime, ns per full 2 M-char scan)

Streaming vs the materialized String surface over the same data, same
engine ([design](../docs/streaming-input.md); artifact
`benchmarks/results-streaming-jmh.txt`, 2026-11-06). The streaming pitch
is the memory shape — the window stays at the retention floor while the
String surface materializes the whole stream — so read the rows as the
price of that trade:

| shape | String ASM | stream ASM/VM¹ | utf8 pipeline | stream/String |
|---|---:|---:|---:|---:|
| literal needle | 50 µs | 407–419 µs | 480–496 µs | ~8× |
| `ip=(…)` capture extract | 103–107 µs | 421–472 µs | 489–554 µs | ~4× |
| no-match scan | 1.58–1.74 ms | 1.72–1.95 ms | 1.77–1.95 ms | **~1.1×** |
| live tail (`BEGIN.*THEEND`, never resolving) | 185 µs | 1.59–1.63 ms | 1.67–1.74 ms | 2.2×² |

¹ Streaming is served by the one driver in `TdfaRunner` (generated
classes delegate — the `matchWhole` move), so ASM and VM stream at the
same speed by construction; the bench shows it (≤3 % apart on every
row).
² vs ASM's String surface; vs VM's (715 µs) it is ~2.2× too.

**Reading:** no-match scans — the pure walk/simulation regime — stream
at parity (the walk is carried, not re-run). Needle and prefix-chain
extraction pay ~4–8×: the String surface rides the intrinsified
`String.indexOf` (SIMD) and the literal-prefix scan, which the windowed
scan cannot reuse (the documented no-PREFIX-rung gap in the design
record); the utf8 pipeline adds ~15 % of decode on top. The live tail
is the honest worst case: the undecided walk pins the retention floor
at its start, so the window grows to the stream — bounded by
`tdfa.budget.stream.window`, tripping loudly past it.

## 8. SafeRE head-to-head — `SafeRe*Bench` (5 engines, same-run ratios)

SafeRE 1.1.0 (`org.safere:safere` — RE2-lineage linear-time, the closest
living relative) vs this library, jur, re2j: anchored/short-input find,
64 KB scans (counting and group-reading find-alls), compile. Artifact:
`benchmarks/results-safere-headtohead-jmh.txt` (2026-11-27); design,
strategy attribution (SafeRE's own diagnostics) and the borrowability
analysis mapped to the dispatch-engine W1–W5 table:
[`docs/safere-comparison.md`](docs/safere-comparison.md).

| regime (geomean) | tdfa ASM | tdfa VM | SafeRE | jur | re2j |
|---|---:|---:|---:|---:|---:|
| anchored short matches (ns/op) | **35.0** | 102.6 | 39.3 | 112.5 | 298.7 |
| short-input find (ns/op) | **59.8** | 88.2 | 75.5 | 75.1 | 338.7 |
| 64 KB scans (µs/pass) | 333.7 | 355.1 | **79.5** | 179.8 | 722.0 |
| compile (µs/pattern) | 2 114–3 537 | 1 467–1 795 | **271–482** | 12–33 | 42–73 |

**Reading:** the compiled automaton wins per-call work (0.89× SafeRE
anchored, 0.79× on short find — SafeRE has no codegen; its ONE_PASS
interpreter pays engine selection per call); SafeRE's compile-time
prefilter layer wins whole-haystack rejection (required-char class skip
on email no-match: 3.0 vs 1 496 µs per 64 KB; folded-literal `(?i)` scan:
16.7×); tdfa keeps literal-family extraction (`\d{2}/\d{2}/\d{4}`
find-all 0.62×, 0.55× with group reads). Group reads narrow SafeRE's find-all
lead (deferred captures 1.44–1.91× vs inline tags 1.14–1.25×). SafeRE's
Vector API kernels are UTF-8-byte-lane devices — zero measured effect on
any String cell.

## Historical

Tables from earlier eras (2026-08-15 pre-restructure headline with sub-10 ns
anchored rows; the pre-scan-acceleration era) are in this file's git history.
Notable arcs: long-input scan 793 → **0.2–16 ns/char** (literal /
wide-class); VM-vs-ASM "4.1×" on scans → **parity** (shared strategy); the
2026-08-era dictionary 23× loss → **64× win** (Sep-2026 interning rounds).
