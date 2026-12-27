# Engine-compat surface: meanings in, syntax out

Design record for the compat-surface ladder. Rung 1 lands as one commit
(the meaning-resolution pass, the symbolic dot, the protocol marks moved
out of the parser, the IR entry); the rungs below it are queued, not
speculative — each answers a standing pain ("patch core all the time to
be compatible with engine X").

## The problem

Engine compatibility work arrives as parser knobs. Every parity delta
between readings — an escape family, a letter binding, a span protocol, a
scan quirk — becomes a new `ParseOptions` axis or a new axis-conditional
branch in `core.parser`, so core grows *readings* when it should only
grow *behaviors*. A third facade (an end-user's ECMAScript- or
Python-compat surface) cannot ship at all without patching core, because
the only entry takes a pattern string in the one shipped grammar.

## The principle

**Core learns behaviors, never engines; syntax is pluggable, semantics
are contributed.** Three consequences:

1. **Meanings, not syntax, cross tier boundaries.** The parse output is
   a syntax-faithful tree (symbolic atoms carrying their scoped flag
   state, structural facts like "this quantifier rides a capture"); a
   meaning-resolution pass applies the compile's `Semantics` to it. The
   facade→machinery contract sits after resolution: the IR is exactly
   what the pipeline can compile.
2. **The IR is inexpressible about what core cannot run.** There is no
   backreference node, no lookaround node. Unsupported constructs are
   rejected by the grammar tier, where the engine's own wording lives
   (`REJECT`-style readings once rung 2 lands); a producer cannot
   smuggle a meaning past the boundary because the vocabulary cannot
   spell it. Vocabulary tracks capability, never leads it: a node kind
   or axis lands in the same commit as the compiler support for it.
3. **Presets are data, never branches** (unchanged from
   [dialect-agnostic-core.md](dialect-agnostic-core.md)) — now extended
   one level up: a facade is a selection (a grammar bundle + a semantics
   preset + a matcher shell), and core additions are named, default-off,
   engine-neutral behaviors any facade can select without knowing their
   provenance.

## The architecture

```
facade (jur · re2j · third-party)
 │  Grammar value   — escape readings, flag letters, group forms, reject messages
 │  Semantics value — tables, fold universe, protocols, terminators
 │  shell           — Lane / ApiShells / SerializationProxy / matcher roster
 ▼
core Parser        string ──► symbolic AST      (syntax + scoping only)
 ▼
core Resolve       symbolic AST ──► meaning IR  (the one place meanings are applied)
 ▼
meaning IR (validated, inexpressible-unsupported) ──► Tnfa ──► Tdfa ──► VM/ASM
```

A PCRE-family engine facade is a `Grammar` value + a `Semantics` preset
+ a shell — zero new parsing code. An alien syntax (glob, SQL LIKE, a
user DSL) is a hand-rolled producer that builds the meaning IR directly
through the validated entry, composing core's IR vocabulary and
pipeline.

## Rung 1 (this landing)

The re-partition of what the parser already does, no behavior change —
gated by artifact identity (stock lanes bit-identical; family-6 and
zero-width-exit marks are no-ops on the axis-set reading, so the RE2
lane's artifacts never move):

- **`core.semantic.Resolve`** — new package between `parser` and `tnfa`
  in the (bytecode-enforced) layer DAG. It applies the meaning-shaped
  policy axes directly from `Semantics`, so no parse-side axis mirrors
  them:
  - the **symbolic dot** (`Ast.Dot{dotall}`) expands against the
    compile's `Terminators` value (stock constants preserved — stock-lane
    output bit-identical; custom sets build their complement from the
    value);
  - the **family-6 marks** (`Tag.dissolved`/`Tag.surfaceFinal`) and
    `Repeat.zeroWidthExit` are placed from the EMPTY_ITERATION_SPANS
    policy, keyed on the parser's new structural fact
    `Repeat.quantifiedCapture` (set at the capturing group's `)`: the
    same resolved tree shape encodes both `(\b)*` and `(?:(\b))*`, and
    only the former dissolves).
- **`ParseOptions` shrinks to the grammar-shaped axes** (fold universe,
  `\s` table, shorthand fold, escapes, flag bindings): the terminator
  and span-protocol axes are gone from the parser tier; the
  `Tnfa.compile` projection no longer mirrors them.
- **The IR entry**: `Tnfa.compile(ParseResult, multiValuedTags,
  Semantics, observer, meter)` — the same resolution, fixed-tags pass,
  TNFA build and budget doctrine as the string path, minus the parse.
  Producer metadata is validated (tag/group/named-group consistency with
  the tree); symbolic dots in a producer tree resolve against the
  policy. Machinery tier, not a hostile-input boundary: a producer that
  lies about its scan-pivot facts gets its own reading.
- The pass is iterative throughout (one frame stack, results on a value
  stack) — the front-end's standing rule that AST depth costs heap,
  never JVM stack.

## Rung 2 (fold/class axes out of the parser)

Landed as two steps:

- **2a — symbolic out-of-class atoms** (landed): literals under an active
  {@code (?i)} are symbolic {@code Ast.FoldLiteral} nodes (the scoped
  fold-universe selection rides the node) and the shorthand atoms are
  symbolic {@code Ast.Shorthand} nodes (scoped {@code (?u)}/{@code (?i)}
  state); the pass expands the orbit (or demotes to the plain literal),
  materializes the {@code \s} table from the policy's `ClassTable`, the
  Unicode twins from the provider, and the word orbit under the
  SHORTHAND_FOLD policy. The fold-universe dispatch lives once in
  `CaseFoldTable.universeFold` (the parser's scan-fact candidacy queries
  and the pass's expansion share it), and the Unicode word/digit tables
  once in `unicode.ShorthandTables`. The property classes stay
  materialized at the parse — a provider table lookup is a compile
  input, not a policy application, and their fold twin is
  universe-full in both lanes. The hex/backslash-u escapes stay
  fold-inert (a pinned pre-existing reading, now regression-tested).
- **2b — structured class items** (landed): the class is an
  {@code Ast.ClassExpr} whose items carry the written-range/shorthand
  markers and their scoped state (members, the grammar-owned tables —
  POSIX, the JDK {@code \v}/{@code \h} class tables, the property
  classes — and the symbolic shorthand twins); the pass flattens it to
  the {@code CharClass} the parse once built, class fold and in-class
  twins included, and the last table axes (`\s` table, shorthand fold)
  left `ParseOptions`. The pure range arithmetic lives once in the
  dialect leaf (`dialect.RangeMath`).

After 2b the parser's knobs are grammar-shaped only (the fold-universe
seed, the escape alphabet, the flag bindings); the `Grammar` value —
escape readings as data, {@code REJECT(message)} included — is the
remaining syntax-facing step.
- **Rung 3 — the assertion family** (landed): `StartAnchor`/`EndAnchor`/
  `WordBoundary`/`NoWordBoundary` unify into
  `Assertion{kind}` over a closed named vocabulary (`TEXT_START`,
  `LINE_START`, `TEXT_END`, `LINE_END`, `FINAL_END`, `DOLLAR`,
  `WORD_BOUNDARY`, `NON_WORD_BOUNDARY`). The kinds the parse names are
  resolved meanings; the one policy-pending kind — a bare `$` outside
  multiline — is rewritten by the pass against END_OF_TEXT_ONLY, so the
  TNFA builder consults no policy: kinds map one-to-one onto its anchor
  bits (and an unresolved `DOLLAR` fails loudly). Future kinds
  (`\G` as a matcher-state predicate, grapheme/segment boundaries on
  provider break-property data) land here with their support.
- **Rung 4 — the facade kit** (landed): the facade-author guide
  ([facade-kit.md](facade-kit.md)) — the Lane/ApiShells/proxy triple as a
  template, the IR-entry producer path, and the conformance discipline —
  plus the reject catalog: the executable capability manifest
  (`RejectCatalogTest`), pinned to the STABLE families so the open
  feature items extend it as their readings land rather than fight it.
  The escape-readings-as-data `Grammar` value is deliberately deferred:
  the vocabulary is closed by doctrine, no shipped consumer exists, and
  the IR entry is the sanctioned third-syntax seam — a third surface
  that needs custom grammar data is the trigger, exactly as the
  dialect-agnostic record prescribed for the `Dialect` bundle.

## Semantics scope — decided

The standing pre-lock question ("parity axes vs knobs") resolves as the
architecture above now embodies it: **`Semantics` is the meaning
carrier** — every reading the pipeline applies rides it, consumed by the
meaning-resolution pass (as `Resolve.Policy`) and the match-time tiers;
**`ParseOptions` is grammar-shaped only** (the fold-universe seed, the
escape alphabet, the flag bindings). Growth is governed by the doctrine:
a new axis must be a named, default-off, engine-neutral behavior any
facade can select without knowing its provenance — presets are data,
never branches; the IR stays inexpressible about what core cannot run;
and vocabulary tracks capability, landing with its implementation in the
same commit.

## Non-goals

- **Open plugin interfaces** (strategy seams at every divergence):
  protocols as lambdas cannot cross the serialization wire, cannot drive
  ASM emission ("no runtime axis check — the selection is bytecode"),
  cannot be budget-metered, and would make `Semantics` equality — the
  compile cache and wire axis — undefined. Closed vocabularies plus data
  plus a small contribution path is the version of extensible that fits
  this library.
- **Backreference/lookaround nodes "for future proofing"**: the IR names
  only what core can compile (the inexpressible-IR rule). Rejection is
  grammar-tier, with the engine's own wording.
- **A minimal ASCII parser in core**: forking the grammar family buys no
  dependency win (core carries the Unicode machinery regardless) and
  strands core-tier users on a dialect nobody differentially pins. The
  one stock parser stays.
