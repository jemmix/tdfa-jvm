# Atomic groups: the decision record

Gates the TODO `## Features` item ("decision record, VM prototype
first"). Live-JDK probed before design; the battery will pin every
cell below on both engine tiers.

## Semantics (oracle-pinned)

`(?>X)` — once X's submatch succeeds (first preference, standalone),
the group locks: the engine never re-enters it, even when the
continuation fails.

- `(?>a|ab)c` on `"abc"` — **no match**: the alternation commits to
  `a`, `c` meets `b`, no retry of `ab` (the greedy twin matches).
- `(?>a+)a` on `"aa"` — **no match**: the loop commits to the maximal
  run (`a++` in possessive spelling — java itself desugars `x*+` to
  `(?>x*)`).
- `(?>a+)b` on `"aab"` — `[0,3)`: pass-through where no give-back is
  required.
- `a(?>b|bc)d` on `"abcd"` — **no match**: mid-pattern commit.
- `(?>(a+))\1` on `"aaaa"` — **no match**: captures inside the group
  report normally (the span survives the lock), and a backreference
  after it applies to the locked span — nothing here for it to match.
  (Backreferences themselves stay unsupported; the cell pins that the
  CAPTURE side composes.)
- `(?>a*)b`, `(?:(?>a+))b` — the transparent wrapper and the
  zero-width-capable body behave as their possessive twins.

## The landing

Landed on both engine tiers (the prototype step found nothing tier-
specific — the fork rule is determinizer-level, exactly as #195
predicted). Two falsifiers the smoke caught:

1. The first shape was QUEST-like — a decision state with body and
   SKIP edges. Java's body is MANDATORY (a failed body fails the
   group); the skip edge let `(?>a|ab)c` match the bare `c` at a
   restart. The landed shape is PLUS-like: entry &rarr; body (the
   BODY-stamped edge, no skip), body &rarr; exit hub, hub &rarr; out
   (the EXIT-stamped reset).
2. Fork bits now SURVIVE the symbol step. The old step-reset was
   correct for possessive quantifiers (whose choice kernels sit at
   the quantifier boundary, every boundary edge stamped) but wrong
   for atomic, whose fork spans an arbitrary body — kernels inside
   the body must keep competing (`(?>a+)a` matched by giving one
   iteration back). The EXIT-stamped edges do all the resetting; the
   possessive battery stayed green unchanged.

## The decision

**Atomic lowers onto the possessive fork machinery — one mechanism,
two front-ends.** Possessive (landed, #195) already solves the hard
part: per (kernel, range), the first fork config with a live edge
steps and every lower-priority same-fork config's step on that range
is dropped, with the entry-wrap stamping BODY on the whole construct
and every EXIT edge resetting the fork's bits. Atomic differs only in
what the fork's body is (an arbitrary subpattern, not a quantifier's
repeated unit) and in one detail:

> the commit is **continuation-blind**: the body's first-preference
> submatch resolves WITHOUT consulting what follows — the
> determinizer's closure must not let the continuation's priority
> leak into the fork's internal choices.

Possessive never faced this because a quantifier body's internal
priority is the loop's own. For `(?>a|ab)c` the fork body is the
alternation `[a, ab]`; the rule must kill `ab` on `{a}` at the fork
kernel even though nothing about the body consumed differently —
which is exactly what the current first-live-edge-wins rule does
(alternatives are same-fork configs in priority order). The
continuation-blindness falls out for free: the fork configs are
dropped per range at the fork kernel, before any continuation
priority can participate.

**Plan (per the TODO's own gate):**
1. **VM prototype** — parser clause `(?>` … `)` on the jur lane
   (re2j rejects; pin), a fork-body AST wrapper reusing
   `Repeat.possessive`'s stamping path (a BODY-stamped entry wrap
   around the body, no quantifier frames), battery of the cells
   above + the possessive-equivalence set. Interpreter tier only.
