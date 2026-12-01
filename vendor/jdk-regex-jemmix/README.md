# java.util.regex (jemmix patched build)

Patched OpenJDK `java.util.regex` used as the JUR-lane fuzz/soak oracle —
the JDK as it should be. It began as the "what if the JDK fixed
JDK-8381696" dress rehearsal and now carries four fixes: that one, and
three grapheme bugs and one backport. It is what the re2j oracle used to be
before its
fixes landed upstream (`../re2j-oracle/` now builds the pristine snapshot
as-is): pristine vanilla sources vendored as one archive, one patch per
fix, built on demand, patched by default. Fully reproducible from this
repo — no external fetches needed.

## What it fixes

[JDK-8381696](https://bugs.openjdk.org/browse/JDK-8381696) — Matcher leaks
capture groups from undone attempts (failed scan restarts, greedy back-offs,
possessive quantifiers, lookarounds, atomic groups). Stock behavior is the
fuzzer's soft classes `SKIP_RESTART_TAG_LEAK` / `SKIP_GROUPCURLY_STALE_WRITE`
(and the parity pins `RestartTagLeakParityTest` /
`GroupCurlyStaleWriteParityTest`, which keep asserting the leak on purpose
and run on the STOCK JDK — this patched base never touches them). The fix —
exact restore of the saved group positions when an attempt is undone — is
designed and verified in
[docs/jdk-8381696-restart-tag-leak-fix.md](../../docs/jdk-8381696-restart-tag-leak-fix.md);
the patched engine's spans equal our pinned engine spans on every case of
both pins.

Four JDK bugs — three grapheme bugs found on the jur lane, one backport —
recorded with root causes, witnesses and the text to report upstream in
[docs/jdk-grapheme-bugs.md](../../docs/jdk-grapheme-bugs.md):

- [JDK-8396961](https://bugs.openjdk.org/browse/JDK-8396961) — `\b{g}`
  takes its scan origin from `matcher.last`, the quantifier nodes'
  position scratch: wrong answers under a quantifier, and a
  `StringIndexOutOfBoundsException` when the stale value is the text
  length. The engine already answers the stable way; this was the lane's
  "one documented divergence" and the whole `oracle-threw` skip class of
  its 2026-11-25 slice.
- [JDK-8394801](https://bugs.openjdk.org/browse/JDK-8394801) — U+11720 and
  U+11721 are classed `SpacingMark` though `Grapheme_Cluster_Break = Other`.
- [JDK-8394894](https://bugs.openjdk.org/browse/JDK-8394894) — a code point
  cut by the region end is consumed: `\X` matches past the region end, and
  the greedy loop over a bare property reads the cut high surrogate as a
  unit. The engine serves the patched reading; this was the region axis's
  cut-pair skip.
- [JDK-8393247](https://bugs.openjdk.org/browse/JDK-8393247) — GB11's
  state never updates in `Grapheme.nextBoundary`, so a ZWJ joins the
  pictograph after it whatever precedes it. Fixed upstream for 28; `0005`
  is that fix's functional hunk. The engine follows the standard; it
  shipped with the engine's classifier port, which it depends on.

None of the first three is fixed on `openjdk/jdk` `master` as of 2026-11-28
(`4824e3516809`); JDK-8393247 is, for 28. The same record covers an
unreleased GB9c regression on `master`.

## Layout

- Source of truth: `../archives/jdk26u-regex-cbb726ed98991a99983c372b2922d7d4f224271f.tar.gz`
  — the three files the patches touch (`java/util/regex/Pattern.java`,
  `Matcher.java` and `jdk/internal/util/regex/Grapheme.java`) from the
  [openjdk/jdk26u](https://github.com/openjdk/jdk26u)
  tag `jdk-26.0.2-ga` (commit `cbb726ed9899`), byte-identical to the
  `src.zip` of the JDK this repo tests on (Oracle 26.0.2+10). sha256 per the
  `.sha256` sidecar. No extracted tree is committed.
- `patches/` — one patch per fix, applied cumulatively in filename order:
  - `0001` — exact restore of capture-group positions when an attempt is
    undone. The upstream prototype is
    [`docs/patches/jdk-8381696-exact-restore-prototype.patch`](../../docs/patches/jdk-8381696-exact-restore-prototype.patch)
    (generated from an `openjdk/jdk` tree, base `d39a62afc66`, JDK 28 dev;
    kept as the upstreamable artifact). 26.0.2-ga is 12 diff lines away from
    that base in `Pattern.java` (a sharp-S fold change and a
    `jdk.internal.lang.CaseFolding` range hook; `Matcher.java` identical), so
    `0001` is the same change rebased onto the vendored base — round-trip
    exact (applies with zero fuzz, result byte-identical to the fuzz-applied
    prototype).
  - `0002` — `\b{g}` scans from a stable origin (a new
    `Matcher.graphemeBase`: the end of the last successful match), never
    `matcher.last`; `Grapheme.nextBoundary` returns `limit` for an empty
    range before it reads.
  - `0003` — U+11720 and U+11721 are `Other`, not `SpacingMark`.
  - `0004` — a code point cut by the region end is never consumed:
    `XGrapheme` fails instead of matching past `to`, and the greedy
    `CharProperty` loop stops at it instead of reading the lone high half
    as a unit.
  - `0005` — GB11's state follows every step of `nextBoundary`, so a ZWJ
    after a non-pictograph never joins: the functional hunk of the
    upstream fix for JDK-8393247, rebased on the vendored file.
- `build-patched.sh` — verifies the archive checksum, extracts into a
  gitignored `.build/` scratch dir, applies patches, compiles the three
  files as a `java.base` override (`javac --patch-module`), and probes the
  result: one canonical case per patch must show its fix in effect, or the
  build fails naming the patch
  (`vendor/jdk-regex-jemmix/build-patched.sh`, no arguments — the re2j
  oracle's script takes the annotation jar it compiles against, this one
  builds the five fixes).
- `openjdk-regex-exact-restore/` — the compiled module dir, **gitignored**
  build output (the name predates the grapheme patches; the build wiring
  and `.gitignore` key on it). Consumed by `--patch-module java.base=…` on
  the fuzz fork only — never on a classpath, never in the parity tests.

## JDK requirements

The sources are 26.0.2 (26-only APIs, e.g.
`jdk.internal.lang.CaseFolding`): building and RUNNING the patched oracle
requires JDK ≥ 26 — the same major the CI test lane and the local default
use. A JDK-25 runner cannot load the module (class-file version), which is
why `fuzz-nightly.yml` pins 26. The classes otherwise behave exactly as
the running JDK's own regex: the Unicode data comes from the runtime
(`Character`), not from these files — what they carry is the JDK's own
logic, 26.0.2's.

## Use as the fuzz oracle

The patched build is the DEFAULT jur-lane oracle — plain invocations patch
the fuzz fork automatically (built via `:tests:parity:re2j:buildPatchedJurOracle`):

    ./gradlew :tests:parity:re2j:fuzz                     # jur lane = patched oracle
    ./gradlew :tests:parity:re2j:camp -Pcamp.mode=jur     # same for the campaign

To soak against the running JDK's stock java.util.regex instead:

    ./gradlew :tests:parity:re2j:fuzz -Pfuzz.pristineJur=true ...

The fuzzer probes whether the live oracle leaks (the canonical
`(?:(\A))*(\n)` on `"a\n"` case is the discriminator) and gates its
leak-family soft classes on it: under the patched (or any fixed) oracle the
`SKIP_RESTART_TAG_LEAK` / `SKIP_GROUPCURLY_STALE_WRITE` classifications
cannot fire and every divergence is a hard finding.

The grapheme fixes have no probe because nothing is gated on them: the two
classifications that existed for them (the region axis's cut-pair skip and
the "documented divergence" reading of a quantified `\b{g}`) are deleted,
and under this oracle those shapes compare hard. The parity suite pins each
of the three bugs on the STOCK JDK (`JurOracleGraphemeBugsTest`) — its
failure is the signal that a stock JDK has fixed one.

## License

OpenJDK `java.util.regex` is Copyright Oracle, GPLv2+CE; this directory
(vanilla archive + derivative patches) is a derivative distributed under the
same terms — same standing as the upstream prototype it carries.
