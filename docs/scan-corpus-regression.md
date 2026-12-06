# The scan-corpus regression — the words rows, the flip, and the memo

Date: 2026-12-06 (second landing of the slowdown investigation; the first is
[generated-engine-base.md](generated-engine-base.md)) · closes the remaining
half of "Investigate the slowdown: 33524959..41774d77".

## The question the quick harness could not see

The rebar scan-corpus ratios drifted (VM 0.47×→0.63× vs re2j, 0.71×→0.95×
vs jur, same-day pairs; §3) while QuickBench's scan rows measured clean.
Both were right: QuickBench's scan rows are all literal-prefix-strategy
shapes (needle → `indexOf`) or rows added mid-window with no September
baseline — the quick harness has no row for the rung that regressed.
A same-day rebar pair (September endpoint vs current main, same machine)
isolated it:

| row (vm, ms/MB) | Sept code | main | jur |
|---|---:|---:|---:|
| `08-words/all-english` `\b[0-9A-Za-z_]+\b` | 32.8 | 83.5 | ~26 |
| `08-words/long-english` `{12,}` | 13.5 | 41.1 | ~25 |
| `10-bounded-repeat/letters-en` `[A-Za-z]{8,13}` | 19.6 | 48.7 | ~25 |
| `08-words/all-russian` `\b\w+\b` | 40.4 | 129.9 | ~25 |

A same-day bisect over `33524959..main` on the words-rows geomean
(vm/jur, in-harness controls) crossed at **#57 — the lane flip**
(0.89 → 1.86). But a steady-state lane A/B at current main (jur vs the
pre-flip RE2 axis set, real corpus, fresh JVMs) measured the lanes
**within 1–8 %** — the flip was a trigger, not the whole story.

## The two mechanisms

Profiling the real-corpus scan (top self-frame sampling) at both
endpoints:

- **September**: `extractFrom` + `TdfaRunner$SearchDfa.accept` — the
  lazily-determinized **search-DFA memo** served the scan with one-load
  dispatch per position.
- **Current main**: `extractFrom` + `rawScan`/`scanStep`/`acceptLive` +
  **`Terminators.isUnit`** — the memo is gone (#97, deleted with a priced
  tradeoff record), and `positionFlags` was computing line-boundary bits
  no cell reads.

Two independent causes, both landing in the window:

1. **The wasted line computation.** `positionFlags` computed
   `BEGIN_TEXT`/`END_TEXT` (via `lineBegin`/`lineEnd`) unconditionally —
   for word-gate-only patterns (`\b\w+\b`, the common word-scan shape) no
   mask or stop-table cell reads those bits, so the computation is pure
   waste. The flip (#57) switched the default terminator set from
   `\n`-only (the RE2 axis) to the full JDK set — whose per-position
   lookback is several compares and a `\r\n` pair check — turning that
   waste into a top self-time frame. `needsWordFlags` and `needsFinalEnd`
   already gated their bits off `Tdfa.posFlagDeps`; the line bits were
   simply missing their gate.
2. **The memo deletion** ([search-dfa-memo-tradeoffs.md]
   (search-dfa-memo-tradeoffs.md)): #97's record claims the memo "never
   engaged on the default (unit-semantics) surface's bounded-ASCII
   patterns" — the words rows disprove that: at September the memo served
   exactly these scans, and its removal replaced one-load dispatch with
   the raw live-set simulation. That is the bulk of the remaining gap.

## This landing: the line-flag gate

`needsLineFlags = (posFlagDeps() & (BEGIN_TEXT | END_TEXT)) != 0` —
positionFlags/positionFlagsCS now skip the `lineBegin`/`lineEnd`
computation when no cell reads those bits. Same derivation rule as
`needsWordFlags` ("the tables themselves declare which posFlag bits they
distinguish — no per-consumer model to keep in sync"), so the skip is
sound by construction: a bit no cell reads is free to leave unset.

Measured (real opensubtitles corpus, steady state, fresh JVMs, min-of-8):

| row (vm) | no gate | gate |
|---|---:|---:|
| all-english | 72.6 ms | **62.6 ms** |
| long-english | 32.1 ms | **27.7 ms** |

−14 % on the words rows; `Terminators.isUnit` vanishes from the profile;
counts oracle-exact vs `java.util.regex` (words rows and anchored rows —
the gate is inert when line gates are present).

## Not fixed here

The memo deletion's dispatch gap is the dominant remaining cost on the
non-prefix scan rows (~2–3× vs September on the words shapes). #97
deleted it deliberately — the memory budget, the ledger arithmetic, the
laziness complexity — and reinstating it (or an equivalent single-load
scan tier that fits the post-#97 budget model) is a design decision, not
a patch; it is tracked in TODO.md. The prefix-strategy rows are
unaffected; the regression lives in the ORIGIN_SIM/RAW_SCAN ladder that
patterns without a usable literal chain ride.
