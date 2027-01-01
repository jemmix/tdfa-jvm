# tdfa-jvm

A regex engine for the JVM that compiles every accepted pattern to a tagged
deterministic finite automaton, then to JVM bytecode. **No backtracking — ever.**

An implementation of Borsotti–Trofimovich 2022, [*A closer look at TDFA*](https://arxiv.org/abs/2206.01398)
([TeX source](https://github.com/skvadrik/re2c/tree/master/doc/papers/2022_a_closer_look_at_tdfa)).
Apache 2.0.

## Why

- **Linear time by construction.** There is no backtracking engine in this
  library, so pathological patterns cannot burn match-time budget. Current
  JDKs have tamed many `java.util.regex` blowups; the guarantee here is
  structural, not empirical.
- **Fast.** Expect **2–6× faster than [re2j](https://github.com/google/re2j)**
  on short-input search and **3–8× on anchored matches** — with identical
  results in the RE2 lane (see drop-in below). Against `java.util.regex`:
  ASM ahead on both (anchored geomean 0.34×, search 0.76×), VM ahead on
  anchored (0.91×) and level on search (1.11×); **ASM is ahead on
  literal-prefixed log queries** (`ip=…` shapes
  ride the JIT's vectorized `String.indexOf` on the required literal
  prefix). Full tables and known gaps: [`BENCHMARKS.md`](BENCHMARKS.md).
- **Drop-in, per lineage.** re2j-shaped `Pattern`/`Matcher` API, both
  leftmost-first (default) and leftmost-longest (`LONGEST_MATCH`) — one
  surface per reading. The root facade (`io.github.jemmix.tdfa.Pattern`)
  is the `java.util.regex` interpretation: bare `CASE_INSENSITIVE` folds
  ASCII only, the full `java.util.regex` line-terminator set, UTF-16 unit
  boundaries, `(?m)^` never matching a trailing empty line, `$` matching
  before a final line terminator, the `java.util.regex`
  zero-width-iteration group protocol, and `(?U)` as scoped Unicode-case.
  The RE2-lineage reading of every one of those axes ships as its own
  module — `tdfa-re2j` (`io.github.jemmix.tdfa.re2j.Pattern`) — with the
  lane baked in: no preset OR, no per-axis ceremony, un-gettable-wrong.
  Per-axis mixed probes remain available through
  `CompileOptions.semantics` — each behavioral axis picked
  individually where neither canned lane fits.

The trade: compilation is eager and slower — ~0.2 ms (VM) / ~0.4 ms (ASM) per
pattern once warm, 10–50 ms for a fresh JVM's first compiles, vs under 2 µs
for `java.util.regex`. The payoff is bytecode-fast linear-time matching. Patterns this engine will not answer fail
compilation with a clean `UnsupportedPatternException` ("other libraries may
support this but we don't") instead of exhausting time and memory or silently
returning a different answer than the JDK. Two families land there: patterns
whose TDFA would be too large (`PatternTooLargeException`, "pattern too
large" — raised where the budget trips) and the construct refusals — today
the quantified `\X` compositions (`\X+\X\X`-shaped), whose truncated-exit
race needs unbounded lookahead the flat-DFA design does not build
(`java.util.regex` runs them; we refuse rather than diverge). Both are
distinct from the parser's `PatternSyntaxException` for malformed syntax.
The budget limits are three `-D` properties
(`tdfa.budget.compile.memory`, `tdfa.budget.compile.compute`,
`tdfa.budget.runtime.memory`) — raise them if you legitimately need bigger.
One rejection family has an API escape hatch: by default one artifact serves
`find()` **and** whole-input `matches()` (a side table of un-pruned
continuations recorded during determinization), and a pattern whose whole
divergence blows that side's budget fails the whole compile. If you only ever
`find()`, say so — `Pattern.compileFind(...)` (or the `FIND_ONLY` flag) skips
the whole machinery entirely, accepts exactly what a find-only consumer can
run, and throws `UnsupportedOperationException` from whole-input methods.

Unicode wide-class scans (`\p{L}`, unicode-`\w` shapes) ride the **wide
dispatch index** — an eager, immutable two-level `(state, codepoint)` map
that gives ~700-range classes one-load dispatch on every walk and scan
path, past the Latin-1 tables. That closed the old 2–4× `java.util.regex`
gap (walk rows ~1.2× jur; scan rows ~1.0–1.7× after the sim→trigger
live-set handoff collapsed the ladder's double pass — see
[`docs/wide-dispatch-index.md`](docs/wide-dispatch-index.md)) and
outperformed the deleted search-DFA memo's regime without restoring any
lazily built cache. Literal-prefixed search of medium inputs (the `ip=`
-shaped log queries that used to lose ~2–4×) rides `String.indexOf` over
the required literal prefix and beats `java.util.regex` on both backends —
including case-insensitive shapes (the needle is the chain's case-stable
run, at a fixed offset past the fold steps) and `\b`-anchored ones (the
candidate walk evaluates the gate).

**Multi-valued tags** (BT22 §3.1): an opt-in flag (`MULTI_VALUED_TAGS`)
where a group under repetition keeps every iteration's offsets
(`matcher(...).groupSpans(g)`) — the one capability `java.util.regex` and
re2j cannot match. Single-value results stay bit-identical. An obscure
corner, kept deliberately: reasoning, usage examples and costs in
[`docs/multi-valued-tags.md`](docs/multi-valued-tags.md).

**Streaming input**: `pattern.streamingMatcher(source)` matches over
chunked input — an `InputStream`, a `Reader`, a `ByteBuffer` feed —
without materializing the whole stream as a String. Pull chunks, read
confirmed matches as absolute offsets (capture groups correct across
chunk boundaries, reported the moment they are decidable); the retained
window stays at the search's retention floor (needle-length for literal
searches) under a loud budget (`-Dtdfa.budget.stream.window`). Both
engines serve it through the one driver; design and honest costs in
[`docs/streaming-input.md`](docs/streaming-input.md) and
[`BENCHMARKS.md`](BENCHMARKS.md) §7 (no-match scans at parity with the
String surface; needle shapes pay the un-intrinsified scan).

## Headline numbers

JMH, JDK 26, short inputs, ns/op — lower is better
([artifact](BENCHMARKS.md), 2026-11-27, re2j 1.9):

| Engine | `(a\|b)*c` | `(\w+)\s+(\w+)` | IPv4 | `abc` | `(a+)+b` ReDoS¹ |
|---|---:|---:|---:|---:|---:|
| tdfa-jvm ASM | **23.6** | **49.0** | **33.5** | **39.0** | **40.4** |
| tdfa-jvm VM | 73.6 | 123.9 | 137.2 | 39.4 | 175.1 |
| java.util.regex | 104.8 | 40.3 | 57.6 | 31.3 | 1,798.0 |
| re2j 1.9 | 219.1 | 427.8 | 356.2 | 81.1 | 835.4 |

¹ 20 × `a` + `c` — `java.util.regex` pays its quadratic backtracking (~1.8 µs);
every engine here that is linear by construction is µs-free.

On unanchored search (the harder regime for DFA engines): geomean **0.76×**
`java.util.regex` and **0.17×** re2j on short-input `find()` (ASM; VM 1.11× /
0.25× — 2026-11-27 artifact); **0.63–0.64×** re2j (VM) / **0.77–0.86×** (ASM)
across the 110-scenario rebar corpus; ~1.2–2.8× faster than
`java.util.regex` on the literal-prefixed log-extraction rows (re2j is 4–19×
slower there). Reproduce per [`BENCHMARKS.md`](BENCHMARKS.md).

## Quick start

```java
import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.engine.Matcher;

Pattern p = Pattern.compile("(\\w+)@(\\w+)");
Matcher m = p.matcher("hello user@host bye");
while (m.find())
    System.out.println(m.group(1) + " @ " + m.group(2));
```

Modules: `tdfa` (facade, the jur-parity API above) · `tdfa-re2j` (the
re2j-parity surface) · `tdfa-asm` (default backend: per-pattern JVM
bytecode) · `tdfa-core` (interpreter-only, zero dependencies, Java 8
floor). Prefer zero code generation? Run with `-Dtdfa.engine=VM`.

## Supported syntax

PCRE-ish subset: literals, classes (`[a-z]`, `\d \w \s`, `[:alpha:]`,
`\p{L}`), `.`, quantifiers (`* + ? {n,m}`, greedy + lazy), alternation,
groups (capturing, non-capturing, named), anchors, multiline, Unicode-aware
word boundaries, inline flags (including the scoped `(?d)` unix-terminator
switch). The jur facade additionally spells
java.util.regex's own escapes (`\v`/`\h` whitespace classes, `\e`, `\R`,
`\G` (the previous-match-end anchor), `\X` (one extended grapheme
cluster, UAX #29), `\b{g}` (the grapheme-cluster boundary),
`\cX`, `\N{...}`, `\Z`) and its `UNIX_LINES`/`UNICODE_CASE`/`LITERAL`/
`COMMENTS`/`CANON_EQ` compile flags — and its matcher carries the region/bounds family
(`region`, `useTransparentBounds`/`useAnchoringBounds`, `hitEnd`/
`requireEnd`, `toMatchResult`, function replace) with JDK-exact semantics
([docs/jur-api-parity.md](docs/jur-api-parity.md)).

Backtracking-dependent features — backreferences, lookaround — are
rejected at compile time. We never silently fall back to a slower
engine. Possessive quantifiers (`a++`, `a*+`, `a?+`, `a{n,m}+`) and
atomic groups (`(?>…)`) are supported on the jur facade: they never
give back, but need no backtracking to serve — the fork rule resolves
at compile time
([docs/possessive-quantifiers.md](docs/possessive-quantifiers.md),
[docs/atomic-groups.md](docs/atomic-groups.md)).

## How it's tested

- **5.7 M** differential cases from RE2's exhaustive test suite: 0 failures
  (pinned in the re2j lane — the `tdfa-re2j` surface — since the
  JUR-default flip; the evidence re-base is the open
  both-lane soak TODO item).
- **~300 M** differential fuzz cases vs re2j (overnight soaks): 0 divergences
  (same lane note; against the retired patched fork through 2026-11-22),
  re-based on the pristine upstream snapshot — the oracle since 2026-11-23 —
  by a **73.3 M**-case overnight soak (2026-11-25): 0 divergences, nothing
  classified away
  ([record](vendor/re2j-oracle/README.md#re-base-soak)). Failures shrink:
  `fuzz.one` replays delta-debug a finding down to a minimal same-kind repro
  (pattern + input), and `-Pfuzz.shrink=1` pre-shrinks every recorded soak
  failure.
- Overnight-soak budget rejections — the documented non-divergence class
  (clean `PatternTooLargeException`s under the soak's scoped 8 M-tick
  compile budget): 0.021% of re2j-lane cases (2026-11-25, the
  pristine-oracle re-base soak: 15 328 cases over 1 916 patterns) and
  0.023% (2026-10-16); the 2026-10-24 jur leg ran **0.069%**
  (≈116.2 k/168.9 M, ×13 vs 0.005% on its 2026-10-16 run) — suspected #83
  `BOUNDED_ZWE` ε-subgraph compile-state growth on deep-nesting shapes.
  Raised-knob replay verified the class: 13 sampled records compiled under
  raised `tdfa.budget.*` knobs and answered byte-identical to
  `java.util.regex`; 3 expanded past any raised cap (genuinely too large) —
  0 mismatches in the sample, and the re-base soak's first three records
  split the same way (two accept, one too large). The one separately
  flagged F5-seed raised-knob divergence was investigated and explained:
  a draft-harness budget-knob leak, not an engine divergence (the seed's
  pattern cannot match its input; on main its artifact is unreachable at
  any budget).
- re2j-parity suites — each translatable case ALSO pinned against the live
  `java.util.regex` oracle on the jur facade (the default lane) — Glenn
  Fowler's testregex corpus, OpenJDK's `java.util.regex` regression corpus,
  and a layered oracle (re2j / reference Pike VM / VM / ASM) that pins any
  divergence to a single layer.
- **The OpenJDK's own regex test classes, against the jur facade**
  (`:tests:parity:jdk-suite`, first run 2027-01-01): at the wiring, of
  931 test cases **890 passed and 41 failed** — 11 engine bugs, 16 API
  gaps, 11 by-design refusals, 1 JDK bug the test pins — and **266 of the
  regression corpus's 866 cases diverged** on this lane, 132 of them
  silently wrong (nested character classes; fixed the same day). Every
  failure is pinned in an exact ledger
  (`known-gaps.txt`): the gates run everything else and refuse any skip,
  and the ledger fails when a pin is fixed, regresses, or stops matching
  ([triage](docs/jdk-suite-triage.md)).
- API-compat, member by member — reflection checks against the LIVE JDK
  classes (jur facade, matcher and MatchResult snapshot) and the re2j
  oracle's own classes (re2j facade), beside the jur matcher family's
  behavioral battery (region/bounds, hitEnd/requireEnd, escapes, flags)
  compared cell-for-cell with `java.util.regex` on both engine tiers
  ([docs/jur-api-parity.md](docs/jur-api-parity.md)).
- Fact-gated rung families (generator v4): 1-in-8 soak batches generate a
  literal-needle / prefix+tail / cand-scan / anchored-fast shape and run the
  full differential protocol on it, so the fast rungs of the search ladder
  (`String.indexOf` needle, required-prefix candidate walks, first-char-set
  bit scan, flat-table anchored loop) get nightly coverage beyond their
  accidental draws; `:tests:parity:re2j:camp -Pcamp.mode=families` is the
  focused deep-dive (per-family routing histogram + gate-fire checks).
- Budget-exhaustion paths (shrunk knobs): `:tests:parity:re2j:camp
  -Pcamp.mode=budget` draws each case from a shrunk-knob ladder across all
  three `-D tdfa.budget.*` properties and holds the documented contract —
  typed clean "pattern too large" rejections, deterministic across a
  recompile, both tiers agreeing, accepts answering the oracle identically,
  and raised-knob replays byte-identical.
- Non-String CharSequence inputs: every sampled soak case (1-in-4) re-runs
  the five-probe protocol over StringBuilder/CharBuffer/char[] wrappers on
  both engines against the String path and the oracle; the campaign's seq
  mode adds the reference-sim (PikeSim) comparison, position-carrying
  buffer views, and the GENERIC routing check.
- Streaming input: chunk-split differential batteries — every split
  position on a shape corpus spanning the pend-rule axes (terminator
  runs, anchors, surrogate-pair halves, zero-width, priority
  alternations), both engines, both lanes, against the String surface,
  the live `java.util.regex` / re2j oracles, and PikeSim over the whole
  input (the spec-of-record pin; see
  [docs/streaming-input.md](docs/streaming-input.md)).
- Stretched inputs (~4.3k chars): every sampled soak case (1-in-8) runs
  the ASM tier against the VM ladder on the stretched input beside the
  forced-rung cross compares, and the re2j oracle completes the three-way
  on a 1-in-16 sample (the jur oracle is unbounded at stretched lengths —
  the same reason the campaign's stretch mode RE2J-pins its generation);
  the campaign's stretch mode runs the full three-way on every case.

## Build & test

```
./gradlew check                    # all gating tests, both backends
./gradlew :tests:unit:test         # fast unit tests only
./gradlew :tests:parity:re2j:fuzz  # differential fuzz soak vs re2j
./gradlew :benchmarks:micro:jmh    # JMH microbenchmarks
```

JDK 25+ to build (artifacts target Java 8). Run `./gradlew prepareVendor` once
before opening in IntelliJ so vendored sources appear. Test JVMs want 2 GB
heap (fuzz: 4 GB). Perf gate: `scripts/bench-regression.sh` (15% rule).
Details: [`vendor/README.md`](vendor/README.md).

## Contributing

Working principles — do it the hard way, prevent problems by design, reduce
to the simplest form — plus the codestyle ruleset: see
[`CONTRIBUTING.md`](CONTRIBUTING.md).

## Vision

A **finished library** — bounded scope, all bugs fixed, then frozen. Think
TeX, not a platform. One algorithm (TDFA) for every pattern.
[reggie](https://github.com/DataDog/java-reggie) was a huge inspiration; they
dispatch across multiple engines for peak performance, we use one algorithm
for everything — different tradeoffs.

## License

Apache License 2.0.