2. **Both tiers** — the ASM side needs nothing new if the prototype
   holds (the fork rule is determinizer-level; the runner/ASM see
   ordinary tables — the #195 result).
3. **Nested/interleaved forks** (`(?>a(?>b|bc)c|d)`): the Config
   bitset already carries multiple forks; pin interleavings with
   possessive.

**Risks:** (a) the group's tags must flow through the lock
(unlike a possessive quantifier's iteration-local writes) — the
battery's capture cell guards it; (b) `(?>X)` where X can match
empty: the zero-width-iteration protocol must not fire (it is a
quantifier concept) — the wrapper mints no loop, so nothing fires;
pin `(?>a?)b` both ways; (c) bounded bodies under the wrapper
(`(?>a{1,2})a` = the possessive-bounded twin, already pinned by
#195's battery — reuse those cells).

The `\G`/`\b{g}` landings removed the other historic risk (the
"needs a submatch predicate" worry): the fork rule resolves at
compile time and needs no runtime state beyond what a plain
alternation consumes.

## The commit-on-exit rule (the 2026-12-06 fix of the first-step defect)

Found 2026-11-30, starting the `\X` atomic lowering (the fuzz triage's
E1): wrapping `\X`'s translation in `(?>…)` turned the grapheme battery
and the seeded differential red. The cause is the fork rule itself, and it
reaches possessive quantifiers too.

The old rule commits a fork when the first config carrying its BODY bit
**steps** on a range, dropping every later config of the fork for that
range. That is "commit to the first alternative that consumes", which is
right only when consuming completes the alternative. Java commits to the
first alternative that **completes**: the body's own alternation is
explored until the body succeeds, and atomicity only forbids re-entering
it afterwards.

| pattern | input | JDK 26.0.2 | engine (before) | engine (now) |
|---|---|---|---|---|
| `(?>ab\|a)` | `a` | `[0,1)` | no match | `[0,1)` |
| `(?>a*b\|a)c` | `aac` | `[1,3)` | no match | `[1,3)` |
| `(?>\r\n\|\r)` | `\r\n\r` | `[0,2)`, `[2,3)` | `[0,2)` | `[0,2)`, `[2,3)` |
| `(?>(?:ab\|a))+c` | `aac` | `[0,3)` | no match | `[0,3)` |
| `(?:ab\|a)++c` | `aac` | `[0,3)` | no match | `[0,3)` |
| `(?:ab\|a)*+c` | `aac` | `[0,3)` | `[2,3)` | `[0,3)` |
| `(?:ab\|a){2,}+c` | `aac` | `[0,3)` | no match | `[0,3)` |

The last three are possessive quantifiers — the same rule, one front-end
apart ([possessive-quantifiers.md](possessive-quantifiers.md#known-defect-an-alternation-body)).
The cells whose first alternative completes on the symbol it consumes stay
right: `ab|a` and `(ab|a)c` plain, `(?>a|ab)c`, `(?>a+)a`, `a*+`,
`(?:a|aa)++b`.

**The fix (2026-12-06): the commit is closure-time, the give-back is
step-time, and the two read different bits.** The forward-only worry above
turned out not to apply: the first *completing* path in the body's own
preference order is just the closure's priority order — the lower-priority
alternatives are already alive at the kernel, and the DFA's closure pops
them in the body's order without consulting the continuation. What the old
rule got wrong was only *when* the alternation commits, and what the
give-back is allowed to kill. Three changes, all determinizer-level (the
#195 result held — runner and ASM tier see ordinary tables):

1. **The closure commits a fork when a config *pops as a pure EXIT***
   (the exit bit set, the body bit clear — a config that left the
   construct). The alternation commits when its first path *completes and
   leaves*, not when it consumes. A config popping as a pure *BODY* member
   of an already-committed fork dies in the closure — java's
   try-branch-two-after-branch-one-failed is exactly the closure's
   remaining priority order, with the completed branch's exit already
   ahead of it.

2. **A fork's BODY edge resets its commit.** A re-entry (a loop's next
   iteration, a `+` hub iterating back to the body start) is a FRESH
   alternation, not a lower-priority alternative of the previous
   iteration's exit. The alternatives within a body enter through the
   body's own ε-children, never the stamped entry edge, so the reset is
   invisible to them.

3. **The step's give-back fires only on a PURE BODY member stepping and
   drops only PURE EXIT members** of the fired fork. This separates the
   two halves the old rule had merged: the exit-side continuation (the
   skip path, the construct's successor) is what the give-back must kill
   — `(?>a+)a`'s trailing `a` dies when the loop body steps — while the
   body's own lower-priority alternatives survive the step and die at
   closure time under rule 1 instead. A config carrying BOTH bits is a
   re-entry (a new iteration past a previous exit); it neither fires nor
   is dropped, which is what keeps `\X+\X`'s second `\X` alive beside
   the first's re-iterations.

The shape change that made the bounded possessive forms behave: **the
bounded desugar's wrap now owns an EXIT hub.** The loop shapes
(`x?+`, `x*+`, `x++`) stamp the fork's EXIT role on their own skip edges —
the loop's exit is the construct's exit. The bounded desugar (`x{n}+`,
`x{n,}+` n≥2, `x{n,m}+`) had no such edge: its copies and tail complete
into the continuation through plain or inner-fork edges, so the
continuation kept the wrap's BODY bit and the give-back could not drop it
(`a{1,2}+a` on `"aa"` matched `[0,2)`, java fails). The wrap now mints an
exit hub stamped with the fork's EXIT role — java's own desugar,
`x{m,n}+` = `(?>x{m,n})`, the atomic group's shape. The BOUNDED_ZWE path
(marked repeats over nullable-with-choice bodies) still lacks its exit
stamps; the battery has no possessive-ZWE cell, and it is unchanged by
this rule.

Witnesses: the 26-cell fork probe (the ten defective cells above, the
sixteen that were already right — `(?>a+)a`, `a?+a`, `a{1,2}+a`,
`a{2,3}+a`, the nested `(?>(?:ab|a))+c`), the grapheme set
(`\X+`, `\X\X`, `\X+\X`, `\X\X+`, `\X{2,}` over the cluster corpus), and
the 130k-cell suite, both tiers. The `\X` atomic lowering itself —
`Ast.Atomic` around `\X`'s translation in the parser — rides this rule
(the fuzz triage's E1).

**The 2026-12-06 short-burst pass: three defects the single-construct
probes missed, found by a generative battery.** A 254 070-cell
differential over the fork grammar itself — one to three constructs
deep, give-back-sensitive bodies, continuations and inputs, both tiers,
the stock JDK as the oracle (plain patterns: stock == patched) —
exposed what the witness probe and the suite do not cover:

1. **Tagged patterns lost the rule entirely.** TdfaFinalVariants'
   register rebuild (`transitionRegops`, both the single- and
   multi-valued paths) rewrote each config as
   `new Config(state, newRegs, h, l, mask, pri)` — dropping `forkArr`.
   Tagless patterns return before that code, so every TAGLESS fork cell
   passed while every pattern with a capture ran the rule on zeroed
   bits: `((?>ab|a))b` on "abab" matched `[0,2)` where java fails. All
   26 witnesses are tagless; the closure was right and the kernel was
   wrong — the registered DFA state silently carried bit-free configs.
2. **Possessive quantifiers over resolvable bodies were silently
   plain.** `Resolve.Frame.resume` rebuilds a Repeat whose body changed,
   carrying `min/max/greedy/quantifiedCapture` — but not `possessive`.
   A literal body does not change under meaning resolution (`a++`
   worked); a class body does (`[ab]` resolves to ranges), so
   `[ab]++a`, `(?:[ab])++a`, `\d++a`, `[b]++a`, `[ab]{1,2}+a`,
   `[ab]{0,2}+a` all ran as plain greedy loops — a long-standing bug
   that owned most of the 2 240 differing cells the battery measured on
   the pre-E1 base.
3. **The give-back fired on stepping, not completion.** For possessive
   LOOPS the exit-after-k dies when iteration k+1 COMPLETES (java's
   backtracker semantics), not when a body member steps:
   `(?:(?>[ab])a)++b` on "aab" — iteration 2's atomic steps 'b', the
   iteration then fails mid-way, and java's `[0,3)` match rides exactly
   the exit the step-time fire would have dropped. The loop shapes now
   stamp their back edges ITERATE (a third role) and the closure fires
   the give-back at that crossing — killing the fork's pure-exit
   configs minted before it, with a stack watermark protecting the
   sibling skip child the same hub crossing mints. STAR_PLAIN's initial
   entry routes through the shared hub (the topology the capture/reset
   semantics need), so its enter edge carries a fourth role, ENTER, and
   suppresses the fire for the iterate crossing that follows in the
   same closure — an entry is not a completion. Non-loop forks (atomic
   groups, QUEST bodies, the bounded wrap) keep the step-time fire:
   their exit continuations exist only after a completion, so a
   stepping body member means the construct is still eating.

Measured, same battery both sides: 2 240 → 296 differing cells (3 456
fixed). The 56 that remain are NEWLY-RUNNING cells — 42 of them crashed
the base outright on `(?>[class])` shapes (the Resolve Atomic defect
fixed with this change set), 5 ran non-possessive — none regressed from
a working base. They sit at the boundary below.

## The boundary: the exit's accept can precede the iteration's completion

`(?:(?>[ab])[ab])++a` on "abab": java's exit-after-1 dies because
iteration 2 completes (position 4) — but the exit's continuation
accepts at position 3, one step EARLIER in the pike model, and the DFA
reports the match before the completing iteration's fire can kill it.
The symmetric family, `(?:(?>[ab])a)++b` on "aab", needs the opposite:
the exit lives because the iteration fails mid-way. Both are decided by
the iteration's FULL outcome — future knowledge. Every compile-time-only
rule trades one family for the other: the step-time fire kills the
mid-way exits; the completion fire reports the early accepts. The
runner would need deferred-accept state to be exact — runtime state the
#195 compile-time-only design excludes. The 56-cell residue is this
boundary. **These 56 cells give answers that differ from the JDK** —
open divergences. The claim that no compile-time-only rule resolves
them is a design argument backed by the two-family trade-off above,
not a proof; if it is ever wrong, or if the residue matters to a user,
the battery reproduces them.

The \X face of the same boundary is measured (2026-12-18) and its
composition half LANDED (2026-12-19, the jur triage's item 1): the
plain greedy loop's exit edge now carries the atom fork's ENTER stamp
(body+exit bits — the backtrack point, immune to the give-back's
pure-exit drop) and the give-back suspends in kernels carrying a
both-bits member; the quantified multi-\X compositions' battery
divergences went 132 → 13, the possessive wraps' commits unchanged.
The REMAINING 13 are the truncated-atom exits (a first \X stopped
mid-cluster): the tail's continuation and the truncated exit step the
same symbol to the same merged target — the subset construction's
determinism — so no per-entry signal separates them (the attempted
boundary-check flag killed both paths). The kernel merge is the \X
face of this boundary: the compile-time-only fork rule cannot see the
position, the kernel split that would is an NFA-ization, and the
assertion-mask escape (gating the exit edges on a CLUSTER_BOUNDARY
bit — the entries' requiredMask separate where the per-entry flag
could not) pays the dense-predicate cost this doc's E3 analysis
rejected: the posFlagCells doubling breaks the 32768 cap and the
kernel identity explodes (\X+\X\X: 161 → 699 states, over the edge
budget) — measured 2026-12-19, reverted. The full record (the
mechanism, the measurements, the three attempted-and-rejected fixes)
is the jur doc's 2026-12-19 paragraphs.
the fix is a runner change (deferred-accept state) that revisits the
#195 constraint itself. Until then: they differ, they are counted, and
the battery reproduces them.

**The \X face is CLOSED BY REFUSAL (2026-12-22).** The remaining 13
(the truncated-atom exits) are the superexponential class of this
boundary — the lookahead their resolution needs is unbounded — and the
contract changed: `Tnfa`'s `QuantifiedClusterGuard` refuses the whole
quantified-\X-composition class at the compile with
`UnsupportedPatternException` ("other libraries may support this but
we don't") instead of returning java-divergent spans. The family
measured 63/255 cells on the composition battery before the switch
(broader than the 13 — the narrow battery under-counted); zero
divergences after; the unquantified compositions and the
quantifier-final shapes keep their exact answers. The full record is
the jur doc's "refusal landing" paragraph. The possessive face (the
fixed-width family-A cells) is FIXED (2026-12-23): kill the exit iff
the iteration COMPLETES — a bounded lookahead when the body width is
fixed — landed as the accept-time completion gate (the jur doc's
"exit-gate landing" record; the 576-cell neighborhood 7 → 0).

## Known defect: Resolve cannot rebuild an Atomic

`Resolve.Frame.resume` rebuilds a node whose child the resolver changed as
`Concat`, `Alt`, or else a cast to `Repeat`. An `Ast.Atomic` whose child
changed falls into the cast, so these throw `ClassCastException` at compile
time on both tiers: `(?>ab|[a])`, `(?>a|[ab])`, `(?>\r\n|[\r\n])`. The fix
is the missing branch (`new Ast.Atomic(resolved[0])`) and an audit of the
other child-carrying node kinds the resolver frames. **Fixed 2026-12-06**
with the same change set as the commit-on-exit rule: the branch is in, and
the three cells compile and match on both tiers.
