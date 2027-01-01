# JUR API parity — the matcher family, the flags, the escapes
> Parity record. `ESCAPES_RE2` and the other set-shaped axes are now
> `core.dialect` components (the bits are the wire spellings); see
> [dialect-agnostic-core.md](dialect-agnostic-core.md).

Status: **landed** (2026-11-11; the vs-jur region/grapheme fuzz
expansion — JDK-8394894 — landed 2026-11-13, see the region/bounds
axis section). The TODO item "Jur Matcher API parity:
region, bounds, hitEnd" ([JDK-8394894](https://bugs.openjdk.org/browse/JDK-8394894))
is closed by this page's landing, which covered the whole region/bounds
family plus the JDK-mirroring compile flags and the java-only backslash
escapes. This page is the full accounting: what shipped, how each piece
was verified (every cell was probed on a live JDK 26 before
implementation — the vendored `Pattern.java`/`Matcher.java` sources
pinned the mechanics), and the consciously excluded tail.

> **Not the whole accounting, as of 2027-01-01.** This page records what
> was probed by hand. The OpenJDK's own regex test classes, run against
> the facade by `:tests:parity:jdk-suite`, found 16 API gaps none of the
> batteries here reach — `\p{…}` names (the POSIX family, `Is`/`In`
> prefixes, `javaXxx`), `Matcher.namedGroups()`, the exception *type* a
> caller catches, `usePattern`'s parameter type, `appendReplacement` with
> an unknown group name — beside 11 engine bugs. The list with
> reproducers: [jdk-suite-triage.md](jdk-suite-triage.md).

## The matcher family (methods/signatures)

On the shared machinery matcher (`core.engine.Matcher`, both facades'
matchers extend it; the JUR facade is the one that claims the family):

- `region(int, int)` / `regionStart()` / `regionEnd()` — matching
  confined to `[from, to)`, reported positions ABSOLUTE, `region()`
  resets the matcher, `reset()`/`reset(CharSequence)` return it to the
  default region while the BOUNDS FLAGS survive, `find(int)` resets the
  region — every protocol detail JDK-exact.
- `useAnchoringBounds(boolean)` / `hasAnchoringBounds()` (default on):
  `^`/`$`/`\A`/`\Z`/`\z` anchor at the region edges; off: at the true
  text edges. `useTransparentBounds(boolean)` /
  `hasTransparentBounds()` (default off): `\b`/`\B` read their true
  neighbors across the region edge vs treating the region as the whole
  text. (Lookarounds do not exist in this engine — the word pair is the
  whole affected family.)
- `hitEnd()` / `requireEnd()` — **re-derived cold**: a tagless probe
  over the artifact (a deterministic replay on success, a live-set scan
  on failure) rather than hot-path bookkeeping, so the fast lanes pay
  nothing. The probe mirrors what java's nodes record: end-anchor gates
  that held (`$`/`\Z` set both flags, `\z` only hitEnd), word pairs
  merely EVALUATED past the region end (both flags — the failed
  `a\B`-on-`"xa"` probe is the pinned shape), the grapheme boundary held
  at or after its end index (both — java's `GraphemeBound`; nothing at
  its start index), a branch's gates read IN SOURCE ORDER with nothing
  after the first failure (java's nodes run in sequence: `$\A9` one
  before the end leaves both flags, `\A$9` none; gates on an ε-cycle
  are the union over the alternatives), `(?m)^` evaluated at the end
  index (hitEnd — java's `Caret` refuses it there), a walk alive at the
  region end only through an accept or an edge whose gates hold (java's
  greedy probing; a failing gate ends the walk without a read), the
  stop-table quiet-win exception (`a|ab` completing at the end sets
  neither), and java's Start-node rule on failure (unanchored searches
  always scanned to the end → hitEnd; `absBeginBound` artifacts are the
  Begin-rooted exception). Battery: `JurApiParityTest.hitEndAndRequireEnd...`,
  `endFlagsOfStackedZeroWidthHeads...`, `endFlagsOfGraphemeShapes...`.
- `toMatchResult()` — an immutable `MatchSnapshot` that IMPLEMENTS
  `java.util.regex.MatchResult` (the JDK's named-group defaults ride
  the engine's `namedGroups()` map; the tdfa `groupSpans` readout is
  additive); a failed find yields the JDK's empty shape, not a throw.
