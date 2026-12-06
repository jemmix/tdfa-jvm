# `\X` at a region end that cuts a pair — design record

Item E7 of [the 2026-11-25 triage](fuzz-jur-2026-11-25.md#engine).
Analysed 2026-12-01 against the patched oracle; **not implemented** —
the fix needs an engine decision, set out below. Until then the fuzzer
records these shapes as findings (hard, never skipped): three records in
the 15-minute slice.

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
own.

**B. The fork rule, plus a cut symbol.** Fix the fork rule (#215's
defect), expose the cut high half at `to - 1` as a symbol whose class is
its full code point's, and add that symbol to `\X`'s tail class. An
atomic `\X` then consumes it greedily, lands past `to`, and dies — and
the fork drops the star's exit. This is the same fork-rule fix that F1
(`\X` gives back its tail) and the possessive-quantifier bug need, so it
lands three items at once.

## End flags

The patched `XGrapheme` sets `hitEnd` when it fails on a cut cluster.
The engine's flags agree on the witnesses above; the flags under regions
are the triage's P5 item in any case.
