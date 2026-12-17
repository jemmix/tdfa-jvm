# `\X` at a region end that cuts a pair — design record

Item E7 of [the 2026-11-25 triage](fuzz-jur-2026-11-25.md#engine).
Analysed 2026-12-01 against the patched oracle; **implemented 2026-12-08**
(the design decision below). Until then the fuzzer recorded these shapes
as findings (hard, never skipped): three records in the 15-minute slice.

## java's rule

Three pieces of the JDK's source pin it (26.0.2 with the oracle's `0004`):

- **`Grapheme.nextBoundary(seq, i, to)`** considers every code point that
  *starts* before `to`; it pairs a high surrogate at `to - 1` with the low
  one outside. It returns the end of the last code point that started
  before `to`.
- **`XGrapheme.match`** (patched) proceeds only if that end is at most
  `to`; otherwise it fails, setting `hitEnd`. So the atom succeeds exactly
  when the full-text cluster contains no code point that starts before
  `to` and ends after it — **a cut pair inside the cluster fails the whole
  atom**. A cut that falls on a cluster boundary truncates nothing.
- **The search restarts one unit later.** `Pattern$Start` steps its start
  index by one UTF-16 unit, so it tries the exposed low half too; `\X`
  there reads the code point *from that position* — a lone surrogate, its
  own cluster.

Which patterns get that unit-stepping `Start` rather than the
code-point-stepping `StartS` is decided at compile time
(`Pattern.compile0`, `newCharProperty`, the `\p` family): `StartS` for a
pattern with a supplementary character in its text, a lone surrogate
character, a negated property or class, or any property node that can
match beyond the BMP — `\p{Cs}`, `\W`, `[^a]` among them. `\X` is two BMP
characters and not a property node, so it gets `Start`. That is why
`\X` starts on a low half after a failed cluster and `\p{Cs}` never
does — measured, both.

## Witnesses

The patched oracle and the engine, both tiers. The end flags agree on
every row (`hitEnd` set after the iteration); only the spans differ.

| pattern | input | region | patched JDK | engine |
|---|---|---|---|---|
| `\X` | `a` U+1F468 U+1F3FB `x` | `[0,4)` — the skin tone's pair cut | `[0,1) [2,3)` | `[0,1) [1,3)` |
| `\X+` | U+1F468 U+1F3FB | `[0,3)` | `[1,2)` | `[0,2)` |
| `\X` | U+1F468 ZWJ U+1F469 | `[0,4)` — the second pictograph cut | `[1,2) [2,3)` | `[0,3)` |
| `\X` | U+1F468 ZWJ U+1F469 | `[0,5)` — cut on the cluster end | `[0,5)` | `[0,5)` |
| `\X` | `e` U+0301 `x` | `[0,2)` — a BMP mark, never cut | `[0,2)` | `[0,2)` |

The engine already starts matches inside pairs where it must — `\B` on
U+1F468 gives `[0,0) [1,1) [2,2)` on both, and `\X` under an explicit
`find()` on a low half is at parity. The whole gap is the first line of
java's rule: the engine does not fail the cluster whole.

## Why the engine differs

`\X` is the TR29 alternation over the class tables, a regular
expression. The region seam forbids any atom from consuming a code point
that straddles `to` — java's own `CharProperty` nodes work the same way —
so the cut code point is not consumable, the cluster's tail simply gives
it back, and the atom succeeds with the truncated cluster. java's
`XGrapheme` is the one node that computes its cluster on the full text
first.

Which continuations can be cut: only supplementary code points can be.
Of the classes that continue a cluster, a tail-class code point
(`Extend`, `ZWJ`, `SpacingMark` — GB9, GB9a) always continues, and an
`ExtPict` continues only in the GB11 context `ExtPict Extend* ZWJ`
immediately before it. Hangul, the regional indicators, CR/LF and the
GB9c letters are BMP; a lone control or CRLF ends its cluster regardless
of what follows (GB4, GB5).

## What does not work

