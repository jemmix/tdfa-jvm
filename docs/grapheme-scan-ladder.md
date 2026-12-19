# E5 — the grapheme boundary on the search ladder

`\b{g}` (and `\G`) artifacts never ride the search ladder:
`TdfaRunner.match` routes them to `runGeneric`'s restart-per-position
walk, so a no-match scan is quadratic where the ladder is linear. This
is the design record the plan asked for before touching the walk.

## The measurement (2026-12-06, the current tree)

No-match `find()` over random no-`9` text, random seed 42, the
interpreter tier:

| pattern | 1 000 | 2 000 | 4 000 | 8 000 | growth |
|---|---:|---:|---:|---:|---|
| `\b.{2,}9` — the ladder | 1.5 ms | 1.0 ms | 1.7 ms | 3.0 ms | linear |
| `\b{g}.{2,}9` — runGeneric | 25 ms | 26 ms | 100 ms | **402 ms** | ×4 per doubling |
| `\X{2,}9` — the ladder | 0.8 ms | 0.5 ms | 0.6 ms | 1.1 ms | linear |
| `\b{g}\X{2,}\b{g}9` | the JDK itself throws JDK-8396961's `StringIndexOutOfBoundsException` here (quantified `\X` leaves `matcher.last` stale; the engine answers) | | | | |

At 8 000 chars the graph-routed walk is 130× the ladder; the triage's
extrapolation (seconds at 10 000) stands. The JDK's own
`\b{g}.{2,}9` is quadratic too (235 ms at 8 000) — java restarts its
backtracker per position — so the engine is not worse-classed than its
oracle, only worse-constanted. The ask is the engine's own bar: the
rest of the engine is bounded, and every `HANG_ENGINE` record the
soaks still file sits on this walk.

A bare `\b{g}z` stays linear (each failed start dies at once): the tax
needs the boundary plus a wide body. `\X` is not implicated — E4/E6
put it on the ladder and it is linear while java's own `\X{2,}` scan
is the quadratic one (408 ms at 8 000, ×4 per doubling).

## Why the artifacts are routed away

One fact forces the routing: **java's `GraphemeBound` keys its truth
on a scan ORIGIN** — the end of the last successful match (J1's stable
reading; the stock JDK's `matcher.last` scratch is JDK-8396961 and the
patched oracle carries the stable reading). The origin is semantic
state only the matcher's carrier holds (`MatchScratch.gbOrigin`), and
within ONE `find()` call it is constant: the first find of a scan
starts from the reset origin, a continuation find from the last
match's end. So per call the graph predicate is a pure function of the
position — but the ladder's mask machinery (`scanStep` →
`maskSatisfied` → `positionFlags`) computes the plain flags with no
threaded origin, and the region seam (E2/E3) rebases the origin per
region op. `runGeneric` threads it everywhere; the ladder does not.
That, not the graph scan's cost, is the reason for the GENERIC route.

The graph scan itself is not the quadratic term: `graphBoundaryHolds`
walks one cluster per call (`nextGraphemeBoundary`), amortized linear
in a single walk. The quadratic is the restart loop around it.

## The ladder machinery the artifacts would join

`rawScan` (the trigger rung): a multi-state live-set simulation, one
pass, kill-point tracking — every configuration alive before the
returned window W is dead, so the restart loop restarts only inside
the window; `-1` = no match at all. Its step already consults
assertion masks (`scanStep`: `maskSatisfied(input, pos, to, mask)`).
The lazily determinized search-DFA memo above 2 048 chars was deleted
(the priced tradeoff in `docs/search-dfa-memo-tradeoffs.md`); the
trigger rung is what remains, and it is linear.

## The two admissible designs

**A — precompose the predicate (recommended).** At scan start (the
String, no-region path — where the hangs live), one linear
`nextGraphemeBoundary` pass from the call's constant origin builds a
boundary bitset (`long[]`, one bit per position). The mask machinery
consults the bitset instead of the live scan:
`maskSatisfied`/`positionFlags` gain a bitset parameter (or the
carrier carries it beside the origin — it is scan-scoped, mutable
state, so the carrier is the honest home). Graph artifacts then route
down the ladder exactly like word-boundary ones. Costs:

- One new pass per `find()` call (linear, the same pass
  `graphBoundaryHolds` would pay piecemeal) and one `long[]` per
  64 positions of scan span — carrier-pooled like the register file.
