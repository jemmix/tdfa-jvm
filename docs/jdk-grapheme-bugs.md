# JDK grapheme bugs: recorded, patched in the oracle, ready to report

> **Status 2026-11-29.** Four `java.util.regex` defects around `\X` and
> `\b{g}`, found while bringing the jur lane to parity
> ([triage](fuzz-jur-2026-11-25.md#jdk-bugs-recorded-patched-in-the-vendored-oracle-reported-upstream)).
> Three are bugs of the released JDK and are patched in the vendored oracle
> ([`vendor/jdk-regex-jemmix/`](../vendor/jdk-regex-jemmix/README.md), patches
> `0002`–`0004`); the fourth exists only on the unreleased `master` and is
> recorded here. On every witness below the engine already answers the way
> the patched JDK does. Upstream reporting is the maintainer's action; [the
> text to file](#report-ready-text) is on this page.

## The four, at a glance

| | defect | 26.0.2 | `master` | oracle patch | engine |
|---|---|---|---|---|---|
| 1 | JDK-8396961: `\b{g}` anchors on a quantifier's scratch value | present | present | `0002` | patched reading |
| 2 | JDK-8394801: U+11720 and U+11721 are classed `SpacingMark` | present | present | `0003` | patched reading |
| 3 | JDK-8394894: a code point cut by the region end is consumed | present | present | `0004` | patched reading, one gap |
| 4 | no issue yet: `master`'s GB9c joins a leading linker | absent | present | none | 26.0.2's reading |

26.0.2 is the JDK this repo tests on (Oracle 26.0.2+10) and the base of the
vendored sources. `master` is `openjdk/jdk` at commit `4824e3516809`
(2026-11-28), read as source; [how it was checked](#how-the-upstream-state-was-checked).

A fifth item, JDK-8393247 (GB11), is fixed on `master` but not in 26.0.2;
its fix is the oracle's `0005`:
[its section](#jdk-8393247-gb11-fixed-upstream-backported-as-0005).

"Stock" below is the unpatched JDK 26.0.2; "patched" is the vendored oracle.
Spans are `[start,end)`. The engine column was measured on both tiers and
agrees with "patched" on every row, so the two share a column.

## 1. JDK-8396961: `\b{g}` anchors on a quantifier's scratch value

"Pattern incorrect backtracking with grapheme cluster boundary", filed
2026-11-24, open as of 2026-11-25. The issue reports the first row; the rest
have the same root.

**Symptom.** A `\b{g}` that shares its pattern with a quantified atom is
false at a real cluster boundary, true inside a cluster, or throws:

| pattern | input | stock | patched = engine |
|---|---|---|---|
| `.?\b{g}b` | `ab` | `matches()` false; `find()` throws | `[0,2)` |
| `\X*\b{g}9` | `a9` | throws, all three operations | `[0,2)` |
| `\b{g}\X*z` | `aa` | `matches()` false; `find()` throws | no match |
| `(?:\b{g}a)+` | `aa` | `[0,1)` | `[0,2)` |
| `\X?\b{g}` | `ab` | `[0,0)`, `[1,2)`, `[2,2)` | `[0,1)`, `[1,2)`, `[2,2)` |
| `a?\b{g}` | `aZ` | `[0,0)`, `[1,1)`, `[2,2)` | `[0,1)`, `[2,2)` |

The exception is `StringIndexOutOfBoundsException` from
`Grapheme.nextBoundary`. Two controls are at parity on the stock JDK: the
unrolled `\b{g}a\b{g}a` on `aa` gives `[0,2)`, and the word boundary `a?\b`
on `aZ`.

**Root cause.** `Pattern$GraphemeBound.match` takes its scan origin from
`matcher.last`:

```java
if (Grapheme.nextBoundary(seq, matcher.last, endIndex) > i)
    return false;
```

`Matcher.last` is "the end index of what matched in the last match
operation", but the quantifier nodes (`Ques`, `Curly`, `Loop`, …) use the
field as position scratch while an attempt is in flight — `Curly.match`
chains every repetition through `i = matcher.last` — and a failed attempt
leaves the value behind. So the origin the boundary sees is wherever the
last quantifier stopped: mid-attempt, or stale from an earlier start
position. That is the wrong answers. The exception is one step further:
when the stale value is the text length, `Grapheme.nextBoundary` calls
`Character.codePointAt(src, off)` before it ever compares `off` with
`limit`, and that read is out of bounds.

**The fix (`0002`).** A dedicated `Matcher.graphemeBase`: 0 after `reset`,
set to the match end after every successful `search`/`matches`, and read by
`GraphemeBound` instead of `matcher.last`. Plus an empty-range guard in
`nextBoundary`: `off == limit` returns `limit` before the read.

**Relation to the engine.** None needed. The engine's `\b{g}` scans from
the end of the previous match (the `\G` base family) and never threw. This
was the lane's "one documented divergence" (`(?:\b{g}a)+`), wider than it
was written down: in the 15-minute triage slice it accounts for 112
wrong-answer records and all 120 `oracle-threw` records. It is now a JDK-bug
pin ([below](#the-oracle)).

## 2. JDK-8394801: U+11720 and U+11721 are classed `SpacingMark`

"java.util.regex.Pattern \X and \b{g} use outdated grapheme classifications
for U+11720 and U+11721", open as of 2026-11-25.

**Symptom.** The Ahom vowel signs A and AA join the cluster before them:

| pattern | input | stock | patched = engine |
|---|---|---|---|
| `\X` | `a` U+11720 | `[0,3)` | `[0,1)`, `[1,3)` |
| `\X\X` | `a` U+11720 | no match | `[0,3)` |

**Root cause.** `Grapheme.getType` derives the break class from
`Character.getType`. Both code points have `General_Category = Spacing_Mark`
— they moved there from `Other_Letter` in Unicode 14.0 — but
`Grapheme_Cluster_Break = Other` in `GraphemeBreakProperty.txt`. The method
already keeps the list for this case, `isExcludedSpacingMark` (U+0E33,
U+0EB3, …): Spacing_Mark code points that are not `SpacingMark` for
segmentation. These two are missing from it, and a comment in `getType`
justifies the omission by the very category change that requires it.

**The fix (`0003`).** Add both to `isExcludedSpacingMark`; drop the comment.

**Relation to the engine.** None. The engine's tables come from
`GraphemeBreakProperty.txt`, which says `Other` for both.

## 3. JDK-8394894: a code point cut by the region end is consumed

"Issues with region bounds in regex in opaque mode", filed by Naoto Sato on
2026-10-19 out of Eddie Aftandilian's core-libs-dev question of 2026-10-17
("java.util.regex: opaque region bounds, surrogate pairs, and grapheme
clusters"); open as of 2026-11-25. The filer's words: "those inconsistencies
are not intended which need fixes or clarifications. At least for the case
in Grapheme that matches beyond the region is clearly a bug." The issue is
wider than this section; this section is the two halves the jur lane met.

**Symptom.** A region whose end cuts a surrogate pair. The unquantified
atoms refuse the cut code point, because it does not fit inside `to`. Two
consumers do not refuse it:

| pattern | input, region | stock | patched = engine |
|---|---|---|---|
| `.` | U+1F600, `[0,1)` | no match | no match |
| `\p{Cs}` | same | no match | no match |
| `(?:\p{Cs})*` | same | `[0,0)`, `[1,1)` | same |
| `.*` | same | `[0,1)`, `[1,1)` | `[0,0)`, `[1,1)` |
| `\p{Cs}*` | same | `[0,1)`, `[1,1)` | `[0,0)`, `[1,1)` |
| `\X` | U+1F600 `x`, `[0,1)` | `[0,2)`, `hitEnd()` false | no match, `hitEnd()` true |
| `[^x]+` | `ab` U+1D504 `cd`, `[2,3)` | `[2,3)` | no match |

**Root cause.** Two nodes.

- `Pattern$XGrapheme.match` hands the scan's result straight on:

  ```java
  i = Grapheme.nextBoundary(seq, i, matcher.to);
  return next.match(matcher, i, seq);
  ```

  `nextBoundary` stops at `limit`, but it reads the code point at its
  cursor before comparing: `codePointAt` pairs the high surrogate at
  `limit - 1` with the low one outside. A cluster whose last code point
  straddles the region end therefore ends at `to + 1`, and the match ends
  outside the region. This is the "clearly a bug" case.
- `CharPropertyGreedy.match` — a greedy `*`, `+` or `{n,}` over a bare
  character property, which is what `.*`, `\p{Cs}*` and `[^x]+` compile to —
  substitutes the lone `char` when the code point does not fit:

  ```java
  if (i + len > to) {
      // the region cut off the high half of a surrogate pair
      matcher.hitEnd = true;
      ch = seq.charAt(i);
      len = 1;
  }
  ```

  and consumes the high half as a unit. The same atom unquantified, and the
  same quantifier over a group (`(?:\p{Cs})*`, a `Curly`), read the full
  code point and stop. `\p{Cs}*` and `(?:\p{Cs})*` are the same language and
  disagree.

**The fix (`0004`).** `XGrapheme` passes the position on only if it is
within `to`, and otherwise fails as it does at the region end.
`CharPropertyGreedy` stops its loop at a code point that does not fit, which
is what its backing-off side already assumed.

The second hunk answers one of the issue's open questions, not the "clearly
a bug" case: upstream could instead adopt ICU's reading, where the exposed
high half is a unit that matches inside the region (`[0,1)`). The patch takes
the rule the JDK's own unquantified nodes already apply — the whole code
point has to fit — because it is the one the engine has served since the
region landing (2026-11-13). If upstream decides otherwise, the oracle patch
and the engine follow.

**Relation to the engine.** The engine already serves the patched reading
(the cut-pair rule of the region seam). One patched-JDK behaviour is still
missing from it. Input `a` U+1F468 U+1F3FB `x` (the cluster is `[1,5)`),
pattern `\X`:

| region | stock | patched | engine |
|---|---|---|---|
| `[0,2)` — cuts the pair | `[0,1)`, `[1,3)` | `[0,1)` | `[0,1)` |
| `[0,3)` — ends inside the cluster | `[0,1)`, `[1,3)` | `[0,1)`, `[1,3)` | `[0,1)`, `[1,3)` |
| `[0,4)` — cuts the skin tone's pair | `[0,1)`, `[1,5)` | `[0,1)`, `[2,3)` | `[0,1)`, `[1,3)` |

When the cut code point starts inside the cluster, the patched JDK fails the
cluster whole and the exposed low half then matches alone; the engine
matches the part of the cluster that lies inside the region. That is step
E7 of the triage. In the [slice re-run](#the-slice-re-run) it is three
records — under the stock oracle the same three were this bug's `\X` half.

## 4. `master` joins a leading linker under GB9c (no issue yet)

Not in 26.0.2. On `master`, `Grapheme.nextBoundary` triggers the GB9c
lookahead on a linker alone (`IndicConjunctBreak.isLinker(ch0)`), and the
lookahead is "Linker Extend* × Consonant" — nothing requires an
`InCB=Consonant` before the linker any more. UAX #29 GB9c does:

```
Consonant (Extend | Linker)* Linker (Extend | Linker)* × Consonant
```

and its conformance test carries `÷ 094D ÷ 0915 ÷`.

Measured with `master`'s `Grapheme.java` compiled and run on JDK 26:

| input | 26.0.2 boundaries | `master` boundaries |
|---|---|---|
| U+094D U+0915 (linker, consonant) | 0, 1, 2 | 0, 2 |
| `a` U+094D U+0915 | 0, 2, 3 | 0, 3 |
| U+0915 U+094D U+0915 (consonant, linker, consonant) | 0, 3 | 0, 3 |

Unreleased (28 dev), so there is nothing to patch in a 26.0.2 oracle.
Recorded, to be reported once the change is in a public build. The GB11
hunk of the same file is to be backported (next section); this hunk must
not be.

## JDK-8393247 GB11, fixed upstream, backported as 0005

"Pattern \X and \b{g} handling of UAX #29 GB11", fixed on `master` by
`a49fd279e566` (Naoto Sato, reviewed by Justin Lu, integrated 2026-10-07).

26.0.2's `Grapheme.nextBoundary` never updates its GB11 state — the update
sits in a branch that cannot run. So a ZWJ joins the pictograph after it
whatever precedes it: `\X` on U+1F44D ZWJ ZWJ U+1F44D is one cluster
(`0 6`), where GB11 — `ExtPict Extend* ZWJ × ExtPict` — breaks after the
first ZWJ (`0 4 6`, which `master` gives). The engine follows the standard.

The oracle's `0005` is the functional hunk of the upstream fix, rebased on
the vendored file. It shipped with the engine's classifier port
(2026-12-01), not before, because of a second shape: U+1F44D U+09BE ZWJ
U+1F44D is one cluster for the stock 26.0.2, and was for the engine while
it read U+09BE off the tables as `Extend`. On the JDK's reading U+09BE is
`SpacingMark`, so the ZWJ is in no GB11 context and the cluster breaks
after it (`0 4 6`) — what `master` gives and what the engine gives since
the port. Backported alone, the patch would have turned that parity into a
divergence; with the port, oracle and engine agree on both shapes.

## The engine's reading

Since 2026-12-01 the jur facade's `\X` and `\b{g}` read the break classes
the way the JDK does (`JdkGraphemeBreak`, the default provider's `gcb.*`
tables): every unassigned code point but U+0378 and every surrogate is
`Control`, a `Spacing_Mark` is `SpacingMark` where the data file says
`Extend`, and U+11720 and U+11721 stay `Other` — the one place the engine
keeps its own answer (bug 2 above). The class sets are a census over all
code points on the running JDK, and `JdkGraphemeBreakCensusTest` pins them
against the JDK's own classifier: 1 114 110 of 1 114 112 code points
agree; the two are the difference by decision. The pinned-table providers
keep the normative tables.

## The oracle

- **What is patched.** `0001` — JDK-8381696, the exact restore of capture
  positions (as before; [its record](jdk-8381696-restart-tag-leak-fix.md)).
  `0002`, `0003`, `0004` — the three bugs above. `0005` — JDK-8393247,
  below.
- **Base.** The vendored archive now carries three files from the
  `jdk-26.0.2-ga` tag: `Pattern.java`, `Matcher.java` (as before) and
  `jdk/internal/util/regex/Grapheme.java`, byte-identical to the tag.
- **Build.** `build-patched.sh` compiles the three files and ends with a
  probe that checks one canonical case per patch. A build with any patch
  missing fails and names the patch.
- **Retirement signal.** `JurOracleGraphemeBugsTest` (the parity suite, on
  the stock JDK) asserts that each bug's canonical cases still show the
  bug. It fails the day the test JDK carries a fix: delete the case then,
  and the oracle's patch with it once the vendored base moves past that JDK.
- **Battery pins.** `JurApiParityTest` holds the engine to the patched
  reading where the stock JDK disagrees, both tiers: `(?:\b{g}a)+` in
  `graphemeBoundaryMirrorsTheJdk`, and `[^x]+` at a cut pair in
  `regionsCuttingSurrogatePairsMirrorTheOracle`.
- **The fuzzer.** The patched build is the jur lane's default oracle
  (`-Pfuzz.pristineJur=true` for the stock one), so the lane compares the
  engine with the fixed behaviour. Two of its classifications existed only
  for these bugs and are gone: the region axis's cut-pair skip (those cells
  compare hard now, at parity) and the "documented divergence" reading of
  the quantified `\b{g}`. `oracle-threw` stays as the backtracker
  `StackOverflowError`'s class; recording the exception class is the next
  harness step (H3).

## The slice re-run

The triage's 15-minute slice, same seed base, re-run on 2026-11-29 with
this oracle (and with E6 in the engine and the cut-pair skip deleted):

| kind | triage run | re-run |
|---|---:|---:|
| cases | ≥ 1 122 075 | 1 271 940 |
| `oracle-threw` | 120 | 0 |
| `RESULT_MISMATCH` | 356 | 209: F1 142, F2 67, F5 0 |
| `REGION_MISMATCH` | 238 | 209: F3 176, E7 3, F1 23, F2 7 |
| `HANG_ENGINE` | 12 | 12 |
| `BUDGET_REJECT` | 1 048 | 1 224 |
| `graphemes-unsupported` skip | 120 | 120 |
| `JURLANE_GUARD` | 120 | 120 |

Records are breadcrumbs (at most 8 per signature per chunk), so this
compares record counts, as the triage page does; F1–F5 are its sections.
The two JDK classes are gone: no exception record, and no record pairs a
quantified atom with a `\b{g}`. Every remaining mismatch record carries
`\X` or `\b{g}` and is one of the engine's open items, both tiers
agreeing on each: F1 (two or more `\X`), F2 (the classifier's reading of
lone surrogates — in the text, or reached by the `find(len/2)` restart
landing on a low half), F3 (`\b{g}` under a region). Seven region records
have a region end that cuts a pair; replayed on all three
implementations, four are F3's base pair and three are E7.

## How the upstream state was checked

On 2026-11-29, against `openjdk/jdk` `master` at `4824e3516809`:

- `Matcher.java` is byte-identical to 26.0.2, so `GraphemeBound` still reads
  `matcher.last`.
- `Pattern.java` differs in three lines (the copyright year and two
  `String.codePointCount()` calls), none in `GraphemeBound`, `XGrapheme` or
  `CharPropertyGreedy`.
- `Grapheme.java` differs (Unicode 18.0, the GB11 fix, the GB9c rework), but
  `getType` still returns `SPACINGMARK` for U+11720 and U+11721 and
  `nextBoundary` still reads before it guards.
- The four patches applied to a copy of `master`'s sources: 42 of 45 hunks
  exactly; `0003`'s two with a 6-line offset; `0002`'s `Grapheme.java` hunk
  with one line of fuzz, because its last context line is a comment
  `master` reworded. No hunk fails. Against the 26.0.2 tag all 45 are exact.
  `master`'s `Pattern.java` needs a `String.codePointCount()` that JDK 26
  does not have, so that copy was not compiled; the GB9c table above comes
  from `master`'s `Grapheme.java` alone.
- The issue tracker refused automated reads that day. Titles and states are
  as recorded on 2026-11-25 and as quoted in the two mailing-list threads;
  re-check before filing.

## Report-ready text

Each block is a comment to add to the open issue, or the body of a new one.
The snippets assume `import java.util.regex.Pattern;`. The patches are in
[`vendor/jdk-regex-jemmix/patches/`](../vendor/jdk-regex-jemmix/patches/),
generated against 26.0.2; for `master` the `Grapheme.java` hunk of `0002`
needs its last context line updated (see above).

### JDK-8396961 (comment on the issue)

```java
// The same root cause without the exception: \b{g} takes its scan origin
// from matcher.last, which the quantifier nodes use as position scratch.
Pattern.compile("(?:\\b{g}a)+").matcher("aa").find(); // [0,1); \b{g}a\b{g}a gives [0,2)
Pattern.compile("\\X?\\b{g}").matcher("ab");          // [0,0) [1,2) [2,2): false at 0..1, true inside "ab"
Pattern.compile("a?\\b{g}").matcher("aZ");            // [0,0) [1,1) [2,2)
// One step further, when the stale value is the text length:
Pattern.compile("\\X*\\b{g}9").matcher("a9").find();  // StringIndexOutOfBoundsException
Pattern.compile(".?\\b{g}b").matcher("ab").find();    // same (matches() is the issue's false)
Pattern.compile("\\b{g}\\X*z").matcher("aa").find();  // same
```

Root cause: `Pattern$GraphemeBound.match` reads `matcher.last` as the
origin of its forward scan; `Ques`, `Curly` and `Loop` use that field as
position scratch, so the origin depends on the quantifiers around the
boundary, or is stale from a failed attempt. When it equals the text
length, `Grapheme.nextBoundary` calls `codePointAt` before comparing `off`
with `limit` and throws.

Suggested fix (tested on 26.0.2): keep the origin in its own field — 0
after `reset()`, the match end after each successful match — and have
`nextBoundary` return `limit` at once when `off == limit`. Patch: `0002`.

### JDK-8394801 (comment on the issue)

```java
Pattern.compile("\\X").matcher("a\uD805\uDF20").find(); // true, [0,3) — expected [0,1)
```

U+11720 and U+11721 are `Grapheme_Cluster_Break = Other`
(`GraphemeBreakProperty.txt`) though `General_Category = Spacing_Mark`, so
GB9a does not join them. Suggested fix: add both to
`Grapheme.isExcludedSpacingMark`, next to U+0E33 and U+0EB3, and drop the
comment in `getType` that explains why they are absent. Patch: `0003`.

### JDK-8394894 (comment on the issue)

```java
// U+1F600 = \uD83D\uDE00; the region end cuts the pair.
Pattern.compile("\\X").matcher("\uD83D\uDE00x").region(0, 1).find(); // true, [0,2): beyond the region
Pattern.compile(".*").matcher("\uD83D\uDE00").region(0, 1);          // [0,1): the lone high half as a unit
Pattern.compile("\\p{Cs}*").matcher("\uD83D\uDE00").region(0, 1);    // [0,1)
Pattern.compile("(?:\\p{Cs})*").matcher("\uD83D\uDE00").region(0, 1);// [0,0): same language, group-quantified
```

Two nodes. `XGrapheme` passes the result of `Grapheme.nextBoundary(seq, i,
matcher.to)` on unchecked; the scan reads the code point at its cursor
before comparing with `limit`, so a cluster whose last code point is cut
ends at `to + 1`. `CharPropertyGreedy` substitutes `seq.charAt(i)` when
`i + len > to` and consumes the cut high half as a unit, where the
unquantified property and a `Curly` over the same property stop.

Suggested fix (tested on 26.0.2): `XGrapheme` proceeds only if the scanned
end is `<= matcher.to`, else fails as at the region end;
`CharPropertyGreedy` breaks its loop at a code point that does not fit.
Patch: `0004`. The `XGrapheme` half is the clearly unintended one; the
greedy-loop half picks the unquantified rule for one of the open questions.

### New issue: GB9c on `master`

Title: `Pattern \X and \b{g}: GB9c joins a linker with no consonant before it`.

Body: on `openjdk/jdk` `master` at `4824e3516809`, `\X` and `\b{g}` treat
U+094D U+0915 (virama, ka) as one cluster, and `a` U+094D U+0915 likewise.
UAX #29 GB9c requires `InCB=Consonant` before the linker; the conformance
test has `÷ 094D ÷ 0915 ÷`. 26.0.2 is conformant. Cause: `nextBoundary`
now runs `checkIndicConjunctBreak` whenever the code point is a linker, and
that method only looks forward ("Linker Extend* × Consonant").

## Limits

The patches are verified by the build probe, the differential fuzzer and
the battery — no JDK test suite was run against them. The `master` check is
a source comparison plus one class compiled and run on JDK 26; `master`
itself was not built.
