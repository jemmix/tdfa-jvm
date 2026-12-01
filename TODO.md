# tdfa-jvm — TODO

Open work only; when empty, the library is finished. See the
[vision](README.md#vision).

Format — enforced by `scripts/check-todo.sh`, which rides
`./gradlew check` (the local and CI gate alike):

- one line per item, at most **10 words** — terse enough to scan;
- detail lives in a linked doc or the landing PR, never inline prose;
- no completed items — delete on landing; history lives in git
  (TODO.md before 2026-09-30).

## Features


## Correctness


- [ ] JUR-compat re-base tail: local soak, README numbers
- [ ] File upstream: JDK grapheme bugs, four issues ([record](docs/jdk-grapheme-bugs.md))
- [ ] GB11 backport into the oracle, with the classifier port ([triage](docs/fuzz-jur-2026-11-25.md#jdk-bugs-recorded-patched-in-the-vendored-oracle-reported-upstream))
- [ ] \X atomic: never gives back its cluster tail ([triage](docs/fuzz-jur-2026-11-25.md#f1-the-cluster-atom-is-not-atomic))
- [ ] Fork rule: commit on body success, not first step ([atomic](docs/atomic-groups.md#known-defect-the-commit-fires-on-the-first-step))
- [ ] Atomic groups: Resolve crashes on a rebuilt class body ([atomic](docs/atomic-groups.md#known-defect-resolve-cannot-rebuild-an-atomic))
- [ ] Grapheme break classes: replicate the JDK's category reading ([triage](docs/fuzz-jur-2026-11-25.md#f2-two-break-class-readers))
- [ ] \b{g} regions: base pair keyed on transparentBounds ([triage](docs/fuzz-jur-2026-11-25.md#f3-the-grapheme-boundary-under-a-region))
- [ ] \b{g} end flags: both set at or after end ([triage](docs/fuzz-jur-2026-11-25.md#f11-the-grapheme-boundary-never-sets-the-end-flags))
- [ ] \X at a cut region end: replicate java ([triage](docs/fuzz-jur-2026-11-25.md#engine))
- [ ] matches() region walk: pair-splitting regions, non-default bounds ([triage](docs/fuzz-jur-2026-11-25.md#older-known-non-parity-the-policy-reaches))
- [ ] Stacked zero-width heads: triage the unpinned region skip ([triage](docs/fuzz-jur-2026-11-25.md#older-known-non-parity-the-policy-reaches))
- [ ] hitEnd/requireEnd under regions: triage residue, decide ([triage](docs/fuzz-jur-2026-11-25.md#older-known-non-parity-the-policy-reaches))
- [ ] Watch JDK-8381696; leak skips auto-retire via probe ([analysis](docs/jdk-8381696-restart-tag-leak-fix.md))
- [ ] Local overnight cross-rung soak; refresh README numbers
- [ ] Verify TDFA(1) conformance vs paper wording (lookahead delay)
- [ ] Matcher find() restart origin: per-lane ([oracle README](vendor/re2j-oracle/README.md#the-one-known-residual))
- [ ] File upstream: re2j byte[] finds line starts inside multibyte ([pin](tests/parity/re2j/src/test/java/io/github/jemmix/tdfa/parity/ObjectMethodsParityTest.java))

## Performance

- [ ] \b{g} artifacts ride the search ladder ([triage](docs/fuzz-jur-2026-11-25.md#f4-grapheme-boundary-scans-are-quadratic))
- [ ] \X compile cost: 15–40 ms after the atomic fix ([triage](docs/fuzz-jur-2026-11-25.md#f8-quantified-cluster-atoms-and-the-compile-budget))
- [ ] Required-infix needle-set prefilter: decision record ([SafeRE comparison](docs/safere-comparison.md))
- [ ] Investigate the slowdown: 33524959..41774d77 ([BENCHMARKS](BENCHMARKS.md#where-the-slowdown-could-have-happened))
- [ ] Compile cost rises with JVM age: attribute ([BENCHMARKS](BENCHMARKS.md))

## Benchmarks

- [ ] Hyperscan corpus / Snort rules
- [ ] Long-input scans across diverse patterns
- [ ] Anchored suite: enough JMH iterations in the Gradle task ([BENCHMARKS](BENCHMARKS.md))
- [ ] Website asm page: stale VM-beats-ASM geomean claim ([asm.astro](website/src/pages/asm.astro))

## Engineering

- [ ] Fuzz campaign: budget mode still skips grapheme patterns ([triage](docs/fuzz-jur-2026-11-25.md#f7-the-fuzzer-files-budget-rejects-as-unsupported))
- [ ] Complexity review: land recorded removals, simplifications ([review](docs/complexity-review.md))
- [ ] Namespace move jemmix → tagmaton (gates publish)
- [ ] First Maven publish
- [ ] Dispatch-engine spin-off covering tdfa weak points ([design](docs/dispatch-engine.md))
- [ ] japicmp baselines ×4
- [ ] License headers
- [ ] TdfaRunner trace → per-engine (test-only)
- [ ] JPMS module-info
- [ ] JavaDoc all public API
- [ ] Glossary: prune mannered/unnecessary terms, keep load-bearing ones
- [ ] Lock 1.0 API stability guarantees
- [ ] JaCoCo coverage targets
- [ ] Reproducible jar builds
- [ ] GraalVM native-image compatibility
- [ ] Android API-level compatibility
- [ ] Qodana: widen gate past javadoc (baseline?)

## Wishlist

- [ ] POSIX longest-leftmost capture groups
- [ ] condy / invokedynamic per-regex specialization
- [ ] Ahead-of-time class persistence (.class on disk)
- [ ] Tiered compilation hints (@Contended, @Stable)
- [ ] Loop-based bounded repetition (only if ever needed)
- [ ] Kotlin/Native compile-time TDFA emitter ([SafeRE comparison](docs/safere-comparison.md))
- [ ] Shared Tdfa for asm+vm (halve fuzz compile churn)
- [ ] CFG successors deboxing (perf polish)
- [ ] ZGC vs G1 A/B