- The origin discipline must hold: the bitset is valid for exactly one
  call (the origin can move between finds); a region op or a
  `usePattern` swap invalidates it. The invalidation points are the
  same ones that already reset the origin — one field write each.
- The region seam keeps its walk (correctness is already there); only
  the no-region String path changes, which is where every measured
  hang sits. The emitted shells are untouched: they route graph
  artifacts to the machinery at emission time (`usesGraphemeBounds`)
  and the machinery call lands in the runner either way.
- Risk: the stop-table/leftmost-first discipline does not change
  (the ladder already owns it for word artifacts; the graph bit
  joins `positionFlags` as one more axis).

**B — thread the origin, keep the live scan.** `maskSatisfied` and
`positionFlags` gain the origin parameter; `scanStep` consults
`graphBoundaryHolds` per step as it does the word pair today; graph
artifacts route down the ladder. Cheaper to land (no bitset, no
invalidation), but every ladder step that touches a graph-gated state
pays a cluster walk — the same pass recomputed per position — and the
hot loops (`scanStep`, the emitted fast paths' `positionFlags`
callees) all grow a parameter. The per-position cluster scan is
amortized-linear but pays the cluster constant on every gated step;
A pays it once.

Either way the routing test in `match()` becomes: graph artifacts ride
the ladder when the input is a String and no region is active;
regions, `\G`-carrier semantics and the seam keep `runGeneric` — the
same posture the seam already has for word-boundary artifacts.

## What is deliberately not in scope

- The search-DFA memo's restoration (`docs/search-dfa-memo-tradeoffs.md`
  owns that decision) — the trigger rung is linear without it.
- java's own quadratic `\b{g}` scan: parity of RESULTS is the
  contract; the engine beating its oracle's constant is the engine's
  own bar, not a parity obligation.
- The region path's cost: no hang record sits there (regions are
  fuzz-drawn narrow), and the seam's correctness walk is the right
  shape until a measurement says otherwise.

## The landing (2026-12-19)

Design A, landed simpler than the record sketched: the precomposed
predicate needs only ONE value, not a bitset. The live predicate's scan
term is `nextGraphemeBoundary(s, gbO, gbTo) <= pos` — the first cluster
boundary after the call-constant origin, capped at the node's end
index — which equals `min(b1, gbTo) <= pos` with `b1` the origin's
first boundary over the full text (both caps agree at the early-out
and at a cluster spanning the limit). So the carrier carries one
cached int (`MatchScratch.gbFirstB`, lazily computed on the first
consult, reset to -1 at the three points that already write
`gbOrigin`: `armGBase`, the view rebase, the restore) and the ladder's
`positionFlags`/`maskSatisfied` answer the GRAPH_BOUNDARY bit in O(1)
per gated step — no per-position pass, no `long[]`.

- The routing: `\b{g}`-only artifacts over a `String` ride
  `runStringExtract` (the search ladder); `\G`, the unix/other-bit
  families, the region and `CharSequence` paths keep `runGeneric` —
  the region-view subSequence path stays on the ladder too, which is
  sound exactly in the guarded cases where the Matcher uses it (the
  origin inside the view, the E2/E3 soundness checks).
- The fast lane stays graph-free (its walks are sc-less); the fuzzer's
  forced-entry contract gains `graphLadderRungs` — the graph
  artifacts' ladder service is the sanctioned family (answers
  unchanged, only the route moved).
- Measured (the record's F4 table, same seed and alphabet):
  `\b{g}.{2,}9` at 8 000 chars went **402 ms → 0.47 ms** (the ×4
  per doubling is gone — the growth is flat within JIT noise); the
  controls (`\b.{2,}9`, `\X{2,}9`) unchanged.
- Correctness: the separated sweep 0 span / 0 flag of 40 716 cells
  (both tiers, patched oracle); the routing pin
  (`StrategyConformanceTest.graphBoundaryArtifactRidesTheLadderOnString`)
  pins the String-ladder and CharSequence-generic routes; the smoke
  gate is clean.

The record's verification list is satisfied except the 12 HANG soak
seeds' replay (the next soak run owns that) and the full-length
certification (E5's own status row).

## Verification the fix will carry

- The F4/F4M table above, before and after, on the same seed and
  alphabet (growth per doubling, engine vs JDK).
- The 12 `HANG_ENGINE` soak seeds replayed (`-Pfuzz.one=`) — each
  must complete under the rung budget the ladder already enforces.
- The `\b{g}` parity battery and the region axis unchanged (spans and
  flags; the grapheme sweep's 27 783-cell grid).