- `usePattern(TDFAPattern)` — position and append state kept, group
  info lost, JDK-exact, **both tiers**: the ASM tier's generated
  matchers bake their engine's concrete type, so a retarget rebinds the
  machinery engines and the shell serves through the machinery
  implementations from then on — one predictable never-taken branch on
  the hot paths (the region's posture; the emitted bail). Every facade
  pattern IS a `TDFAPattern` at runtime (the minted shells extend it),
  which is the one spelling the shared machinery can offer.
- `replaceAll`/`replaceFirst` (`Function<java.util.regex.MatchResult,
  String>` — the exact JDK signature; null answers NPE like the JDK),
  `appendReplacement(StringBuilder, Function)`, `results()`,
  `hasMatch()`/`hasGroup(int)` (JDK 20+ interface defaults, overridden).

## The region/bounds fuzz axis (JDK-8394894) and its findings

The vs-jur fuzz expansion added a region/bounds axis to the overnight
soak (a deterministic 1-in-N sample of cases draws a region and a
bounds combo — all four, default-weighted — and re-runs a region'd
F/I/L/M protocol with `hitEnd`/`requireEnd` after every probe over
BOTH tiers, plus the live oracle under the identical operations on the
jur lane; `-Pfuzz.region=0` off, `-Pfuzz.regionEvery=N` resamples) and
a grapheme generator family. Its landing fixed eight region/end-flag
divergences the cell battery could not see:

- **Failed `matches()`/`lookingAt()` end flags** — java resets
  `hitEnd`/`requireEnd` per operation; a failed anchored op reports the
  anchored walk's own flags, never the failed-search scan rule
  (`RegexEngine.probeEndFlags` gained the op's anchor mode; the emitted
  shells maintain it).
- **`lookingAt` under non-default bounds** — the region seam applied
  the whole-region tail rule to a prefix op; the walk's start and tail
  disciplines split (`runGeneric`'s `anchored`/`whole`).
- **`matches()` under every bounds combo, and over pair-splitting
  regions (P3, 2026-12-05)** — it threw under a non-default combo over
  a position-predicate artifact, and the fuzzer skipped its M probe
  over a pair-splitting region: the whole (ENDANCHOR) discipline read
  the PRUNED relation, whose dead markers are find/lookingAt cuts —
  `\b|a` over `"aa"` with `region(0,1)` lost java's backtrack into `a`
  (and the flag replay crashed on the marker's -1 target). The walk,
  the cold probes and the emitted delegate now carry the whole mode:
  the uncut whole relation, like the whole engine.
- **Regions cutting surrogate pairs** — java's consuming nodes read
  the full codepoint and require both units inside the region; the
  subSequence view handed the engine a genuinely-lone high surrogate
  (matchable as one unit). Cut and split regions now serve through the
  bounded seam (`matchRegionWhole` joins it), and the walk encodes the
  cut-pair rule.
- **Continuation `find()` bases** — the search's resume point was
  shifting the region's anchor bases; the seam now carries the region
  head and the scan start separately.
- **Word-boundary reads** — the right-side read decodes pairs across
  the window end (java's unbounded `codePointAt`).
- **`\b` counts a mark's base character (F12, 2026-12-05)** — java's
  `Bound.check` reads a NON-SPACING MARK as word when
  `hasBaseCharacter` finds its base (a letter-or-digit over marks,
  down to the read window's start); the pair treated every mark as
  non-word on every tier, so `\b` on decomposed text split at the
  marks. The pair functions carry the window start; the emitted ASCII
  checks call a static mark fallback (a `plainWordPair` semantics
  axis gates it off on the RE2 lane, whose word pair is plain table
  membership). The `(?u)` word table already mirrored java's WORD
  (marks included) — only the default class was wrong.
- **The stale-search flags** — java's early-return `find()`
  (`nextSearchIndex > to`) keeps the last executed search's flags.
- **The Start rule's exception** — only the BARE root begin anchor
  (`\A`/`^` at the pattern head, nothing group-shaped before, no root
  alternation — java's `matchRoot instanceof Begin`) skips the
  failed-search `hitEnd`; the parse-frozen `rootBeginAnchor` carries
  the exact shape, and java's Start `minLength` guard bounds which
  starts ever run.
- The region'd end-flag derivation as a whole stays battery-pinned,
  not fuzz-general: after the eight fixes above, overnight-slice
  scales still surface residue families (java's per-path zero-width
  gate pruning, the cluster atom's own end reads, Curly unit reads)
  that a deterministic artifact cannot fully mirror — the sequential
  gate order within one mask was one of them until P5 (2026-12-03)
  gave the artifact its gates' source order — the fuzz
  axis compares SPANS only, the battery (the no-region END_FLAG_CELLS
  plus the region'd/failed-anchored cells) owns the flags.

The fuzz axis has **no counted skip**. It had two, both retired. The
Curly cut-pair unit read (a quantified wide atom matches a cut pair's
high half as one unit where the unquantified atom dies on the
consumption-fits check) is JDK-8394894, patched in the vendored oracle
since 2026-11-29: the fuzzer compares it hard, and the battery pins it
both ways ([record](jdk-grapheme-bugs.md)). Stacked zero-width heads
(`$\A9`) lost theirs on 2026-12-02: their SPANS are at parity — 0 of
10 710 cells, 35 patterns × inputs × regions × four bounds combos ×
find/lookingAt/matches — so the skip had nothing to classify; it was
written for the end FLAGS, which the axis does not compare. That flag
half landed on 2026-12-03 (the triage's P5): the failure probes read a
branch's gates in the artifact's source order, so `$\A9` under
anchoring-off bounds reports both flags as java does and `\A$9` still
agrees — the stacked-heads grid is at parity on flags too, 0 of 13 464
cells over 44 patterns. What the grapheme sweep left is one class: the
cluster atom's own loops read the region end the way a user's loops do,
where java's `\X` is one node that reads nothing (the triage's E9,
blocked with E1).

`matches()` is compared under every bounds combo and over a
pair-splitting region alike since P3 (2026-12-05): the region axis's
M probe lost both its exclusions (the documented reject and the
pair-splitting skip), and the fuzzer's soaks keep it at 0 findings.

## Pattern-surface spellings (the reflection-checked set)

`asPredicate()`, `asMatchPredicate()` (JDK 21+), `split(CharSequence)`,
`split(CharSequence, int)`, `splitAsStream(CharSequence)` (the JDK's
empty-input cell pinned: one `""`, where `split("")` is the empty
array), `splitWithDelimiters(CharSequence, int)` (JDK 21+, the JDK's
own algorithm ported verbatim). Flag constants `UNIX_LINES`,
`UNICODE_CASE`, `LITERAL`, `COMMENTS` join the roster — names and
semantics JDK-exact, numerics deliberately not (the long-standing
policy). `LITERAL` is a compile-source rewrite (the pattern quoted
before parsing), which composes with `CASE_INSENSITIVE` (folded
literals) and round-trips the ORIGINAL pattern/flags; `COMMENTS` is
the parser's free-spacing mode, also the scoped `(?x)` inline letter
(bound on the JUR lane only — re2j's alphabet has no `x`).

## The escapes (regex syntax, within the mission bounds)

**`\G` — landed** (the one anchor with matcher state): java's `oldLast`
protocol, source-pinned from the vendored Matcher and battery-pinned
cell-for-cell on both tiers — the base is the op's start on a fresh
matcher, the previous match's end after any executed op (a failed search
moves nothing; the empty-match bump scans past a base it can no longer
reach), and `find(int)`/`region()`/`reset()` restore the fresh reading
while `usePattern` keeps the old one. The base is an op CONSTANT, like
the region's anchoring bounds: it rides the scratch carrier (the one
semantic carrier field), the artifact carries an eighth position-flag
dimension (256-cell tables — the bit is `pos == base`, computable
wherever the walk's threaded bases are), and the run ladder routes
`\G`-consulting artifacts through the region-generalized walk, the
region seam's posture. The ASM tier serves them through the delegate
engine + machinery-routing shells (emission-time selection — non-`\G`
shells are byte-identical); streaming input rejects `\G` loudly (the
base is matcher state).

**`CANON_EQ` — landed** (the last flag exclusion closed): java's own
PATTERN-side mechanism, live-JDK probed — every literal codepoint,
literal run (base + combining marks), and class member expands at the
parse into an alternation of its NFC and NFD spellings, so a
decomposed pattern matches the composed input and vice versa while
the base alone matches neither. Negated classes, written ranges and
the fold-literal interaction stay verbatim (the landed surface); the
reflection suite now asserts FULL flag coverage with no exclusion.

**Possessive quantifiers — landed** (`docs/possessive-quantifiers.md`):
`x*+`/`x++`/`x?+`/`x{n,m}+` on the jur facade — maximal munch that
never gives back, lowered to a compile-time fork rule (per (kernel,
range), the first fork config with a live edge steps and every
lower-priority same-fork config's step on that range is dropped); the
tags stay greedy-coincident and the runner/ASM tiers see only ordinary
transition tables. The re2j facade keeps rejecting the spellings.

One new `Semantics` axis, `ESCAPES_RE2` (set = re2j's readings, unset =
the JDK's — the same shape as `SPACE_RE2`), gates the java-only
backslash escapes. Unset (the jur facade):

- `\v`/`\V` — the JDK's vertical-whitespace CLASS
  `[\n\x0B\f\r\x85\u2028\u2029]` (re2j's `\v` = U+000B stays on the
  RE2 lane); in-class, `[\v-z]` reads `\v` as U+000B at a range
  endpoint (java's `isrange` look-ahead, live-verified).
- `\h`/`\H` — horizontal whitespace
  `[ \t\xA0\u1680\u180E\u2000-\u200A\u202F\u205F\u2060\u3000]`.
- `\e` — ESC (U+001B). `\R` — any Unicode linebreak
  (`\r\n` at leftmost-first priority). `\cX` — control char
  (`read ^ 0x40`, any char, in-class too). `\N{NAME}` —
  `Character.codePointOf(String)` (@since 9 — reached reflectively so
  the Java 8 floor holds; a Java 8 RUNTIME rejects `\N{...}` loudly).
  `\Z` — end of input or before the final terminator, immune to
  `(?m)` (the plain-`$` rule — it lowers to FINAL_END exactly like
  java's `Dollar(false)`).
- Bare `\0` now REJECTS like the JDK 26+ parser ("illegal octal
  escape" — `\00`/`\000` are the NUL spellings); `\0n`-octal still
  reads 1–3 digits capped at 0xFF.

Set (the re2j facade): every letter above rejects at the parse
(re2j's alphabet — pinned by `JurApiParityTest.re2jFacadeKeeps...`),
`\v` stays U+000B.

**Consciously out of this landing** (the mission bounds): lookarounds
and backreferences (backtracking-dependent, always rejected),
`\X`/`\b{g}` (graphemes — rejected
loudly, see below), scoped
inline `(?d)` (the terminator-set axis is compile-global; the
UNIX_LINES FLAG is the JDK-exact spelling), and backreferences
(always rejected, never silently degraded — the jur lane now applies
java's own digit-escape precedence: every `\1`-`\9`-led escape is the
backreference reading on the JDK (live-JDK probed — even dangling
`(a)\2` and `\8` compile, `(a)\10` matches as backref-1 + literal `0`;
in a class only `\0`-led octal is legal, bare `[\0]` an octal error),
so the lane rejects those spellings loudly instead of reading octal;
re2j's octal/NUL readings stay on the :re2j facade — the BackrefParityTest twins pin both sides).

**Graphemes (JDK-8394894) — `\X` and `\b{g}` landed; the property
clauses reject loudly, never silently degraded.** `\X` (one extended grapheme cluster,
UAX #29) translates on the jur facade as the TR29 rule alternation over
the provider's break tables — pure syntax, no engine support: the
gcb/ExtPict/InCB classes come from the data pipeline (the pinned
providers carry them per snapshot; the DEFAULT provider serves the
break classes on the JDK's own reading — `JdkGraphemeBreak`, derived
from the running JVM's `Character` data, because `java.util.regex`
does not consult the property data — and the InCB roles from core's
baked `GraphemeBreakTables`, 17.0-frozen; `JdkGraphemeBreakCensusTest`
pins the classes against the JDK's classifier over every code point).
Battery-pinned cluster-sequence-for-cluster-
sequence against the live JDK over the rule families (GB3/4/5/6-8/9/
9a/9b/9c/11/12/13), both engine tiers — and, because hand-picked cells
cannot cover the rule interactions densely, by a seeded random
differential over every class family
(`GraphemeClusterDifferentialTest`: `\X` and `\b{g}` on 50 000
strings, live JDK oracle; the three defects it exists for are recorded
in [the 2026-11-25 triage](fuzz-jur-2026-11-25.md#f9-three-defects-the-hand-cells-could-not-see)).
`\b{g}` (the grapheme-cluster boundary) LANDED as java's own
OPERATIONAL reading, probed and source-shaped: TRUE at java's start
index and at/after its end index — the pair `GraphemeBound` keys on
`transparentBounds` (the region edges under opaque bounds, the text
edges under transparent), apart from the anchor bases — FALSE across a
surrogate straddle, and between them exactly at/after the next cluster
boundary scanned
FORWARD from the previous match's end (the `\G` base family — the
position `last` itself reads FALSE, java's own quirk, visible in the
iteration batteries); the boundary rides the position-flag cells (a
ninth dimension) with the scan served cold from the carrier's origin
— its GB9c run state keyed on the InCB properties the rule names,
since every linker is also `gcb=Extend` and the class alone cannot
carry the role — and such artifacts route through the machinery like
`\G`'s. Under a region the scan origin follows the text the walk sees:
rebased into the subSequence view's coordinates together with the `\G`
base, and — when the origin precedes the region (the first operation
after a reset: java scans the full text from 0, and a cluster straddling
the region start, an RI pair say, can put a boundary inside it that no
view-local scan sees) — routed through the region seam over the full
input, where the origin is absolute natively
(`graphemeBoundaryScanOriginUnderARegionView`). No documented divergence:
the shape that was pinned as one —
under a QUANTIFIER java's Curly loop uses `matcher.last` as its
position scratch, so `(?:\b{g}a)+` on `"aa"` gives `[0,1)` where the
unrolled `\b{g}a\b{g}a` gives `[0,2)` — is JDK-8396961, an
implementation leak patched in the vendored oracle since 2026-11-29. We
serve the stable origin (the previous match's end), which the patched
JDK gives too; the battery pins it as a JDK bug
([record](jdk-grapheme-bugs.md)). The remaining boundary clauses
`\b{gc=…}` (and `\b{sc=…}`/`\b{scx=…}`, which the oracle JDK itself
rejects) and every other non-quantifier brace after `\b`/`\B` still
reject under the jur reading: java reads that brace as its
boundary-type clause or an illegal repetition — NEVER a literal — while the re2j facade keeps the
literal-brace reading (re2j's alphabet, pinned by
`re2jFacadeKeepsTheLiteralBraceReading` and the RE2J fuzz lane; the
literal spelling is `\b\{`). Before the vs-jur fuzz landing the parser
silently read the RE2 literal on the jur lane — the first finding of
the region/grapheme axis. The fuzz coverage: a fifth generator family
draws `\X`/`\b{g}` shapes over cluster-carrying inputs (the jur lane
answers them and compares hard — a compile-budget rejection of a
quantified `\X` is the budget class like any other; the RE2J lane
compares the literal reading hard), pinned cell-for-cell in
`JurApiParityTest.graphemeClusterAtomMirrorsTheJdk` and
`graphemeBoundaryClausesRejectLoudly…`.

## How it is verified

- **Reflection, per surface** — `JurApiCompatTest` (unit suite: our
  jur `Pattern` + shared matcher + snapshot vs the LIVE JDK's
  `Pattern`/`Matcher`/`MatchResult`, member by member, type-mapped,
  with `CANON_EQ` the one asserted exclusion and the roster message
  naming it) and `Re2jApiCompatTest` (the re2j twin, vs
  `com.google.re2j` off the pristine oracle jar; the JDK family on the
  shared matcher asserted as ADDITIVE from re2j's point of view).
  Before this landing the re2j facade's API compat was verified by
  running re2j's own vendored test suite against it plus the parity
  batteries — the reflection checks add the mechanical member-by-member
  layer on top, for both facades.
- **Behavior, per cell** — `JurApiParityTest` (parity suite: region/
  bounds over find/lookingAt/matches, the hitEnd/requireEnd battery,
  the escape cells, the flag batteries, usePattern, snapshot,
  function replace, `splitWithDelimiters`/`asMatchPredicate`/
  `splitAsStream`), every cell compared against the live
  `java.util.regex` oracle, parameterized over both engine tiers. The
  pre-landing probes live in this page's PR (every flag semantics,
  the `\E`-LITERAL quirk, the JDK's `splitAsStream("")` oddity, the
  `usePattern` position protocol were probed on a live JDK first).

## Engine shape (why nothing got slower)

Region'd operations never touch the String fast lanes: the generated
matcher's inlined `find()`/`matches()`/`lookingAt()` carry one
predictable never-taken branch that bails to the machinery
implementation when a region is active; the default bounds combo
serves through a subSequence view (positions rebased by a
`MatchResult.shifted` twin), the opt-out combos through a new cold
`RegexEngine.matchRegion`/`matchRegionLookingAt` seam (region-aware
bases threaded through the generic walk only; the ASM tier delegates
to its embedded runner, the posture of `matches()`). `hitEnd`/
`requireEnd` are cold probes (`RegexEngine.probeEndFlags`). BYO
engines that do not override the seams reject loudly — a region query
is never answered over the wrong bounds. `matches()` under
NON-DEFAULT bounds over a predicate-carrying artifact rejects loudly
too (the whole engine cannot bound predicates; normalize the region
first) — predicate-free artifacts are exact under any combo.
