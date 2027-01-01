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

- [ ] File upstream: JDK grapheme bugs, four issues ([record](docs/jdk-grapheme-bugs.md))
- [ ] Truncated \X exits differ: 13 cells, kernel-merge wall ([status](docs/fuzz-jur-2026-11-25.md#status-2026-12-15-what-still-differs-from-the-jdk))
- [ ] Possessive exit-accept race: 56 cells differ ([boundary](docs/atomic-groups.md#the-boundary-the-exits-accept-can-precede-the-iterations-completion))
- [ ] Atomic invocations need a kernel split; shapes refuse ([record](docs/fuzz-jur-2026-11-25.md#the-overnight-soak-2026-122324-what-it-found-what-landed-what-refuses))
- [ ] Nested classes, `&&` operands: 132 corpus answers wrong ([triage](docs/jdk-suite-triage.md))
- [ ] `(?i)` escaped literals, titlecase class: 5884 cells ([triage](docs/jdk-suite-triage.md))
- [ ] `find()` after failed `find()` succeeds again ([triage](docs/jdk-suite-triage.md))
- [ ] `CANON_EQ` class of composed chars throws ([triage](docs/jdk-suite-triage.md))
- [ ] `\X` truncates ZWJ sequences with emoji modifiers ([triage](docs/jdk-suite-triage.md))
- [ ] Lenient parser: JDK-invalid syntax compiles ([triage](docs/jdk-suite-triage.md))
- [ ] `\p{}` POSIX, `Is`/`In`, `javaXxx` names rejected ([triage](docs/jdk-suite-triage.md))
- [ ] API: exception type, messages, `namedGroups()`, `usePattern` ([triage](docs/jdk-suite-triage.md))

- [ ] Watch JDK-8381696; leak skips auto-retire via probe ([analysis](docs/jdk-8381696-restart-tag-leak-fix.md))
- [ ] Local overnight cross-rung soak; refresh README numbers
- [ ] Verify TDFA(1) conformance vs paper wording (lookahead delay)
- [ ] Matcher find() restart origin: per-lane ([oracle README](vendor/re2j-oracle/README.md#the-one-known-residual))
- [ ] File upstream: re2j byte[] finds line starts inside multibyte ([pin](tests/parity/re2j/src/test/java/io/github/jemmix/tdfa/parity/ObjectMethodsParityTest.java))

## Performance

- [ ] \b{g} scans: boundary bitset rides the ladder ([design](docs/grapheme-scan-ladder.md))
- [ ] Scan ladder: memo-less dispatch gap, words rows ([record](docs/scan-corpus-regression.md))
- [ ] \X compile cost: 15–40 ms after the atomic fix ([triage](docs/fuzz-jur-2026-11-25.md#f8-quantified-cluster-atoms-and-the-compile-budget))
- [ ] Required-infix needle-set prefilter: decision record ([SafeRE comparison](docs/safere-comparison.md))
- [ ] Compile cost rises with JVM age: attribute ([BENCHMARKS](BENCHMARKS.md))
- [ ] Compile cost 127× the JDK: strided JDK sweeps ([triage](docs/jdk-suite-triage.md))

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