- **A dead-end path in the translation.** A tail that also consumes the
  cut unit and then dies looks right, but the tail is a star with an
  optional exit: the walk backtracks past the dead end and takes the
  exit. Any such encoding needs the tail to be atomic — which is F1,
  whose fork rule landed 2026-12-06
  ([atomic-groups.md](atomic-groups.md#the-commit-on-exit-rule-the-2026-12-06-fix-of-the-first-step-defect));
  this design is now unblocked.
- **A new position predicate**, "the cluster ending here is not cut" —
  the natural encoding, exact for the tail and (with a backward scan for
  `ExtPict Extend* ZWJ`) for GB11. Inadmissible as the engine stands: the
  position-flag tables are indexed by the flags *value*
  (`TdfaCompiler.posFlagCellsOf`: "the cell index IS the posFlags
  value"), the next free bit is 32768, and the tables are
  `states × cells` with the determinizer iterating every cell. Every `\X`
  artifact — 64 or 128 cells today — would become a 32768-cell one: 256
  to 512 times the compile work and memory, straight over the compile
  budget ([F8](fuzz-jur-2026-11-25.md#f8-quantified-cluster-atoms-and-the-compile-budget)).

## Two admissible designs

The maintainer's call; either unblocks E7.

**A. Dense predicate bits per artifact.** Let `posFlagCells` be
`2^(consulted predicate bits)` instead of the next power of two above the
highest consulted bit: remap every mask at compile time (the ε gates, the
state masks, the stop table, final-ops-by-mask), have the runner's
`positionFlags` go through a canonical-to-dense table, and emit the same
in the ASM tier. E7's predicate then costs one bit — twice the cells —
and today's artifacts shrink: a `\b{g}`-only artifact from 512 cells to
128. An engine-wide change in the hottest tables; a design record of its
own. **Not taken — and not needed: E9's flag work landed without it (the
per-entry silencing, 2026-12-13).**

**B. The fork rule, plus a cut symbol.** Fix the fork rule (#215's
defect), expose the cut high half at `to - 1` as a symbol whose class is
its full code point's, and add that symbol to `\X`'s tail class. An
atomic `\X` then consumes it greedily, lands past `to`, and dies — and
the fork drops the star's exit. This is the same fork-rule fix that F1
(`\X` gives back its tail) and the possessive-quantifier bug need, so it
lands three items at once. **Taken in a hybrid form — see below.**

## The landing (2026-12-08): B's mark, plus a position-local boundary check

E1 landed the fork rule, and B's pure form was tried against it — and
found insufficient on one point: the truncated cluster's ACCEPT is
ε-immediate from the tail-star's exit. The fork's step-time give-back
drops the exit's *stepping* (which is what `(?>a+)a` needs), but the
accept lands in the kernel BEFORE any step: `\X+` on U+1F468 U+1F3FB,
region `[0,3)`, records `[0,2)` at the position-2 kernel no step-time
rule can reach. The retroactive kill (fire when iteration k+1 completes)
is one step too late: the exit's continuation accepts one step BEFORE
the completing iteration (the wall-time race the E1 record documents for
possessive loops) — and in a static DFA the fired accept cannot be
un-matched. So B alone cannot fail the cluster whole.

What landed instead keeps B's compile-time half and replaces the
runtime half with the same kind of position-local, stateless check
`\b{g}` already is:

1. **The compile-time mark** (B's "the fork drops the star's exit",
   reinterpreted): the `\X` wrap's `Ast.Atomic` carries `cutReject`; the
   fork it mints lands in `Tnfa.cutRejectForks`; the determinizer marks
   every ACCEPTING state whose accept configs carry such a fork's EXIT
   bit (the artifact's `stateMeta` bit 17 — the word already flows through
   the whole chain, and the minimizer's signature includes it so marked
   states never merge away). This is exactly the "the atom recognisable"
   machinery E9's row called for, arriving early.
2. **The position-local check** (the runner's region walk): an accept on
   a marked state at `pos < to` is real only when `pos` is a
   grapheme-cluster BOUNDARY — java's XGrapheme computes the cluster on
   the full text (pairing the cut high half with the low one outside —
   its `codePointAt` is unbounded) and fails the whole atom when the
   boundary lands past `to`. The boundary sequence from the walk's start,
   scanned forward with the limit `min(pos + 2, input.length)` (so the
   code point AT `pos` decodes whole — a cut pair reads both halves),
   from the last confirmed boundary (`gbPrev`, amortized one scan per
   accept): a cut inside the cluster, a cut AT the accept, or an accept
   before a GB11 continuation are all "not a boundary" and reject. The
   walk then dies at the cut step (the seam), the search restarts one
   unit later, and the exposed low half — CONTROL-typed in the tables,
   like the high one, which the JDK probe confirmed is what java's
   Grapheme does — is its own cluster. Non-`\X` accepts carry no mark and
   are untouched: `a?` on "a" + a cut skin tone still matches `[0,1)`.
   Refined 2026-12-15 (item 2 of the jur triage): the check now requires
   BOTH the accept mark (bit 17) and a consumed mark (bit 19 — the
   kernel has cluster code points consumed, no entry exemption),
   because bit 17 alone also fires on DOWNSTREAM accepts (the fork's
   exit bit rides the continuation) and checking those validates the
   pattern's END instead of the atom's exit — `\X.`'s [1,3) on a
   Devanagari conjunct, the dot legally consuming into the next
   cluster, was rejected as mid-cluster where java matches it (java's
   `nextBoundary` is state-FRESH from the match start). The check also
   runs in the STRING lane now: that lane carried no check at all, so
   the give-back's mid-cluster accepts (`\X\B`'s `[0,1)`) matched there
   while the region walk rejected them — the two lanes disagreed (the
   burst's SEQ_PATH cells).
3. **The scan's pair decode is input-bounded, not limit-bounded** —
   java's `Grapheme.nextBoundary` reads a high surrogate at `to - 1` with
   the low one outside, and the engine's `nextGraphemeBoundary` now pairs
   the same way (the loop is still limit-bounded; the returned boundary
   may exceed it). This fixed the `\X\b{g}` composition too: the
   boundary's own scan was reading the cut high as a lone control and
   reporting a false break.
4. **The tables ride `\X`-only compiles**: the parser resolved
   `GraphemeTables` only for `\b{g}`; `graphemeClusterAtom` now resolves
   them too, so the artifact carries the runtime scan for every `\X`
   pattern.

Measured (the witness probe, both tiers, against the patched oracle via
`--patch-module`): all five record witnesses, every restart composition,
the GB11 cut, the non-continuing cut, and the attribution guards pass.
The grapheme sweep (27 783 cells): 57 divergent cell keys removed, none
introduced — the flag residue (E9) unchanged, as expected: the flags are
the walk's probes, not the accepts. Suite cells pin the rule
(`clusterCutByRegionEndFailsWhole`) with the patched oracle's literals —
the stock JDK this suite runs against still leaks the cut code point
(unpatched `XGrapheme` matches `[0,4)` on the first witness, past the
region), so the cells are pinned like the other JDK-bug pins.

## End flags

The patched `XGrapheme` sets `hitEnd` when it fails on a cut cluster.
The engine's flags agree on the witnesses above; the flags under regions
were the triage's E9 item — landed 2026-12-13, the per-entry silencing
([the record](fuzz-jur-2026-11-25.md#e9-refined-to-per-entry-silencing-2026-12-13)):
0 flag cells at equal spans, both tiers, against the patched oracle.
