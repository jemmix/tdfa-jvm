# The generated-engine base class — the window's compile-cost regression, found and closed

Date: 2026-12-06 · closes the TODO item "Investigate the slowdown:
33524959..41774d77" ([BENCHMARKS](../BENCHMARKS.md#where-the-slowdown-could-have-happened)).

## The question

The 2026-11-27 re-run moved this library's own ratios on the rebar
corpus (VM 0.47×→0.63× vs re2j, 0.76×→0.99× vs jur; ASM 0.69×→0.86×,
1.11×→1.34×) while reggie — pinned to one commit — held its ratios
within 7 %. The dated artifacts split the drift into two windows:
`33524959..7c3d4730` (the scan-corpus ratios) and
`400c77e3..41774d77` (compile cost and the anchored cells).

## What the fresh-vs-fresh bisect actually found

QuickBench is control-normalized, but its compile rows drift with the
environment too: the SAME commit (`400c77e3`, #172) measured a month
apart read **+28 %** on the compile geomean against its own committed
baseline. Only same-day, same-harness endpoint pairs carry signal.
Those pairs said:

- **compile rows +10–16 %** (asm/re2j/vm) between #172 and 2026-12-06
  main — real, and stable to ±2 % across runs.
- **prefixWordDense +6–27 %** (bimodal ±15 % — a JIT mode, not wobble)
  — real, best-case +6 %.
- scan rows (scanNoMatch, findAllDense/Sparse/Latin1) — no
  reproducible code delta. The Latin-1 row LOOKED +22–34 % across
  window 1 in QuickBench, but an isolated min-of-batches probe of the
  same op measured September and current main IDENTICAL (460–512 µs
  per findAll both ends): the QuickBench cell is bimodal per JVM, and
  the September run had landed in its fast mode. The rebar scan-ratio
  drift (the unicode wide-class rows) stays unattributed — its shapes
  (64 KB haystacks, `\p{L}`-scans) are not QuickBench's, and this
  landing does not claim it.

A per-stage probe (`CompileObserver` stage timings over 20 K compiles)
attributed the compile regression to one stage: **ENGINE 136 → 215 µs
(#172 → main, +58 %)** — emission, classload, verification. The
determinize/tnfa stages moved within their ±10 % cross-run noise.

## The cause

The classfile dump switch (`-Dtdfa.asm.dump`) showed the generated
engine class: **1348 → 2044 bytes** between #172 and main, same
delegate posture, but six methods heavier — the region/bounds family
(`matchRegion`, `matchRegionLookingAt`, `matchRegionWhole`,
`probeEndFlags`, `usesPositionPredicates`, `usesPrevMatchEnd`) that
#181/#190/#194/#197 added to the `RegexEngine` surface, emitted as
forwarding bytecode into EVERY generated class. Every pattern pays
emission + verification + linking for bytecode that is identical
across all patterns — a per-compile tax that scales with the cold API
surface, not with the pattern.

## The fix

`DelegateEngineBase` (asm module): the generated classes' shared
superclass, owning the `runner` field and the whole cold forwarding
family — the region/bounds delegates, `matches`/`find`/`match`/
`matchWhole` delegates, `streamingMatcher`, the metadata trio, and the
predicate probes (forwarded to the runner's field-read implementations
— the same constants the emitter baked per class). Generated classes
extend it:

- **DELEGATE mode** (most patterns: non-fastPath, literal needles,
  `\G`/`\b{g}` artifacts) emits ONE method — `<init>` chaining to the
  base. The classfile is 368 bytes (was 2044; 1348 even at #172).
- **INLINED mode** keeps its per-pattern hot paths (the emitted
  ladder, walk leaves, phi/mask tables) and inherits the cold family
  instead of re-emitting it — ~10 methods and ~700 bytes lighter.

One classload per pattern is unchanged (the class identity story,
unloading with the pattern, all preserved); the base is loaded once
with the backend. Match-time shape is unchanged: the shells dispatch
on the generated class's own final type, and an inherited forward is
the same four instructions as an emitted one.

Measured (StageProbe, 20 K compiles, same-day pairs):

| tier | #172 | main (pre-fix) | fixed |
|---|---:|---:|---:|
| ENGINE stage | 136 µs | 215 µs | **50 µs** |
| total compile | 489 µs | 595 µs | **375 µs** |

QuickBench fresh-vs-fresh: compile.asm −11 %, compile.re2j −13 %,
compile.vm −47 % (the VM row shares the JVM with the ASM row's
classloading pressure) against pre-fix main — and −2 %/+2 % against
the #172 baseline: the regression is closed, with margin. Bonus: the
anchored short-input cell (info row) dropped ~58 % — the emitted
`matches` forward per INLINED class was a megamorphic call profile;
the shared base gives one monomorphic site.

The word-gate half of prefixWordDense: #224's mark-with-base rule
added `markBaseRule && c >= 0x300 …` AFTER the field load — every
ASCII non-word char in every `\b` evaluation paid a heap load. The
constant range test now comes first (`c >= 0x300 && markBaseRule …`),
matching the emitted path's ordering: one register compare on the
common case, no load.

## What this landing does NOT claim

The rebar scan-corpus ratio drift (unicode wide-class rows) and the
"compile cost rises with JVM age" rounds effect remain open items in
TODO.md — the first needs the rebar corpus bisected on its own shapes
(reggie-pinned controls, same-day pairs), the second is a
within-process effect this fix shrinks (less classloading pressure per
compile) but does not eliminate.
