# The JDK's own regex tests against the jur facade — the first triage

Status: **wired, 2027-01-01**. OpenJDK's `java.util.regex` test classes,
compiled against the jur facade (`io.github.jemmix.tdfa.Pattern` /
`PatternMatcher`) and run by `:tests:parity:jdk-suite`. This is the first
time the suite has run against the engine; this page is the triage of what
it found.

> **Read the counts first.** At the wiring (2027-01-01) the suite's 931
> test cases split **890 pass, 41 fail**; the 41 fell under **39 ledger
> entries**: **11 engine bugs** (a wrong answer, or invalid syntax
> accepted), **16 API gaps**, **11 by-design refusals**, **1 JDK bug** the
> test pins. A non-fail-fast sweep of the three corpus files counted **266
> of its 866 cases divergent** (132 wrong answers, 134 rejections) on this
> lane. Until that day none of this was measured.
>
> **Fixes, as they land** (the ledger and the tests are the source of
> truth; this line is a index):
>
> - **G1 fixed** — nested classes and `&&`. Corpus: 132 wrong answers →
>   3 (the remaining three are G6's lenient `{…}`). Pinned by
>   `NestedClassTest`, 127 cells on both tiers against the live JDK.
> - **G7 fixed** — escaped literals fold under `(?i)`. `CaseFoldingTest`:
>   5 884 errors → 4 (G8's). Pinned by `EscapedLiteralFoldTest`, 270 cells
>   on both tiers against the live JDK.
> - **G5 fixed** — java's `\0` octal escape (`octalTest` passes).
> - **G6 fixed** — the lenient parser (braces, stacked quantifiers,
>   ampersand runs, the leading `]` range). `BraceGrammarTest` 1 626 cells.
>   Its probe filed G14.
> - **A1 fixed** — the `\p{…}` names, resolved as java resolves them
>   (236 spellings, whole-space sweep, 0 divergences). Five tests pass; it
>   filed A13.
> - **G2 fixed** — the find() protocol (resume origin, bump-out state).
>   `findFromTest` passes; `FindProtocolTest` pins the scripts. Its probe
>   filed G9–G11.
> - **G3 fixed** — the `CANON_EQ` class crash. Its probe filed G12;
>   `ceTest` stays pinned, on a G12 cell.
> - **G9 + G10 fixed** — `hitEnd`/`requireEnd` answer for the last executed
>   search across `reset()`/`reset(input)`/`region()` (which used to
>   throw). `FindProtocolTest` 76 cells; the random-sequence probe is at
>   0 divergences over 4 seeds x both backends once G11's message landed.
> - **G11 fixed** — the matcher's exception texts are java's verbatim.
> - **G8 fixed** — a contiguous fold orbit is read as ranges.
>   `CaseFoldingTest`: 4 → 0, green. Pinned by `ClassMemberOrbitTest`, 144
>   cells on both tiers against the live JDK; 37 056 cells (every cased
>   code point as a single-member class) agree with the JDK.

## What runs

`vendor/archives/openjdk-regex-eb7d9a9b6149e539ca2d954552ce1ea2cb9e6923.tar.gz`
— `openjdk/jdk` at `eb7d9a9b61`: `test/jdk/java/util/regex` plus the two
test-lib files the tests import (`jdk.test.lib.RandomFactory`,
`UCDFiles`) and the four UCD data files they read
(`GraphemeBreakTest.txt`, `GraphemeBreakProperty.txt`, `CaseFolding.txt`,
`emoji-data.txt`). `:prepareVendor` copies the sources and applies
`vendor/patches/openjdk-regex/`:

- `01-facade-types.patch` — the mechanical retarget. `java.util.regex.
  Pattern` → the facade `Pattern`, `Matcher` → `PatternMatcher`,
  `PatternSyntaxException` → the core parser's.
  `java.util.regex.MatchResult` stays: the facade's snapshot implements
  that very interface.
- `02-surface-gaps.patch` — the edits the suite does not compile or finish
  without. Each is tagged `[tdfa]` in the source and is itself a finding
  (see [the compile-time gaps](#the-compile-time-gaps)): five `null` casts
  (A9), one generic type (A10), two `usePattern` casts (A11), one dropped
  Scanner block (D4), two strided code-point sweeps (H1).

The directory is `regex` upstream; the archive used to carry it as
`Regex/`, a macOS case-fold of the original packaging that would have
broken `refresh` on a case-sensitive machine. Content is byte-identical.

| Class | Framework | Runs |
|---|---|---|
| `RegExTest` | TestNG | yes — 125 methods + the 681-row `grapheme` data provider |
| `ImmutableMatchResultTest`, `CaseFoldingTest`, `SplitWithDelimitersTest` | JUnit | yes |
| `NamedGroupsTests` | `@run main` | yes, through `JdkMainSuiteTest` |
| `POSIX_ASCII`, `POSIX_Unicode` | — | compile only — constant tables nothing in the suite references |
| `PatternStreamTest` | TestNG | **not run**: needs the `java.util.stream` bootlib test framework (~5 000 lines) on the boot class path |
| `NegativeArraySize` | TestNG | **not run**: 5 GB heap, asserts an `OutOfMemoryError` from the JDK's compiler |
| `whitebox/GraphemeTest` | TestNG | **not run**: tests `jdk.internal.util.regex.Grapheme`, the JDK's own class |

Not reachable by any standalone facade: `java.util.Scanner.hasNext(Pattern)`
and friends bind `java.util.regex.Pattern` by type.

## How it gates

Two kinds of task, one ledger — `tests/parity/jdk-suite/known-gaps.txt`.

- **Gates** (`testTestNg`, `testTestNgOnVm`, `test`, `testOnVm`) run
  everything except the ledger, on both backends. Any failure is a new
  finding. **Any skipped test fails the gate too**: a TestNG data provider
  that throws skips its method without failing it, which is a green run
  over a test that never executed (the first run here skipped `grapheme`
  this way, behind an empty UCD directory).
- **Ledgers** (`knownGapLedgerTestNg`, `knownGapLedger`) run *only* the
  ledger and fail unless every entry still fails with its recorded
  signature — *every* failure of a pinned method, so a second
  data-provider row failing a new way is caught too. A line that now
  passes, fails for another reason, or ran no test at all breaks the
  build — a pin can neither go stale nor hide a regression. Verified by
  breaking it each way: dropping a line turns its gate red; a passing,
  misspelled or re-signed entry is rejected.

Six of the 39 entries are whole methods that stop at their first assertion
(`process*TestCases`), so a ledger line can stand for many divergences —
hence the corpus sweep below.

Reproducibility: `RegExTest` is `@key randomness`. The seed is a task
input, `20260101` by default (`-PjdkSuite.seed=` replays a run). Five
seeds (1, −1, 987654321, 20251231, 424242) give the identical 36 failures
with identical signatures. Each method has a 120 s time-out.

## G — engine bugs

Wrong answers, or invalid syntax accepted. All reproduce on both backends.

### G1 — nested character classes and class-group operands in `&&` — FIXED

> Fixed 2027-01-01. On the JDK grammar a `[` inside a class now opens a
> nested class (`Ast.ClassExpr.Nested`) and `&&` intersects the operands
> (`ClassExpr.intersect`); `[[:alpha:]]` reads as java does (a nested
> class of those characters), POSIX bracket expressions stay with the re2j
> lane, and `[&&]` rejects as java's "Bad class syntax". An empty operand
> is dropped, not intersected as empty. `RejectCatalogTest`'s
> `[[:foo:]]` row moved to the re2j lane. The re2j lane's reading is
> unchanged.

Before the fix `parseClass` stopped at the first `]`; a nested `[...]` was
read as the three characters `[`, `…`, and the class was closed early, and
`&&` was two literal ampersands. **132 of the corpus's 866 cases gave a
wrong answer** — every wrong answer in the corpus.

```
[a[b]]        on "b"     jdk true   tdfa false
[^a[bc]]      on "d"     jdk true   tdfa false
[\w&&[^a]]    on "b"     jdk true   tdfa false
[あ-い&&ぅ-ぇ]  on "あ"    jdk false  tdfa true     (disjoint operands!)
```

Silent: nothing is rejected, the answer is just wrong. The re2j lane
shares the parser and reads these the same way — re2j has no nested
classes — which is why `JdkRegressionCorpusTest` reports these lines as
"jur-only syntax, informational" and stays green: it gates the **re2j
reading**, re2j agreeing with tdfa. On the jur facade that framing does
not hold; these are 132 divergences from `java.util.regex`.

Was the ledger's `processTestCases`, `processBMPTestCases`,
`processSupplementaryTestCases`, `charClassTest`; the first three still
stop in the corpus, now on A1's rejected `\p{…}` names.

### G2 — `find()` after a failed `find()` can succeed again — FIXED

> Fixed 2027-01-01, with two neighbours the fix's own probe found in the
> same protocol. java's `find()` starts from its `last`, which only a
> SUCCESS writes: a failed search leaves it, so the next `find()` resumes
> at the last match's end and fails again — in `Matcher.find()` and in the
> generated shells' inlined copy. A `find()` that bumps past the end after
> an empty match (java's `nextSearchIndex == first` bump) returns false
> and leaves the previous match current — `hasMatch()` true,
> `start()`/`end()` as they were, `group()` null — where it used to clear
> it, which let the NEXT `find()` match the same empty match again.
> Pinned by `FindProtocolTest`, 23 scripts x both tiers against the live
> JDK; a 3 000-trial random-sequence probe over
> find/matches/lookingAt/reset/region went from every trial diverging to
> 10, all of them G9–G11 below.

```
Pattern.compile("\\$0").matcher("This is 40 $0 message.")
jdk:  find() true, find() false, find() false
tdfa: find() true, find() false, find() TRUE
```

Was the ledger's `findFromTest` (JDK-4945394).

### G9 — `hitEnd`/`requireEnd` were re-derived from cleared state — FIXED

> Fixed 2027-01-01, together with G10. java's flags belong to the last
> EXECUTED search: its `reset()` does not touch them (after `reset()`,
> `reset(input)` or `region()` they still answer for the search before),
> and a matcher that never searched answers false. Ours re-derived them
> cold from live matcher state, which a reset had just cleared. `reset()`
> now keeps the last executed search's probe inputs (and its text —
> `reset(input)` swaps the input first) until another search executes;
> the shells mark execution in their inlined operations. Pinned by
> `FindProtocolTest` (76 cells).

```
"a*" on "aa": find(), find(), reset()
jdk before and after the fix: hitEnd=false
tdfa before:               hitEnd=true
```

(An earlier draft of this entry said java's `reset()` clears the flags.
It does not: for `$` over "ab\n" java answers `true/true` across a
`reset(input)` to other text.)

### G10 — `hitEnd()` after a `region()` threw — FIXED

> Fixed 2027-01-01. The same probe, run at the reset match's start of −1:
> `"\b"` on "12 a", iterate to exhaustion, `region(3, 4)`, `hitEnd()` →
> `StringIndexOutOfBoundsException: Index -1 out of bounds for length 4`
> (java: true). G9's kept inputs close it.

### G11 — `find(n)` out-of-range message — FIXED

> Fixed 2027-01-01. The matcher's exception texts are java's verbatim:
> `find(n)`'s "Illegal start index", `region()`'s "start"/"end"/"start >
> end", "No match found" before a match (was "perhaps no match
> attempted"), "No group N" for a group the pattern does not have, "No
> group with name<x>". Pinned by `MatcherMessagesTest` against the live
> JDK. (A3, the PatternSyntaxException texts, is the rest of the family.)

### G3 — `CANON_EQ` over a class holding composed characters throws — FIXED

> Fixed 2027-01-01. `rewriteCanonEq` pulled the expanding members out of
> a COPY of the class's item list while indexing it with the original
> positions; the second expanding member indexed past the end. Pinned by
> `CanonEqClassTest`, 18 cells on both tiers against the live JDK. The
> ledger's `ceTest` gets past the crash now and stops further on, at a
> G12 cell — re-pinned there.
>
> **Its probe found G12** (below): 725–859 divergent cells per 80 000 in
> random `CANON_EQ` classes — java normalizes class CONTENT in ways this
> engine does not.

`Pattern.compile("test[abc\u00e5def\u00e0]", CANON_EQ).matcher("test\u00e5").find()`
→ `IndexOutOfBoundsException: toIndex = 8` (jdk: true). Was the ledger's
`ceTest`; that test is pinned on a G12 cell now.

### G4 — `\X` truncates a ZWJ sequence that carries emoji modifiers

```
\Input  👨\u200d🏾\u200d👩🏾\u200d👦A      (U+1F468 200D 1F3FE 200D 1F469 1F3FE 200D 1F466 0041)
\X     jdk: 👨‍🏾‍👩🏾‍👦   tdfa: 👨‍🏾‍
```

One row of `GraphemeBreakTest.txt` (the family with skin-tone modifiers);
the other 680 rows agree. Ledger: `grapheme`.

### G5 — octal escape followed by a digit — FIXED

> Fixed 2026-01-02. java's `\0` is the escape's marker, then one to three
> octal digits taken greedily while the value stays ≤ 0xFF: `\0007` is 7,
> `\0077` is 63, `\0777` is `\077` then a literal `7`, `\00007` is `\0000`
> then `7`. The engine took the digits the C way (`\0007` was `\000` then
> `7`). 60 000 random `\0` escapes, 0 divergences on both backends;
> `OctalEscapeTest` 2 782 cells. The re2j lane keeps re2j's reading.

Before the fix:

`\0007` on `"\u0007"`: jdk true, tdfa false. (`\007`, `\07`, `\040` agreed.)
Was the ledger's `octalTest`.

### G6 — the lenient parser: what the JDK rejects compiles — FIXED

> Fixed 2026-01-02. On the JDK grammar the parser now reads braces,
> quantifiers and ampersands the way java does, every rule live-JDK probed:
>
> - **braces.** A `{` after an atom is a quantifier or an error
>   (`.{}`, `.{x}`, `.{,}`, `.{,3}`, `.{2,1}`, `a{^InGreek}` reject). A
>   quantifier-shaped `{` with nothing to repeat quantifies the EMPTY atom
>   (`{2}` and `{2,3}` match the empty string; `{2,3}}` is the text
>   `{2,3}`); any other brace there is an error (`{a}`, `{2x}`, `{2&}`,
>   `{2`). Under `(?x)` whitespace may surround the comma, nowhere else.
> - **stacked quantifiers.** A counted closure after a quantified atom
>   quantifies an EMPTY atom, not the quantified one: `a{2}{3}` is
>   `a{2}(?:){3}` and matches `"aa"`, `(ab){2}{2}` matches `"abab"`.
> - **`(?i)*`** is an error (a quantifier after a flags-only group);
>   `(?s){2}` is not. A possessive `+` follows the quantifier only:
>   `a{2}?+`, `a*?+` reject (the parser used to read them as lazy
>   possessives).
> - **`\p{^X}`** is not java's spelling (it has no inner negation;
>   `\P{X}` is its). Kept as the engine's extension — the re2j lineage's
>   spelling, like `\p{Any}` and bare script names, and already pinned as
>   an accept-divergence by `CharClassParityTest`.
> - **the leading `]` of a class opens a range**: `[]-x]` is `]`–`x` (it
>   used to be the four characters `]`, `-`, `x`).
> - **ampersands.** One, or an odd number of three or more, is a literal
>   `&` and no operator (`[a&&&b]` is `{a, &, b}`); an even number is `&&`
>   operators back to back, empty operands in between. Only `[&&a]` may
>   lead with ampersands. An empty operand is an error after an operand
>   that mixes wider members with single characters below U+0100
>   (`[\w a&&]`, `[a-cd&&]`, the JDK's own `[˜\H +F&&]`), and after a
>   dropped intersection every empty operand and further odd run is
>   (`[A&&&b&&]`, `[A&&&b&&&c]`).
>
> Evidence: `BraceGrammarTest` — 1 626 cells against the live JDK, both
> tiers; the exhaustive `&`-alphabet table over single-character members
> (20 000 classes), 0 divergences; a random fuzz over brace/quantifier/
> ampersand tokens, 320 000 patterns, 0 acceptance and 0 match divergences
> on both backends. The re2j lane keeps its readings (an invalid brace is a
> literal there; a stacked closure is a nested repetition).
>
> **Residual, filed as G14:** the same fuzz with property, range and
> nested-class members mixed into empty operands. `[[:alpha:]]` was fixed
> with G1.

Before the fix:

```
[˜\H +F&&]   jdk: PatternSyntaxException (Bad intersection)   tdfa: compiles, matches "x"
.{}  .{x}  .{.}  .{,}  .{-1}   jdk: PatternSyntaxException (Illegal repetition)   tdfa: literal braces
a{^InGreek}  corpus expects `error`                             tdfa: compiles, no match
```

The ledger's `badIntersectionSyntax` and `illegalRepetitionRange` reject
as java does now and stop on the message texts (A3's family).

### G14 — `&&` with an empty operand beside property, range or nested members

java's answer depends on its internal node types, not on a rule I could
state: over classes built from `a b & && \w [c] x-y &&&` (length ≤ 5,
20 000 random), **894 diverge** — 145 of them without any empty operand.
Reproducers:

```
[\w\W&&]     java: empty        ours: everything
[\H\w&&]     java: keeps \w     ours: \H ∪ \w
[&&\w&&]     java: \w           ours: \w ∪ &  …  [\w&&&&a] java: error
```

The single-character slice is exact (G6). Open; the generator is the
alphabet above with the `a`,`b` membership probe.

### G7 — under `(?i)`, an escaped literal does not fold — FIXED

> Fixed 2027-01-01: every escape path funnels through `literalAtom`, which
> now yields the folded atom under `(?i)`. With it, an identity escape of
> a supplementary character (`\𐐀`) is read as one code point — it used
> to lose the low surrogate. The re2j lane follows (its oracle folds
> escapes too; `MeaningResolutionTest` had pinned the old reading as
> "pre-existing").

```
(?i)\u0041    on "a"    jdk true   tdfa false
(?i)\x41      on "a"    jdk true   tdfa false
(?i)A         on "a"    both true
(?i)[\u0041]  on "a"    both true     (the class path folds)
```

A `\uXXXX` or `\xHH` escape takes a path that yields a plain literal atom,
not the folded one a raw character gets. `CaseFoldingTest` writes every
code point as an escape, so **5 880 of its 5 884 errors are this one gap**
(3 024 distinct pairs, in its slice form). Checked pair by pair: with the
raw character in place of the escape, the engine folds all 3 024 correctly
— `ß`/`ẞ`, `ς`/`σ`, `Ω`/`U+2126`, `İ`/`i` included. The full CaseFolding
reading of `(?iu)` (JDK-8360459) is therefore **already right** for raw
literals; an earlier draft of this page called it missing, from a probe
that had used the escaped spelling.

### G8 — a single-member class misses the titlecase partner under `(?iu)` — FIXED

> Fixed 2027-01-01. The fold universe answers an orbit as flattened lo/hi
> RANGES; `Resolve.addOrbit` read it as a list of singletons, so an orbit
> that is one contiguous run kept only its two ends. Every other orbit is
> made of one-point ranges, which is why only the digraph triples were
> wrong. On the re2j lane the same misreading cost the same 8 cells (the
> lane's documented Cyrillic divergence is untouched: 819 cells before and
> after).

```
(?iu)[ǆ]     on "ǅ" (U+01C5)   jdk true   tdfa false
(?iu)ǆ       on "ǅ"            both true
(?iu)[ǆ-ǆ]   on "ǅ"            both true
```

Same for `[ǈ]` `[ǌ]` `[ǲ]` → U+01C8, U+01CB, U+01F2: the four digraph
triples whose titlecase member the single-member class does not reach. The
other 4 errors of `CaseFoldingTest`. With G7 and G8 fixed the test is green.

### G12 — `CANON_EQ`: java's class-content normalization is not implemented

A random differential over `CANON_EQ` classes built from composable
characters (NFC and NFD spellings of Å, é, Ω, ý…, with and without
written ranges), inputs in both spellings — **859 divergent cells per
80 000; 725 with no written range at all**. Examples:

```
[\u030Af\u2126]   on U+03A9 (Ω)    jdk true   tdfa false
[\u030Af\u2126]   on U+2126 (Ω)    jdk false  tdfa true
[f-\u2126]         on "Å"          jdk true   tdfa false
[\u2126a1-1]       on U+2126        jdk false  tdfa true
```

java normalizes the pattern's class content (endpoints and members to
their decomposed spellings, and — when a range spans combining marks —
matches the composed sequences too); the engine expands each single
member to its spellings and leaves ranges as written. A feature-sized
gap, open; the ledger's `ceTest` is pinned on its first G12 cell.

## A — API gaps

The surface the tests bind to is missing or shaped differently.

### A1 — `\p{…}` names — FIXED

> Fixed 2027-01-01. The JDK-reading provider now resolves the names the way
> java does (every rule live-JDK probed):
>
> - **bare**: the POSIX family (exact-case, ASCII tables), the category
>   codes and containers (incl. `LC`), `L1` (= `[\x00-\xFF]`), the
>   `prop=value` forms (`gc=`/`general_category=`, `sc=`/`Script=`,
>   `blk=`/`Block=`; property names any case, values exact), the eighteen
>   `javaXxx` classes;
> - **`Is`**: the POSIX family read by java's predicates — Unicode where
>   java has one (`IsLower` is Unicode lowercase, `IsAlpha` alphabetic,
>   `IsAlnum` alphabetic ∪ Nd, `IsPunct` the P categories, `IsDigit` Nd,
>   `IsSpace` the White_Space list, `IsCntrl` Cc, `IsXDigit` ASCII hex plus
>   the fullwidth hex digits…), ASCII otherwise — plus the category codes,
>   scripts (name or four-letter code) and the binary properties, all
>   matched with separators squeezed out and in any case (`IsSPACE`,
>   `IsWhiteSpace`, `IsNoncharacterCodePoint` resolve);
> - **`In`**: a block, any case and separators (`InGreek` is the Greek
>   block);
> - under `(?u)`/`UNICODE_CHARACTER_CLASS` the bare POSIX family takes the
>   same Unicode readings.
>
> Evidence: **236 spellings java accepts, swept over the whole code point
> space (every 4th plus the boundaries), 0 divergences on both backends**;
> `PropertyNamesTest` pins 112 names and 23 rejections against the live
> JDK. Ledger: five tests pass, the corpus's 82 rejections are gone.
>
> **A behaviour change to note:** bare `\p{Alpha}` was this engine's
> *Unicode Alphabetic* table; it is now java's ASCII `[A-Za-z]` (the
> word set's Alphabetic moved to a key no pattern spells).
>
> **Two extensions kept, pinned as such:** `\p{Any}` and bare script names
> (`\p{Greek}` — the re2j, Go, PCRE and ICU spelling; exact-case). java
> rejects both.
>
> **Filed from it, A13:** java's bare `(?i)` reading of a letter-category
> property.

Before the fix: `JdkUnicodeDataProvider.tableFor` resolved general
categories, scripts, `Any`, `Alpha` and `Join_Control`, and rejected
everything else with "unknown character class name" — **82 rejections in
the corpus sweep**. The missing families were the POSIX names, the
`Is`/`In` prefixes, the `javaXxx` classes, `L1`/`LC`, and the
`prop=value` forms.

### A13 — under bare `(?i)`, a letter-category property becomes the union of the cased categories

```
(?i)\p{Lt}{4}  on "abcd"      jdk: matches
(?i)\p{Lu}     on "é", U+01C5 jdk: matches
(?i)[a&&\p{Lt}] on "A"         jdk: matches (inside an intersection too)
```

With `CASE_INSENSITIVE` alone (no `UNICODE_CASE`) java reads
`\p{Lu}`/`\p{Ll}`/`\p{Lt}` as the union of the cased letter categories —
`\p{Nd}`, `\p{Punct}`, `\p{Cn}` are unaffected. Ours keeps the plain
category. Found when A1's pins came off (`caseInsensitivePMatch`).
Open.

### A2 — the `(?c)` flag

JDK 26's canonical-classes flag; rejected as "invalid or unsupported Perl
syntax". Ledger: `embeddedFlags`.

### A3 — `PatternSyntaxException` messages

Ours: `error parsing regexp: Parse error at index 2: unexpected end of
input (in "\\"): `\``. The JDK's: a description, `near index N`, the
pattern, a caret line. Tests assert on the text (`"Unescaped trailing
backslash"`, `"capturing group name does not start with a Latin letter"`)
and on the caret's tab compensation. Ledger: `errorMessageCaretIndentation`,
`invalidGroupName`, `unescapedBackslash`.

### A4 — `appendReplacement` with an unknown group name

`m.appendReplacement(sb, "xyz$g")` on `(abc)`: the JDK throws
`IllegalArgumentException` ("No group with name g") and appends nothing;
ours appends and throws nothing. Ledger:
`stringBufferCheckAppendException`, `stringBuilderCheckIllegalArgumentException`.

### A5 — a snapshot taken after a failed `find()`

`matcher.toMatchResult().start()` after `find()` returned false: the JDK
throws `IllegalStateException`; ours returns −1. Ledger: `toMatchResultTest2`.

### A6 — `namedGroups()` on the matcher and the result

`Matcher.namedGroups()` / `MatchResult.namedGroups()` (JDK 20) do not
exist; the default on `java.util.regex.MatchResult` throws
`UnsupportedOperationException`. `Pattern.namedGroups()` does exist.
Ledger: `JdkMainSuiteTest#namedGroupsTests` — `NamedGroupsTests` is a
`main` that stops at its first failure, so the tests after it in that
program have not run yet.

### A7 — flag bits 0x200–0x1000 are accepted

The JDK rejects every unknown flag bit; ours are the facade's extension
flags (`LONGEST_MATCH`, `FIND_ONLY`, `DISABLE_UNICODE_GROUPS`,
`MULTI_VALUED_TAGS`). By design — recorded because a drop-in user relying
on the `IllegalArgumentException` loses that guard. Ledger: `invalidFlags`.

### The compile-time gaps

Found before anything ran: the suite did not compile against the facade.

- **A8 — the exception type.** `PatternSyntaxException` is
  `io.github.jemmix.tdfa.core.parser.PatternSyntaxException`, not the
  JDK's: a `catch (java.util.regex.PatternSyntaxException)` around facade
  code does not catch. Retargeted in `01`.
- **A9 — overload ambiguity on `null`.** `Pattern.matches(regex, null)`,
  `matcher(null)`, `reset(null)`, `appendReplacement(sb, null)` are
  ambiguous between the `CharSequence`/`String` and the `byte[]`/`Function`
  twins. The JDK's are not. Worked around with casts in `02`.
- **A10 — `asMatchPredicate()` answers `Predicate<CharSequence>`.** The
  JDK's is `Predicate<String>`. Widened in `02`.
- **A11 — `usePattern` takes the core type.** `PatternMatcher.usePattern
  (TDFAPattern)`: the facade's own `Pattern` is not accepted without a
  cast. Cast in `02`.
- **A12 — `\Q…\E` inside a class is rejected.** `[ab\Qdef\E]` → "invalid
  escape sequence: \Q" (the JDK: the quoted characters). 5 corpus lines.

## D — by design

Refused loudly, never degraded. A TDFA keeps no backstack and cannot
decide these; the RE2 lineage refuses the same shapes. Listed so the count
is complete, not as work: backreferences (17 corpus lines, 5 ledger
entries), lookaround (30 corpus lines, 3 entries + 1 JUnit), an atomic
group after a variable-length construct (`groupCaptureTest`), a quantified
`\X` with a tail (`graphemeSanity`) — see
[the 2026-11-25 triage](fuzz-jur-2026-11-25.md).

## J — the JDK's bug, not ours

`surrogatePairOverlapRegion` asserts that `.+` over `region(0, 1)` of a
surrogate pair matches the cut high surrogate — the stock behavior recorded
as [JDK-8394894](jdk-grapheme-bugs.md), which the patched oracle fixes and
the engine never had. The test will fail on a JDK that fixes the bug.

## H — harness findings

### H1 — compile throughput

Two tests sweep every code point, compiling 2 × 1 114 111 and 4 × 1 114 112
patterns. Measured: **0.354 ms per compile-and-match against the JDK's
0.0028 ms — 127×**; the sweeps took over 30 minutes and ~1.9 GB of churned
classes. `02` strides both by 257 (every 257th code point; ~17 000
compiles, ~7 s). The cost is the one-minted-class-per-pattern design, not a
bug — but it is the reason the strides exist, and a user compiling many
short patterns pays it.

### H2 — the corpus, without fail-fast

`process*TestCases` stop at the first mismatch. A scratch run that collects
instead, before any fix: **266 of the corpus's 866 cases diverge** on this
lane — 31%. After G1: 137 (3 wrong answers, 134 rejections). After G6 and
A1 (2026-01-02): **0 wrong answers, 52 rejections** — 47 of them the
by-design backreference and lookaround refusals, 5 the `\Q…\E` in a class
(A12).

| | count | cause |
|---|---|---|
| wrong answer | 132 → 3 | G1 (fixed); the 3 left are G6's lenient `a{^InGreek}` |
| rejected | 82 | A1 — `\p{…}` names (`In`/`Is` prefixes, `L1`, `LC`, `ASCII`) |
| rejected | 17 | backreference |
| rejected | 16 | lookahead |
| rejected | 14 | lookbehind |
| rejected | 5 | A12 — `\Q…\E` inside a class |

## Suggested order

1. ~~**G1** — 132 silent wrong answers from one parser gap; the largest by
   far.~~ Fixed: on the JDK grammar only, so the re2j reading is untouched.
2. ~~**G7** (one atom kind) and **G8** (one class fold) — `(?i)`
   correctness, 5 884 errors between them.~~ Both fixed.
3. ~~**G2, G9, G10, G11**~~ fixed; **G3** fixed too — its probe filed
   **G12**, `CANON_EQ` class normalization (feature-sized).
4. ~~**A1**~~ fixed; **A13** — java's bare-`(?i)` reading of a category.
5. ~~**G6**~~ fixed (residual **G14**); **A3, A4, A5** — error-surface
   parity.
6. **A6, A8–A11** — surface shape; A8 is the one that can silently skip a
   caller's `catch`.
