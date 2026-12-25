package io.github.jemmix.tdfa.core.tnfa;

import io.github.jemmix.tdfa.core.ast.Ast;
import io.github.jemmix.tdfa.core.ast.CharClass;
import io.github.jemmix.tdfa.core.ast.FixedTags;
import io.github.jemmix.tdfa.core.ast.GraphemeTables;
import io.github.jemmix.tdfa.core.budget.BudgetWeights;
import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.FrameBudget;
import io.github.jemmix.tdfa.core.budget.PatternTooLargeException;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.dialect.ClassTable;
import io.github.jemmix.tdfa.core.dialect.EscapeAlphabet;
import io.github.jemmix.tdfa.core.dialect.FlagBindings;
import io.github.jemmix.tdfa.core.dialect.Terminators;
import io.github.jemmix.tdfa.core.parser.ParseOptions;
import io.github.jemmix.tdfa.core.parser.ParseResult;
import io.github.jemmix.tdfa.core.parser.Parser;
import io.github.jemmix.tdfa.core.parser.PatternSyntaxException;
import io.github.jemmix.tdfa.core.report.CompileObserver;
import io.github.jemmix.tdfa.core.semantic.Resolve;
import io.github.jemmix.tdfa.core.unicode.UnicodeDataProvider;
import io.github.jemmix.tdfa.core.unicode.UnicodeProviders;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Thompson-style NFA with tagged epsilon transitions.
 *
 * Transitions come in two flavors:
 *  - symbol transitions: (from, to, CharClass)
 *  - epsilon transitions: (from, to, priority, tag, emptyMask) where:
 *      tag = 0 (none), +t (set tag t to current pos), -t (clear tag t)
 *      emptyMask = bit mask of zero-width assertions that gate this ε-edge
 *
 * Lower priority = preferred (leftmost-greedy ordering).
 *
 * Assertion bits in emptyMask:
 *   BEGIN_TEXT        = 1   ( ^  or  \A )
 *   END_TEXT          = 2   ( $  or  \z )
 *   WORD_BOUNDARY     = 4   ( \b )
 *   NO_WORD_BOUNDARY  = 8   ( \B )
 *
 * Based on paper Algorithm 2 (TNFA construction), simplified: ntags on alternation
 * paths is included; repetition is handled structurally.
 *
 * Construction is iterative (re2j's Compiler is too): an explicit
 * {@code BuildFrame} worklist — one frame per AST node in progress — drives
 * the minting of states and edges. The minting ORDER is part of the
 * contract (pre-body fresh() for repeats, concat children right-to-left,
 * alt branches left-to-right followed by their ntag chains), because it
 * fixes state numbering and thus the built NFA bit-for-bit. Nesting depth
 * (and the multiplicative {n,m} desugaring depth) costs heap, charged to
 * the transient compile RAM budget ({@link FrameBudget}), never JVM stack.
 */
public final class Tnfa {
    public static final int NO_TAG = 0;

    public final int stateCount;
    public final int[] epsFrom, epsTo, epsPri, epsTag, epsEmptyMask;
    /** Possessive-fork roles per ε-edge (see docs/possessive-quantifiers.md):
     *  0 = none, else {@code role + 1} where role = {@code (forkId << 1) | rank}
     *  (rank 0 = the fork's BODY entry, 1 = its EXIT). Compile-time only —
     *  the determinizer resolves the fork rule into the transition tables. */
    public final int[] epsForkRole;
    /** Possessive forks minted by this compile (≤ 16 — the closure's
     *  per-config fork bitset is an int, two bits per fork). */
    public final int possessiveForks;
    /** E7: forks minted by cutReject Atomic wraps (the `\X` cluster). The
     *  determinizer marks the artifact's ACCEPTING states whose accept
     *  configs carry such a fork's EXIT bit (Tdfa stateMeta bit 17); the
     *  runner rejects those accepts at a region-end cut when the cluster
     *  continues into the cut code point — java's XGrapheme fail-whole
     *  rule (docs/cluster-cut-by-region-end.md). */
    public final int cutRejectForks;
    public final int[] symFrom, symTo;
    public final CharClass[] symClass;
    public final int start, accept;
    public final int tagCount;
    public final int groupCount;
    public final boolean multiline;
    /**
     * True iff this NFA was built for a multi-valued compile (BT22 §3.1):
     * the fixed-tag pass was skipped (its single-value reconstruction
     * cannot serve per-iteration offset sequences) and the determinizer
     * keeps full occurrence histories, emitting append ops. The flag rides
     * the NFA — not a separate option plumbed through every determinizer
     * entry — because it changes the NFA build itself and everything
     * downstream (determinizer, materializer, artifact) reads one source.
     */
    public final boolean multiValuedTags;
    /**
     * The compile's {@link Semantics} — its interpretation policy —
     * riding the NFA beside {@link #multiValuedTags} as the single
     * source every downstream stage projects from, so no stage needs
     * a per-axis parameter at its entry. See {@link Semantics} for
     * the axis set, polarity, and membership rule.
     */
    public final Semantics semantics;
    public final boolean unicodeWordBoundary;
    public final int[] wordRanges;
    /** The grapheme-break inputs for {@code \b{g}} (null when the pattern
     *  does not consult the boundary — the tables resolve from the
     *  compile's provider only then). */
    public final GraphemeTables graphemeTables;
    public final Map<String, Integer> namedGroups;
    /**
     * Fixed-tag annotations per tag id (1-based; index 0 unused). {@code fixedBase[t] != 0}
     * means tag {@code t} was omitted from the NFA and its match-time value should be
     * reconstructed as {@code tag[fixedBase[t]] - fixedOffset[t]} (or NIL if the base is NIL).
     * Built by {@link io.github.jemmix.tdfa.core.ast.FixedTags} (BT22 §6.4).
     */
    public final int[] fixedBase;

    public final int[] fixedOffset;
    /**
     * Tags of dissolved groups (family 6 sub-family A, the
     * EMPTY_ITERATION_SPANS axis): a greedy min-0 loop quantifier
     * ({@code cmax >= 2} or unbounded) directly on a capture whose body
     * is all-zero-width and deterministic — java.util.regex's
     * {@code GroupCurly} rolls the zero-width iteration back to the
     * pre-curly bounds, so the pair reports NIL at every accept on the
     * java.util.regex reading, EMPTY_ITERATION_SPANS unset (the determinizer's
     * final-φ override). Parser-marked
     * (1-indexed, like {@link #fixedBase}); the fixed-tags pass keeps
     * these tags un-fixed and base-free (their final value is
     * protocol-NIL, not a reconstructable distance). {@code null} when
     * no group dissolved — every maximal-iteration compile (the axis
     * set), where the artifacts are bit-identical to pre-family-6
     * builds.
     */
    public final boolean[] dissolvedTags;
    /**
     * Tags of surfaced-final groups (family 6 sub-family B): a capture
     * under an UNBOUNDED greedy quantifier ({@code *}, {@code +},
     * {@code {n,}}) whose body can match empty through a choice point —
     * java.util.regex's {@code Prolog}+{@code Loop} reports the final
     * zero-width iteration, which the determinizer's same-position
     * closure subsumption cuts. The accepting kernels where the cut
     * fired surface the pair's writes as a final-φ SET_POS at the accept
     * position (mask-gated by the cut path's assertions). Parser-marked
     * (1-indexed); {@code null} when the axis is set (no cut recording, no
     * overrides — bit-identical artifacts).
     */
    public final boolean[] surfaceFinalTags;

    /**
     * java.util.regex's {@code hasSupplementary(pattern)} (the StartS/Start
     * selection — see {@code Parser#hasSupplementaryStarts} for the exact
     * flip rules), carried from the parse and frozen onto the
     * {@code Tdfa}: the runner ORs it into its candidate-scan pivot beside
     * the CODEPOINT_BOUNDARIES axis (an axis-unset compile whose pattern
     * flipped the fact scans codepoint-aligned starts exactly like
     * java's StartS).
     */
    public final boolean hasSupplementaryStarts;

    /** java's {@code matchRoot instanceof Begin} shape (see
     * {@code ParseResult#rootBeginAnchor()}): the pattern opens with a
     * bare root begin anchor — java compiles it without its {@code Start}
     * wrapper. Frozen onto the {@code Tdfa} beside
     * {@link #hasSupplementaryStarts}. */
    public final boolean rootBeginAnchor;

    // Zero-width assertion bits. BEGIN_TEXT/END_TEXT are LINE boundaries
    // (position 0 / end-of-input, plus after/before a terminator of the
    // compile's set — the (?m) flavor lives in which bit each ^/$ edge
    // requires); ABS_BEGIN/ABS_END are absolute (position 0 / end-of-input
    // only). FINAL_END is the plain-$ end rule: end of input, or immediately
    // before the final terminator run (java.util.regex $/\Z); it only ever
    // gates an edge when END_OF_TEXT_ONLY is unset (the RE2-lineage side
    // lowers plain $ to ABS_END, so the bit never appears there and the
    // position-flag tables keep their 64-cell stride).
    public static final int BEGIN_TEXT = 1;
    public static final int END_TEXT = 2;
    public static final int WORD_BOUNDARY = 4;
    public static final int NO_WORD_BOUNDARY = 8;
    public static final int ABS_BEGIN = 16;
    public static final int ABS_END = 32;
    public static final int FINAL_END = 64;
    /** {@code \G}: the previous match's end (an op-constant BASE, not a
     *  position predicate — it rides the generic walk's threaded bases and
     *  the scratch carrier's {@code prevMatchEnd}, never the position-flag
     *  tables; the run ladder routes artifacts that consult it through the
     *  generic walk, the region seams' posture). */
    public static final int PREV_MATCH_END = 128;
    /** {@code \b{g}}: a grapheme-cluster boundary — java's operational
     *  reading (live-JDK probed): the predicate scans clusters FORWARD from
     *  the previous match's end (matcher.last, 0-clamped — the \G base
     *  family) and answers TRUE at the region start or at/after the next
     *  boundary; the position `last` itself reads FALSE (java's own quirk,
     *  battery-pinned). Rides the position-flag cells like \G. */
    public static final int GRAPH_BOUNDARY = 256;
    /** Scoped {@code (?d)} bit family (docs/scoped-unix-lines.md): the
     *  unix-set twins of the line-anchor bits, minted only by mixed-scope
     *  compiles. FINAL_END_UNIX shares the DOLLAR_UNIX shape (the
     *  before-final-\n rule). */
    public static final int BEGIN_TEXT_UNIX = 512;
    public static final int END_TEXT_UNIX = 1024;
    public static final int FINAL_END_UNIX = 2048;
    /** The OTHER family: an explicit {@code (?-d)} under a unix-default
     *  compile (the UNIX_LINES flag) restores the JDK set — a third
     *  live set in one artifact (docs/scoped-unix-lines.md). */
    public static final int BEGIN_TEXT_OTHER = 4096;
    public static final int END_TEXT_OTHER = 8192;
    public static final int FINAL_END_OTHER = 16384;

    /** The RE2-lineage preset (every axis at its RE2-side value): the
     *  compile-entry default when a caller passes no explicit
     *  {@code Semantics} — the one named bundle in core (Tdfa's drifted
     *  seven-axis twin died with its legacy constructors); a preset is
     *  data, nothing branches on its identity. */
    private static final Semantics ALL_AXES = Semantics.of().unixLines().unicodeCase().codepointBoundaries()
        .emptyLastLine().endOfTextOnly().emptyIterationSpans().shorthandFold().terminators(Terminators.NL_ONLY)
        .spaceTable(ClassTable.SPACE_RE2).escapes(EscapeAlphabet.RE2_MINIMAL).flagBindings(FlagBindings.RE2);

    /** Fullest entry: the StartS-selection fact (see
     *  {@link #hasSupplementaryStarts}) rides beside the policy. */
    public Tnfa(int stateCount, int[] epsFrom, int[] epsTo, int[] epsPri, int[] epsTag, int[] epsEmptyMask,
        int[] epsForkRole, int possessiveForks, int cutRejectForks, int[] symFrom, int[] symTo, CharClass[] symClass,
        int start, int accept, int tagCount, int groupCount, boolean multiline, boolean unicodeWordBoundary,
        int[] wordRanges, GraphemeTables graphemeTables, Map<String, Integer> namedGroups, int[] fixedBase,
        int[] fixedOffset, boolean[] dissolvedTags, boolean[] surfaceFinalTags, boolean multiValuedTags,
        Semantics semantics, boolean hasSupplementaryStarts, boolean rootBeginAnchor) {
        this.stateCount = stateCount;
        this.epsFrom = epsFrom;
        this.epsTo = epsTo;
        this.epsPri = epsPri;
        this.epsTag = epsTag;
        this.epsEmptyMask = epsEmptyMask;
        this.epsForkRole = epsForkRole;
        this.possessiveForks = possessiveForks;
        this.cutRejectForks = cutRejectForks;
        this.symFrom = symFrom;
        this.symTo = symTo;
        this.symClass = symClass;
        this.start = start;
        this.accept = accept;
        this.tagCount = tagCount;
        this.groupCount = groupCount;
        this.multiline = multiline;
        this.multiValuedTags = multiValuedTags;
        this.semantics = semantics;
        this.unicodeWordBoundary = unicodeWordBoundary;
        this.wordRanges = wordRanges;
        this.graphemeTables = graphemeTables;
        this.namedGroups = namedGroups;
        this.fixedBase = fixedBase;
        this.fixedOffset = fixedOffset;
        this.dissolvedTags = dissolvedTags;
        this.surfaceFinalTags = surfaceFinalTags;
        this.hasSupplementaryStarts = hasSupplementaryStarts;
        this.rootBeginAnchor = rootBeginAnchor;
    }

    // ====== Builder / construction ======

    public static Tnfa compile(String pattern) {
        return compile(pattern, false, false, UnicodeProviders.get());
    }

    public static Tnfa compile(String pattern, boolean disableUnicodeGroups, boolean anchorBoth,
        UnicodeDataProvider provider) {
        return compile(pattern, disableUnicodeGroups, anchorBoth, provider, null);
    }

    public static Tnfa compile(String pattern, boolean disableUnicodeGroups, boolean anchorBoth,
        UnicodeDataProvider provider, CompileObserver observer) {
        return compile(pattern, disableUnicodeGroups, anchorBoth, provider, observer,
            new WorkMeter(Budgets.compileComputeTicks()));
    }

    /** Multi-valued twin of the plain entry (BT22 §3.1; see {@link #multiValuedTags}). */
    public static Tnfa compileMulti(String pattern, boolean disableUnicodeGroups, UnicodeDataProvider provider,
        CompileObserver observer, WorkMeter meter) {
        return compile(pattern, disableUnicodeGroups, false, true, ALL_AXES, provider, observer, meter);
    }

    /** Multi-valued twin with an explicit {@link Semantics} (see {@link #semantics}). */
    public static Tnfa compileMulti(String pattern, boolean disableUnicodeGroups, Semantics semantics,
        UnicodeDataProvider provider, CompileObserver observer, WorkMeter meter) {
        return compile(pattern, disableUnicodeGroups, false, true, semantics, provider, observer, meter);
    }

    /** {@code CANON_EQ} variant: the parse applies the canonical-equivalence
     *  rewrite (see {@code ParseOptions.canonEq}). */
    public static Tnfa compileMulti(String pattern, boolean disableUnicodeGroups, Semantics semantics,
        UnicodeDataProvider provider, CompileObserver observer, WorkMeter meter, boolean canonEq) {
        return compile(pattern, disableUnicodeGroups, false, true, semantics, provider, observer, meter, canonEq);
    }

    /**
     * Ledger variant: parse + TNFA build run on the CALLER's work meter
     * (typically forked from the compile's root ledger — see {@code
     * WorkMeter#fork}), so front-end work is debited against the same CPU
     * budget as every determinization attempt of the same compile.
     */
    public static Tnfa compile(String pattern, boolean disableUnicodeGroups, boolean anchorBoth,
        UnicodeDataProvider provider, CompileObserver observer, WorkMeter meter) {
        return compile(pattern, disableUnicodeGroups, anchorBoth, false, provider, observer, meter);
    }

    public static Tnfa compile(String pattern, boolean disableUnicodeGroups, boolean anchorBoth,
        boolean multiValuedTags, UnicodeDataProvider provider, CompileObserver observer, WorkMeter meter) {
        return compile(pattern, disableUnicodeGroups, anchorBoth, multiValuedTags, ALL_AXES, provider, observer, meter);
    }

    /**
     * Fullest entry: every pipeline knob, the compile's
     * {@link Semantics} included (see {@link #semantics}) — the policy
     * carries the inline-flag letter alphabet as a component (the
     * custom-surface seam: {@code Semantics.flagBindings(...)}; every
     * letter the alphabet does not bind rejects at the parse). The
     * legacy overloads above pass the RE2-lineage preset.
     */
    public static Tnfa compile(String pattern, boolean disableUnicodeGroups, boolean anchorBoth,
        boolean multiValuedTags, Semantics semantics, UnicodeDataProvider provider, CompileObserver observer,
        WorkMeter meter) {
        return compile(pattern, disableUnicodeGroups, anchorBoth, multiValuedTags, semantics, provider, observer, meter,
            false);
    }

    /** {@code CANON_EQ} variant: the parse applies the canonical-equivalence
     *  rewrite (see {@code ParseOptions.canonEq}). */
    public static Tnfa compile(String pattern, boolean disableUnicodeGroups, boolean anchorBoth,
        boolean multiValuedTags, Semantics semantics, UnicodeDataProvider provider, CompileObserver observer,
        WorkMeter meter, boolean canonEq) {
        // The overloads above accept a null observer ("no hook"); resolve
        // it to NONE once here so the stage callbacks below fire
        // unconditionally (the no-op pays a handful of virtual calls —
        // see CompileObserver's class doc).
        CompileObserver obs = CompileObserver.effective(observer);
        long t0 = System.nanoTime();
        // Front-end budget: ONE work meter (CPU, ticks) spans parse + TNFA
        // build so the pre-determinization surface is bounded too — the
        // parser's O(universe) fold-range scan ticks it, and the Builder's
        // state/edge creation ticks it AND accumulates weighted bytes
        // against the compile RAM budget (nested counted repeats can OOM
        // the JVM here before any determinization cap fires — e.g.
        // ((a{300}){300}){300} is rejected as a clean "pattern too large").
        // Determinization constructs its own meter per attempt (TdfaCompiler).
        // Parser-side projection of the compile's Semantics onto the
        // GRAMMAR-shaped axes (the carrier stays here; the parser package
        // sits below tnfa in the layer DAG): the fold-universe seed, the
        // letter alphabet and the escape readings. Every meaning-shaped
        // axis — the terminator set (the symbolic dot), the span protocol
        // (the family-6 marks), the \s table, the shorthand fold, the
        // shorthand/property tables and the fold expansion — is applied by
        // the meaning-resolution pass below, not mirrored here.
        ParseResult parsed = Parser.parseResult(pattern, disableUnicodeGroups, anchorBoth,
            ParseOptions.of().unicodeCase(semantics.isUnicodeCase()).flagBindings(semantics.flagBindings())
                .escapes(semantics.escapes()).canonEq(canonEq).compileUnixDefault(
                    semantics.terminators() == Terminators.NL_ONLY && semantics.flagBindings() == FlagBindings.JDK),
            provider, meter);
        obs.stage(CompileObserver.Stage.PARSE, System.nanoTime() - t0, parsed.tagCount());
        return fromParsed(parsed, multiValuedTags, semantics, provider, meter, obs);
    }

    /**
     * The IR entry — compile from a parse result instead of a pattern
     * string: the same meaning resolution, fixed-tags pass, TNFA build
     * and budget doctrine the string path runs, minus the parse. The
     * first rung of the engine-compat surface
     * ({@code docs/engine-compat-surface.md}): a producer that owns its
     * own syntax (a foreign grammar, a rewriter over the stock parse)
     * builds a {@link ParseResult} from the public AST vocabulary and
     * hands it here — the result carries the producer's facts (group
     * numbering, scan pivots) as given.
     *
     * <p>The IR can express exactly what the pipeline can compile:
     * symbolic {@code Ast.Dot} leaves are resolved against {@code
     * semantics.terminators()} here; there is no vocabulary for a
     * meaning the engine cannot run (backreferences, lookaround), so
     * producers reject those in their own grammar, with their own
     * wording. Bounds are validated — tag/group/named-group metadata
     * must be consistent with the tree — but the tier is machinery, not
     * a hostile-input boundary: a producer that lies about its
     * scan-pivot facts gets its own reading.
     */
    public static Tnfa compile(ParseResult parsed, boolean multiValuedTags, Semantics semantics,
        UnicodeDataProvider provider, CompileObserver observer, WorkMeter meter) {
        if (parsed == null) {
            throw new NullPointerException("parsed");
        }
        if (semantics == null) {
            throw new NullPointerException("semantics");
        }
        if (meter == null) {
            throw new NullPointerException("meter");
        }
        validate(parsed);
        return fromParsed(parsed, multiValuedTags, semantics, provider != null ? provider : UnicodeProviders.get(),
            meter, CompileObserver.effective(observer));
    }

    /** Structural validation of a producer-supplied parse result: the
     *  tree's tag numbers and the named-group metadata must be inside
     *  the result's own counters (the Builder and the determinizer size
     *  their arrays by those counters — an out-of-bounds tag would
     *  surface as an ArrayIndexOutOfBoundsException mid-compile, not a
     *  diagnosable rejection). Iterative walk: no stage of the
     *  front-end consumes JVM stack proportional to AST depth. */
    private static void validate(ParseResult parsed) {
        int tagCount = parsed.tagCount();
        int groupCount = parsed.groupCount();
        if (tagCount < 0 || groupCount < 0 || groupCount * 2 > tagCount) {
            throw new IllegalArgumentException("inconsistent parse result: " + groupCount + " groups need "
                + (groupCount * 2) + " tags, counted " + tagCount);
        }
        for (Map.Entry<String, Integer> e : parsed.namedGroups().entrySet()) {
            int g = e.getValue();
            if (g < 1 || g > groupCount) {
                throw new IllegalArgumentException(
                    "named group '" + e.getKey() + "' names group " + g + " outside 1.." + groupCount);
            }
        }
        ArrayDeque<Ast> work = new ArrayDeque<>();
        work.push(parsed.ast());
        while (!work.isEmpty()) {
            Ast e = work.pop();
            if (e instanceof Ast.Tag) {
                int t = ((Ast.Tag) e).tag;
                if (t < 1 || t > tagCount) {
                    throw new IllegalArgumentException("tag " + t + " outside 1.." + tagCount);
                }
            } else if (e instanceof Ast.Concat) {
                work.addAll(((Ast.Concat) e).children);
            } else if (e instanceof Ast.Alt) {
                work.addAll(((Ast.Alt) e).children);
            } else if (e instanceof Ast.Repeat) {
                work.push(((Ast.Repeat) e).body);
            }
        }
    }

    /** The shared tail of both entries: meaning resolution, the
     *  fixed-tags pass, and the TNFA build over the resolved tree. */
    private static Tnfa fromParsed(ParseResult parsed, boolean multiValuedTags, Semantics semantics,
        UnicodeDataProvider provider, WorkMeter meter, CompileObserver obs) {
        long t1 = System.nanoTime();
        // The quantified-cluster guard (the truncated-exit family's
        // refusal): runs on the PRE-resolution tree — the parse shapes
        // (ClassExpr, Symbol, the \X wrap's cutReject flag) are exactly
        // what it reads. First thing the tail does, so a refused pattern
        // never pays resolution or build.
        QuantifiedClusterGuard.check(parsed.ast());
        // The fork composition guard (the atomic-group and possessive
        // shapes of the same wall), on the same pre-resolution tree.
        ForkCompositionGuard.check(parsed.ast());
        // Meaning resolution — the one place the parse output's symbolic
        // parts (the dot, the foldable literal, the shorthand atoms) and
        // protocol marks (family 6, the zero-width-exit split) meet the
        // compile's policy. Runs BEFORE the fixed-tags pass: FixedTags
        // keeps a dissolved tag un-fixed (it reads the mark), and the marks
        // must be on the tree that pass annotates.
        Ast ast = Resolve.apply(
            parsed.ast(), new Resolve.Policy(semantics.terminators(), semantics.isEndOfTextOnly(),
                semantics.spaceTable(), semantics.isShorthandFold(), semantics.isEmptyIterationSpans()),
            provider, meter);
        // Multi-valued compiles keep the fixed-tag pass OFF: §6.4 drops the
        // fixed tags from the NFA and reconstructs ONE offset per tag at
        // match time — meaningless for a tag whose whole point is its
        // per-iteration offset SEQUENCE (and a fixed tag whose base is
        // multi-valued has no single value to derive from).
        int[] fixedBase;
        int[] fixedOffset;
        if (multiValuedTags) {
            fixedBase = new int[parsed.tagCount() + 1];
            fixedOffset = new int[parsed.tagCount() + 1];
        } else {
            FixedTags.apply(ast);
            fixedBase = new int[parsed.tagCount() + 1];
            fixedOffset = new int[parsed.tagCount() + 1];
            collectFixedAnnotations(ast, fixedBase, fixedOffset);
        }
        int tagCount = parsed.tagCount();
        boolean[] dissolved = collectMarked(ast, tagCount, false);
        boolean[] surfaced = collectMarked(ast, tagCount, true);
        if (Boolean.getBoolean("tdfa.debug")) {
            int n = 0;
            for (int t = 1; t <= tagCount; t++) {
                if (fixedBase[t] != 0) {
                    n++;
                }
            }
            if (n > 0) {
                System.err.println("[tdfa] fixed-tags: dropped " + n + "/" + tagCount);
            }
        }
        Builder b = new Builder(meter);
        int accept = b.fresh();
        int start = b.build(ast, accept);
        Tnfa nfa = b.build(start, accept, tagCount, parsed.groupCount(), parsed.multiline(), parsed.unicodeShorthand(),
            parsed.unicodeWordRanges(), parsed.graphemeTables(), parsed.namedGroups(), fixedBase, fixedOffset,
            dissolved, surfaced, multiValuedTags, semantics, parsed.hasSupplementaryStarts(), parsed.rootBeginAnchor());
        obs.stage(CompileObserver.Stage.TNFA, System.nanoTime() - t1, nfa.stateCount);
        return nfa;
    }

    /** Collect {@link Ast.Tag#fixedOn} / {@link Ast.Tag#fixedOffset} annotations into
     *  1-indexed arrays for forwarding to the TDFA compiler. Iterative
     *  worklist — the front-end puts no bound on AST depth, so no walk here
     *  may consume program stack proportional to it. */
    private static void collectFixedAnnotations(Ast root, int[] fixedBase, int[] fixedOffset) {
        ArrayDeque<Ast> work = new ArrayDeque<>();
        work.push(root);
        while (!work.isEmpty()) {
            Ast e = work.pop();
            if (e instanceof Ast.Tag) {
                Ast.Tag t = (Ast.Tag) e;
                if (t.fixedOn != 0) {
                    fixedBase[t.tag] = t.fixedOn;
                    fixedOffset[t.tag] = t.fixedOffset;
                }
            } else if (e instanceof Ast.Concat) {
                work.addAll(((Ast.Concat) e).children);
            } else if (e instanceof Ast.Alt) {
                work.addAll(((Ast.Alt) e).children);
            } else if (e instanceof Ast.Repeat) {
                work.push(((Ast.Repeat) e).body);
            }
        }
    }

    /** Collect the meaning-resolution pass's family-6 marks — sub-family A
     *  ({@link Ast.Tag#dissolved}) or B ({@link Ast.Tag#surfaceFinal})
     *  per the flag — into a 1-indexed array for the determinizer's
     *  final-φ overrides; {@code null} when nothing marked (every
     *  maximal-iteration compile (the axis set) — the field stays absent,
     *  not empty, so identity
     *  checks are one reference test). Iterative worklist like
     *  {@link #collectFixedAnnotations}: pre-desugar AST, each Tag
     *  visited exactly once, no stack recursion.
     */
    private static boolean[] collectMarked(Ast root, int tagCount, boolean surface) {
        boolean[] marked = null;
        ArrayDeque<Ast> work = new ArrayDeque<>();
        work.push(root);
        while (!work.isEmpty()) {
            Ast e = work.pop();
            if (e instanceof Ast.Tag) {
                if (surface ? ((Ast.Tag) e).surfaceFinal : ((Ast.Tag) e).dissolved) {
                    if (marked == null) {
                        marked = new boolean[tagCount + 1];
                    }
                    marked[((Ast.Tag) e).tag] = true;
                }
            } else if (e instanceof Ast.Concat) {
                work.addAll(((Ast.Concat) e).children);
            } else if (e instanceof Ast.Alt) {
                work.addAll(((Ast.Alt) e).children);
            } else if (e instanceof Ast.Repeat) {
                work.push(((Ast.Repeat) e).body);
            }
        }
        return marked;
    }

    private static final class Builder {
        final List<int[]> eps = new ArrayList<>(); // [from, to, pri, tag, emptyMask, forkRole+1]
        /** Possessive forks minted so far (the Repeat dispatch mints one
         *  per possessive construct; ≤ 16 — the closure's per-config
         *  bitset is an int). */
        int possessiveForks;
        /** E7: forks minted by cutReject Atomic wraps (the \X cluster) —
         *  see Tnfa.cutRejectForks. */
        int cutRejectForks;
        final List<int[]> syms = new ArrayList<>(); // [from, to]
        final List<CharClass> symClasses = new ArrayList<>();
        int counter = 0;
        /** Shared with the parser (see Tnfa.compile): one CPU budget for
         *  the whole front-end; every builder action ticks it. */
        final WorkMeter meter;
        /** Weighted bytes of everything minted so far (states + edges,
         *  through BudgetWeights) against the compile RAM budget. */
        long weightedBytes = 0;

        final long memBudget;

        Builder(WorkMeter meter) {
            this.meter = meter;
            this.memBudget = Budgets.compileMemoryBytes();
        }

        private void charge(int bytes) {
            if ((weightedBytes += bytes) > memBudget) {
                throw new PatternTooLargeException(
                    "pattern too large: TNFA construction exceeds the compile memory budget (" + weightedBytes
                        + " weighted bytes for " + counter + " states — raise -D" + Budgets.COMPILE_MEMORY_PROP + ")");
            }
        }

        int fresh() {
            meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
            charge(BudgetWeights.TNFA_STATE_BYTES);
            return counter++;
        }

        void eps(int from, int to, int pri) {
            meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
            charge(BudgetWeights.TNFA_EPS_EDGE_BYTES);
            eps.add(new int[]{from, to, pri, NO_TAG, 0, 0});
        }

        void taggedEps(int from, int to, int pri, int tag) {
            meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
            charge(BudgetWeights.TNFA_EPS_EDGE_BYTES);
            eps.add(new int[]{from, to, pri, tag, 0, 0});
        }

        void anchorEps(int from, int to, int pri, int emptyMask) {
            meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
            charge(BudgetWeights.TNFA_EPS_EDGE_BYTES);
            eps.add(new int[]{from, to, pri, NO_TAG, emptyMask, 0});
        }

        /** A possessive fork's ε-edge: {@code role} = (forkId << 1) | rank
         *  (rank 0 BODY, 1 EXIT); stored as role+1 (0 = none). */
        void forkEps(int from, int to, int pri, int role) {
            meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
            charge(BudgetWeights.TNFA_EPS_EDGE_BYTES);
            eps.add(new int[]{from, to, pri, NO_TAG, 0, role + 1});
        }

        void sym(int from, int to, CharClass cc) {
            meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
            charge(BudgetWeights.TNFA_SYM_EDGE_BYTES);
            syms.add(new int[]{from, to});
            symClasses.add(cc);
        }

        /** One node in progress on the explicit build stack. DISPATCH frames
         *  carry a node to enter; the other kinds are continuations that
         *  resume when the child they spawned completes. */
        private static final class BuildFrame {
            static final int DISPATCH = 0; // entering a node
            static final int CONCAT = 1; // threading children right-to-left
            static final int ALT = 2; // branches left-to-right, ntag prefixes
            static final int QUEST = 3; // e? awaiting body entry
            static final int STAR_NULLABLE = 4; // e* with nullable body: (e+)? shape
            static final int STAR_PLAIN = 5; // e* with non-nullable body: hub loop
            static final int PLUS = 6; // e+
            static final int BOUNDED_ZWE = 7; // marked {n,m}/{n,}: zero-width-exit split copies
            static final int WRAP_FORK = 8; // possessive: wrap the built construct's entry in a BODY-stamped ε
            static final int ATOMIC = 9; // (?>X): fork-stamped QUEST shape — body edge BODY, exit edge EXIT

            int kind = DISPATCH;
            Ast node; // DISPATCH/CONCAT/ALT: the node; repeat kinds: the body
            int entryTo;
            // repeat priorities (greedy/lazy) and the state freshened pre-body
            int bodyPri, skipPri;
            int s; // QUEST: s; STAR_NULLABLE: hub; STAR_PLAIN: s0; PLUS: loopBack
            int hub; // STAR_PLAIN: the loop hub
            /** Fork count when the loop body's construction started: the
             *  forks minted INSIDE the body (a plain loop over an atomic
             *  body — \X+ — mints the atom's cut fork). The loop's EXIT
             *  edge carries the body fork's ENTER stamp (rank 3: set the
             *  body bit) so the exit path reads completed-and-exited (body
             * + exit — the backtrack point, immune to the give-back's
             * pure-exit drop), where the possessive wraps' exit chains
             * stay exit-only and commit. */
            int forkLo;
            // CONCAT scratch: children, next index (descending), threaded entry
            List<Ast> ch;
            int idx;
            int cur;
            // ALT scratch
            int newStart;
            List<BitSet> branchGroups;
            BitSet union;
            // BOUNDED_ZWE scratch (finding 2): the unit plan and threading
            int zweIn; // chain source awaiting an edge to the current unit's entry (-1 = none)
            int zweExit; // current unit's copy-exit node X
            int zweCtl = -1; // optional unit's controller C (enter edge pending); -1 = mandatory
            int zweEntry = -1; // the quantifier's overall entry (first unit's entry)
            int zweLo; // node-range start of the current unit's body fragment
            // possessive fork roles for this construct (0 = none — fork 0's
            // BODY role is 0, so the frames carry the ENCODED roles and the
            // stamping sites pass them through forkEps, whose +1 storage
            // keeps 0 = unstamped). The encoding: (forkId << 2) | rank —
            // rank 0 = BODY (entry), 1 = EXIT (skip/hub), 2 = ITERATE (the
            // loop's back edge: an iteration completed — the closure's
            // give-back fires there); the ITERATE stamps add | 2 at the
            // stamping site.
            int forkBody, forkExit;
            // WRAP_FORK: the bounded desugar's exit hub (-1 = the loop shapes,
            // whose skip edges already carry the fork's EXIT role)
            int exitHub = -1;
            int zweDone; // completed units
            int zweUnits; // total units (mandatory + optional + the {n,} plus tail)
            int zweMandatory; // mandatory split units
            boolean zweTail; // {n,}: the last unit is the plus tail (no split)
            // finding 2's unbounded mirror: PLUS/STAR_NULLABLE bodies over
            // nullable-with-choice fragments split their pure-ε completions
            // to the quantifier exit (the loop guard), at the body's own
            // node-range start
            boolean zweSplit;
        }

        /** Returns entry state of sub-NFA that flows into {@code entryTo}.
         *  Explicit-frame worklist: a DISPATCH frame enters a node; each
         *  container/repeat converts to a continuation frame that resumes
         *  when the child it spawned completes. The order in which
         *  fresh()/eps()/sym()/anchorEps()/taggedEps() fire is fixed by the
         *  per-shape dispatch and resume steps below and is part of the
         *  construction contract (it determines state numbering).
         *  Continuation frames are charged to the transient compile RAM
         *  budget while they live on the stack. */
        int build(Ast root, int entryToRoot) {
            FrameBudget frames = FrameBudget.create();
            ArrayDeque<BuildFrame> stack = new ArrayDeque<>();
            int result = 0;
            pushNode(stack, root, entryToRoot);
            while (!stack.isEmpty()) {
                BuildFrame f = stack.pop();
                if (f.kind == BuildFrame.DISPATCH) {
                    Ast e = f.node;
                    int leaf = buildLeaf(e, f.entryTo);
                    if (leaf >= 0) {
                        result = leaf;
                        continue;
                    }
                    if (e instanceof Ast.Concat) {
                        List<Ast> ch = ((Ast.Concat) e).children;
                        if (ch.isEmpty()) {
                            result = f.entryTo;
                            continue;
                        }
                        f.kind = BuildFrame.CONCAT;
                        f.ch = ch;
                        f.idx = ch.size() - 1;
                        f.cur = f.entryTo;
                        frames.push();
                        stack.push(f);
                        pushNode(stack, ch.get(f.idx), f.cur);
                        continue;
                    }
                    if (e instanceof Ast.Alt) {
                        // Build all alternatives flowing into entryTo with descending priority.
                        // For POSIX (BT19 §7.3): prepend ntag (negative-tag) sub-automata to each
                        // branch for groups that exist in OTHER branches but not this one. This
                        // guarantees the U-tree prefix property and encodes "no match" structurally
                        // so POSIX comparison can pick the correct alternative.
                        List<Ast> ch = ((Ast.Alt) e).children;
                        int newStart = fresh();
                        // Compute groups per branch and union.
                        List<BitSet> branchGroups = new ArrayList<>();
                        BitSet union = new BitSet();
                        for (Ast child : ch) {
                            BitSet g = new BitSet();
                            collectGroups(child, g);
                            branchGroups.add(g);
                            union.or(g);
                        }
                        if (ch.isEmpty()) {
                            result = newStart;
                            continue;
                        }
                        f.kind = BuildFrame.ALT;
                        f.ch = ch;
                        f.idx = 0;
                        f.newStart = newStart;
                        f.branchGroups = branchGroups;
                        f.union = union;
                        frames.push();
                        stack.push(f);
                        pushNode(stack, ch.get(0), f.entryTo);
                        continue;
                    }
                    if (e instanceof Ast.Atomic) {
                        // (?>X): the fork-stamped QUEST shape (docs/atomic-groups.md).
                        // The fork id mints here; the resume stamps the two edges.
                        if (possessiveForks >= 12) {
                            throw new PatternSyntaxException("too many atomic/possessive forks (max 12 per pattern)");
                        }
                        // E7: the \X wrap's fork joins cutRejectForks — the
                        // determinizer marks its exit accepts (Ast.Atomic.cutReject).
                        if (((Ast.Atomic) e).cutReject) {
                            cutRejectForks |= 1 << possessiveForks;
                        }
                        int fb = possessiveForks << 2;
                        f.kind = BuildFrame.ATOMIC;
                        f.node = ((Ast.Atomic) e).body;
                        f.forkBody = fb;
                        f.forkExit = fb | 1;
                        f.s = fresh(); // the entry decision (BODY-stamped, NO skip)
                        f.hub = fresh(); // the body's exit hub (EXIT-stamped reset)
                        possessiveForks++;
                        frames.push();
                        stack.push(f);
                        pushNode(stack, ((Ast.Atomic) e).body, f.hub);
                        continue;
                    }
                    // Ast.Repeat — dispatch by shape (see the per-kind resume steps).
                    Ast.Repeat r = (Ast.Repeat) e;
                    Ast body = r.body;
                    int min = r.min, max = r.max;
                    // Greedy: prefer BODY/REPEAT (pri 1) over SKIP/EXIT (pri 2).
                    // Lazy:   prefer SKIP/EXIT   (pri 1) over BODY/REPEAT (pri 2).
                    boolean lazy = !r.greedy;
                    int bodyPri = lazy ? 2 : 1;
                    int skipPri = lazy ? 1 : 2;
                    if (r.possessive) {
                        if (possessiveForks >= 12) {
                            throw new PatternSyntaxException("too many possessive quantifiers (max 12 per pattern)");
                        }
                        f.forkBody = possessiveForks << 2;
                        f.forkExit = f.forkBody | 1;
                        possessiveForks++;
                        // The entry wrap: the construct's FIRST body iteration is
                        // entered directly (no hub crossing), so its alternation
                        // paths would carry no fork bits and escape the rule.
                        // Wrapping the entry stamps BODY on everything below.
                        // The loop shapes (e?+, e*+, e++) stamp the fork's EXIT
                        // role on their own skip edges — the loop's exit IS the
                        // construct's exit. The bounded desugar ({n}, {n,} n>=2,
                        // {n,m}) has no such edge: its copies and tail complete
                        // into the continuation through plain or inner-fork
                        // edges, so the wrap owns the EXIT HUB as well — java's
                        // own desugar, x{m,n}+ == (?>x{m,n}), the atomic shape.
                        // The continuation crosses the hub's EXIT edge and
                        // carries the fork's exit bit, which the step's
                        // give-back can drop (a{1,2}+a on "aa" would otherwise
                        // match [0,2) where java fails).
                        boolean loop = (min == 0 && (max == 1 || max == Integer.MAX_VALUE || max == 0))
                            || (min == 1 && max == Integer.MAX_VALUE);
                        if (!loop && !r.zeroWidthExit) {
                            f.exitHub = fresh();
                        }
                        BuildFrame wf = new BuildFrame();
                        wf.kind = BuildFrame.WRAP_FORK;
                        wf.forkBody = f.forkBody;
                        wf.forkExit = f.forkExit;
                        wf.entryTo = f.entryTo;
                        wf.exitHub = f.exitHub;
                        frames.push();
                        stack.push(wf);
                    }
                    if (min == 0 && max == 1) {
                        // e? : newStart -(pri bodyPri)-> body -> entryTo ; newStart -(pri skipPri)-> [ntags] -> entryTo
                        f.kind = BuildFrame.QUEST;
                        f.node = body;
                        f.bodyPri = bodyPri;
                        f.skipPri = skipPri;
                        f.s = fresh();
                        frames.push();
                        stack.push(f);
                        pushNode(stack, body, f.entryTo);
                        continue;
                    }
                    if (min == 0 && max == Integer.MAX_VALUE) {
                        // e* : loop. ntags only on the INITIAL skip (0 iterations); subsequent
                        // exits from the loop hub do NOT re-emit ntags because the group already
                        // matched in a prior iteration (BT19 §7.3 — ntag represents no-match).
                        //
                        // Topology mirrors re2j's Compiler.star(), which has two shapes:
                        //
                        // (a) NON-nullable body — one shared hub that both the body's exit
                        //     and the initial entry pass through, deciding iterate-vs-exit
                        //     (re2j Prog loop()). A SPLIT entry/loop variant would let an
                        //     OUTER repeat's re-entry path (which crosses the group's
                        //     open-tag edge and arrives at this star's ENTRY node) find it
                        //     unvisited and steal the ε-closure slot, so the surviving
                        //     continuation would carry a RE-OPENED group tag — reporting the
                        //     last iteration's span for shapes like (a*?)*? on "aaa"
                        //     (g1=[2,3) where re2j reports [0,3)). The shared hub kills the
                        //     outer re-entry at an already-visited node — re2j's observable
                        //     priority — and the plain continuation wins.
                        //
                        // (b) NULLABLE body — (f+)? (re2j: "When f1 can match an empty
                        //     string, f1* must be implemented as (f1+)? to get the priority
                        //     match order correct"): a quest whose body-side enters the
                        //     plus's body DIRECTLY, with the iterate/exit hub only at the
                        //     body's exit. This keeps the enter-body-ε-through-exit accept
                        //     at the TOP of the priority order with the group's close tag
                        //     traversed (re2j (a*?)* on "aaa" = [0,0) g1=[0,0)), which a
                        //     plain hub loop cannot: the ε-pass collapses into the hub
                        //     dedup and the surviving accept loses to the body's rune.
                        if (isNullable(body)) {
                            f.kind = BuildFrame.STAR_NULLABLE;
                            f.node = body;
                            f.bodyPri = bodyPri;
                            f.skipPri = skipPri;
                            f.s = fresh(); // plus loop hub (at body exit)
                            f.zweSplit = r.zeroWidthExit; // finding 2's unbounded mirror
                            f.zweLo = counter;
                            f.forkLo = possessiveForks;
                            frames.push();
                            stack.push(f);
                            pushNode(stack, body, f.s);
                        } else {
                            f.kind = BuildFrame.STAR_PLAIN;
                            f.node = body;
                            f.bodyPri = bodyPri;
                            f.skipPri = skipPri;
                            f.s = fresh(); // pre-loop decision: initial skip vs enter
                            f.hub = fresh(); // loop hub: iterate vs exit
                            f.forkLo = possessiveForks;
                            frames.push();
                            stack.push(f);
                            pushNode(stack, body, f.hub);
                        }
                        continue;
                    }
                    if (min == 1 && max == Integer.MAX_VALUE) {
                        // e+ : body followed by e* (the e* uses the lazy/greedy preference)
                        f.kind = BuildFrame.PLUS;
                        f.node = body;
                        f.bodyPri = bodyPri;
                        f.skipPri = skipPri;
                        f.s = fresh();
                        f.zweSplit = r.zeroWidthExit; // finding 2's unbounded mirror
                        f.zweLo = counter;
                        f.forkLo = possessiveForks;
                        frames.push();
                        stack.push(f);
                        pushNode(stack, body, f.s);
                        continue;
                    }
                    // Finding 2 (campaign 2026-10-16): a marked bounded repeat
                    // over a nullable-with-choice body builds through the
                    // zero-width-exit split instead of the plain structural
                    // desugar — java's Prolog+Loop guard exits after any
                    // zero-width iteration, the plain copies permit [ε, consume]
                    // paths java never explores (see BOUNDED_ZWE).
                    if (r.zeroWidthExit) {
                        f.kind = BuildFrame.BOUNDED_ZWE;
                        f.node = body;
                        f.bodyPri = bodyPri;
                        f.skipPri = skipPri;
                        f.zweTail = max == Integer.MAX_VALUE;
                        f.zweMandatory = f.zweTail ? min - 1 : min;
                        f.zweUnits = f.zweMandatory + (f.zweTail ? 1 : max - min);
                        f.zweIn = -1;
                        f.zweDone = 0;
                        frames.push();
                        stack.push(f);
                        zweNextUnit(f, stack);
                        continue;
                    }
                    // Bounded repetitions {n}, {n,}, {n,m} — desugar via concatenation + tail.
                    // (We desugar rather than implementing the paper's bounded-rep construction literally;
                    //  tags are duplicated, which is acceptable for our subset.)
                    // {0,0} falls through as bare Empty: neither the body's tags nor
                    // its ntags are emitted. Sound because a group's tags are
                    // syntactically unique (allocated at its '(' alone), so no other
                    // construction can ever write them — there is no stale value to
                    // kill, and the group simply reports NIL. The asymmetry with the
                    // quest case (which meticulously emits ntags) is deliberate: there
                    // is nothing below an empty body to poison.
                    if (min == 0 && max == 0) {
                        pushNode(stack, new Ast.Empty(), f.entryTo);
                        continue;
                    }
                    Ast.Repeat tail = null;
                    if (max == Integer.MAX_VALUE) {
                        // {n,} = (n-1) copies followed by body+  — NOT body*.
                        // re2j's Simplify general case ("x{4,} is xxxx+"): a PLUS tail
                        // guarantees one real iteration, and a nullable body's empty
                        // RE-iteration is cut by the pike pc-dedup (the plus entry pc
                        // is revisited), so the last NON-EMPTY capture survives —
                        // (a?){2,} on "aa" reports g1="a". A STAR tail instead lets
                        // the greedy first-iteration-empty write an empty capture
                        // (g1=""), diverging from re2j.
                        // min >= 2 here ({0,} star and {1,} plus have their own cases).
                        tail = new Ast.Repeat(body, 1, Integer.MAX_VALUE, r.greedy);
                        tail.possessive = r.possessive;
                    } else if (max > min) {
                        // {n,m} = mandatory + RIGHT-NESTED optional suffix (x(x(x)?)?)?,
                        // exactly re2j Simplify's shape ("x{2,5} = xx(x(x(x)?)?)?").
                        // A FLAT tail (B?B?B?) is match-equivalent but resolves
                        // the priority tie "enter the next optional copy" vs "extend the
                        // current copy's inner lazy body" the OPPOSITE way: nested-lazy
                        // captures then report the extended span while re2j/JDK report
                        // the next copy's (e.g. ((a{1,2}?c?){0,5}?)d on "aad": re2j/JDK
                        // report g2="a" — two outer iterations — a flat tail reports
                        // g2="aa").
                        tail = new Ast.Repeat(body, 0, 1, r.greedy);
                        tail.possessive = r.possessive;
                        for (int i = min + 1; i < max; i++) {
                            tail =
                                new Ast.Repeat(new Ast.Concat(Collections.unmodifiableList(Arrays.asList(body, tail))),
                                    0, 1, r.greedy);
                            tail.possessive = r.possessive;
                        }
                    }
                    // Build the copies FLAT through a concat frame: {n,}
                    // carries min-1 copies (the plus tail is the n-th
                    // iteration and beyond); {n,m} carries min copies and
                    // the optional suffix. Pass-through otherwise: no
                    // continuation frame for the Repeat itself.
                    int copies = max == Integer.MAX_VALUE ? min - 1 : min;
                    BuildFrame cf = new BuildFrame();
                    cf.kind = BuildFrame.CONCAT;
                    cf.ch = new ArrayList<>(copies + 1);
                    for (int i = 0; i < copies; i++) {
                        cf.ch.add(body);
                    }
                    if (tail != null) {
                        cf.ch.add(tail);
                    }
                    cf.idx = cf.ch.size() - 1;
                    // The possessive bounded wrap's exit hub: the copies and
                    // the tail complete INTO the hub; the WRAP_FORK resume
                    // stamps its edge to the continuation with the fork's
                    // EXIT role (the atomic shape — see the possessive branch).
                    cf.entryTo = f.exitHub >= 0 ? f.exitHub : f.entryTo;
                    frames.push();
                    stack.push(cf);
                    pushNode(stack, cf.ch.get(cf.idx), cf.entryTo);
                    continue;
                }
                if (f.kind == BuildFrame.CONCAT) {
                    // build right-to-left: the completed child's entry becomes the
                    // next (leftward) child's exit
                    f.cur = result;
                    f.idx--;
                    if (f.idx >= 0) {
                        stack.push(f);
                        pushNode(stack, f.ch.get(f.idx), f.cur);
                    } else {
                        result = f.cur;
                        frames.pop();
                    }
                    continue;
                }
                if (f.kind == BuildFrame.ALT) {
                    int altStart = result;
                    // Prepend ntags for missing groups (in union but not in this branch).
                    BitSet missing = (BitSet) f.union.clone();
                    missing.andNot(f.branchGroups.get(f.idx));
                    for (int g = missing.length(); (g = missing.previousSetBit(g - 1)) >= 0;) {
                        int ntagState = fresh();
                        int closeTag = 2 * g; // close tag of group g (positive number)
                        taggedEps(ntagState, altStart, 1, -closeTag); // negative = nil
                        altStart = ntagState;
                    }
                    eps(f.newStart, altStart, f.idx + 1);
                    f.idx++;
                    if (f.idx < f.ch.size()) {
                        stack.push(f);
                        pushNode(stack, f.ch.get(f.idx), f.entryTo);
                    } else {
                        result = f.newStart;
                        frames.pop();
                    }
                    continue;
                }
                if (f.kind == BuildFrame.ATOMIC) {
                    int bodyStart = result;
                    // The body is MANDATORY (java: a failed body fails the
                    // group — no skip edge), and the lock is the fork's
                    // first-live-edge rule inside the body. The EXIT edge
                    // sits at the body's exit: leaving the fork RESETS its
                    // bits (committing out), so continuation configs never
                    // carry stale fork membership.
                    forkEps(f.s, bodyStart, 1, f.forkBody);
                    forkEps(f.hub, f.entryTo, 1, f.forkExit);
                    result = f.s;
                    frames.pop();
                    continue;
                }
                if (f.kind == BuildFrame.WRAP_FORK) {
                    int w = fresh();
                    forkEps(w, result, 1, f.forkBody);
                    if (f.exitHub >= 0) {
                        // The bounded desugar's exit hub: every completion path
                        // of the wrapped construct arrives here and crosses one
                        // EXIT-stamped edge into the continuation — x{m,n}+ is
                        // (?>x{m,n}), the atomic shape. Without it the
                        // continuation keeps the fork's BODY bit and the step's
                        // give-back cannot drop it.
                        forkEps(f.exitHub, f.entryTo, 1, f.forkExit);
                    }
                    result = w;
                    frames.pop();
                    continue;
                }
                if (f.kind == BuildFrame.QUEST) {
                    int bodyStart = result;
                    if (f.forkBody != 0 || f.forkExit != 0) {
                        forkEps(f.s, bodyStart, f.bodyPri, f.forkBody);
                    } else {
                        eps(f.s, bodyStart, f.bodyPri);
                    }
                    // Initial skip path: prepend ntags for body groups (0 iterations ⇒ no match).
                    int skipTarget = ntagChain(f.node, f.entryTo);
                    if (f.forkBody != 0 || f.forkExit != 0) {
                        forkEps(f.s, skipTarget, f.skipPri, f.forkExit);
                    } else {
                        eps(f.s, skipTarget, f.skipPri);
                    }
                    result = f.s;
                    frames.pop();
                    continue;
                }
                if (f.kind == BuildFrame.STAR_NULLABLE) {
                    int bodyStart = result;
                    if (f.zweSplit) {
                        // finding 2's unbounded mirror: a zero-width iteration
                        // exits the star (java's Loop guard) carrying its tag
                        // writes at the body's own branch priority
                        bodyStart = zweSplit(result, f.s, f.entryTo, f.zweLo);
                    }
                    int hub = f.s;
                    boolean pfork = f.forkBody != 0 || f.forkExit != 0;
                    if (pfork) {
                        forkEps(hub, bodyStart, f.bodyPri, f.forkBody | 2); // iterate (no ntag; group already matched)
                        forkEps(hub, f.entryTo, f.skipPri, f.forkExit); // or exit (no ntag)
                    } else if (possessiveForks > f.forkLo) {
                        // E1/kernel-split (docs/fuzz-jur-2026-11-25.md): a
                        // plain greedy loop over a forked body — the exit
                        // edge carries the body fork's ENTER stamp: the exit
                        // path reads completed-and-exited (body+exit — the
                        // BACKTRACK point, immune to the give-back's
                        // pure-exit drop), the loop's give-back semantics.
                        eps(hub, bodyStart, f.bodyPri);
                        forkEps(hub, f.entryTo, f.skipPri, (f.forkLo << 2) | 3);
                    } else {
                        eps(hub, bodyStart, f.bodyPri);
                        eps(hub, f.entryTo, f.skipPri);
                    }
                    int s0 = fresh(); // quest: skip vs enter the plus
                    if (pfork) {
                        forkEps(s0, bodyStart, f.bodyPri, f.forkBody);
                    } else {
                        eps(s0, bodyStart, f.bodyPri);
                    }
                    int skipFromStart = ntagChain(f.node, f.entryTo);
                    if (pfork) {
                        forkEps(s0, skipFromStart, f.skipPri, f.forkExit);
                    } else {
                        eps(s0, skipFromStart, f.skipPri);
                    }
                    result = s0;
                    frames.pop();
                    continue;
                }
                if (f.kind == BuildFrame.STAR_PLAIN) {
                    int bodyStart = result;
                    boolean pfork = f.forkBody != 0 || f.forkExit != 0;
                    if (pfork) {
                        // ENTER (rank 3): the initial entry ROUTES THROUGH the
                        // shared hub (the topology the capture/reset semantics
                        // need — the re2j loop() shape, see the star comment
                        // above), so the hub's ITERATE edge is crossed at the
                        // FIRST body entry too. The rank tells the closure this
                        // crossing is an entry, not a completed iteration: the
                        // iterate-fire is suppressed for the fork within this
                        // closure (enteredNow). A hub config that arrived via
                        // a symbol step — a genuine completion — sees no rank-3
                        // crossing and fires.
                        forkEps(f.s, f.hub, f.bodyPri, f.forkBody | 3); // enter the loop (greedy) / skip (lazy)
                    } else {
                        eps(f.s, f.hub, f.bodyPri);
                    }
                    int skipFromStart = ntagChain(f.node, f.entryTo);
                    if (pfork) {
                        forkEps(f.s, skipFromStart, f.skipPri, f.forkExit);
                    } else {
                        eps(f.s, skipFromStart, f.skipPri);
                    }
                    if (pfork) {
                        forkEps(f.hub, bodyStart, f.bodyPri, f.forkBody | 2); // iterate (no ntag; group already matched)
                        forkEps(f.hub, f.entryTo, f.skipPri, f.forkExit); // or exit
                    } else if (possessiveForks > f.forkLo) {
                        // E1/kernel-split — see the STAR_NULLABLE twin's comment.
                        eps(f.hub, bodyStart, f.bodyPri);
                        forkEps(f.hub, f.entryTo, f.skipPri, (f.forkLo << 2) | 3);
                    } else {
                        eps(f.hub, bodyStart, f.bodyPri);
                        eps(f.hub, f.entryTo, f.skipPri);
                    }
                    result = f.s;
                    frames.pop();
                    continue;
                }
                if (f.kind == BuildFrame.PLUS) {
                    int bodyStart = result;
                    if (f.zweSplit) {
                        // finding 2's unbounded mirror: a zero-width iteration
                        // exits the plus (java's Loop guard) carrying its tag
                        // writes at the body's own branch priority
                        bodyStart = zweSplit(result, f.s, f.entryTo, f.zweLo);
                    }
                    boolean pfork = f.forkBody != 0 || f.forkExit != 0;
                    if (pfork) {
                        forkEps(f.s, bodyStart, f.bodyPri, f.forkBody | 2);
                        forkEps(f.s, f.entryTo, f.skipPri, f.forkExit);
                    } else if (possessiveForks > f.forkLo) {
                        // E1/kernel-split — see the STAR_NULLABLE twin's comment.
                        eps(f.s, bodyStart, f.bodyPri);
                        forkEps(f.s, f.entryTo, f.skipPri, (f.forkLo << 2) | 3);
                    } else {
                        eps(f.s, bodyStart, f.bodyPri);
                        eps(f.s, f.entryTo, f.skipPri);
                    }
                    result = bodyStart;
                    frames.pop();
                    continue;
                }
                if (f.kind == BuildFrame.BOUNDED_ZWE) {
                    boolean tailUnit = f.zweTail && f.zweDone == f.zweUnits - 1;
                    if (tailUnit) {
                        // the {n,} plus tail's fragment entry — its own loop
                        // machinery (same-position re-entry dedup) models the
                        // guard for the unbounded iterations
                        if (f.zweIn >= 0) {
                            eps(f.zweIn, result, 1);
                            f.zweIn = -1;
                        }
                        result = f.zweEntry;
                        frames.pop();
                        continue;
                    }
                    // split the just-built copy: pure-ε completions re-route to
                    // the quantifier exit, consuming paths keep the copy exit
                    int pure = zweSplit(result, f.zweExit, f.entryTo, f.zweLo);
                    if (f.zweCtl >= 0) {
                        if (f.forkBody != 0 || f.forkExit != 0) {
                            forkEps(f.zweCtl, pure, f.bodyPri, f.forkBody);
                        } else {
                            eps(f.zweCtl, pure, f.bodyPri);
                        }
                        f.zweCtl = -1;
                    }
                    if (f.zweIn >= 0) {
                        eps(f.zweIn, pure, 1);
                        f.zweIn = -1;
                    } else if (f.zweEntry < 0) {
                        f.zweEntry = pure;
                    }
                    f.zweDone++;
                    if (f.zweDone >= f.zweUnits) {
                        eps(f.zweExit, f.entryTo, 1); // the last copy's exit joins the quantifier exit
                        result = f.zweEntry;
                        frames.pop();
                        continue;
                    }
                    f.zweIn = f.zweExit;
                    stack.push(f);
                    zweNextUnit(f, stack);
                    continue;
                }
                throw new IllegalStateException("unknown build frame kind: " + f.kind);
            }
            return result;
        }

        /** Leaf nodes (nothing to build below them): emit their state/edge and
         *  return the entry, or -1 when {@code e} is a container
         *  (Concat/Alt/Repeat) the caller must frame. */
        private int buildLeaf(Ast e, int entryTo) {
            if (e instanceof Ast.Empty) {
                int s = fresh();
                eps(s, entryTo, 1);
                return s;
            }
            if (e instanceof Ast.Symbol) {
                int s = fresh();
                sym(s, entryTo, new CharClass(new int[]{((Ast.Symbol) e).c, ((Ast.Symbol) e).c}, false));
                return s;
            }
            if (e instanceof CharClass) {
                int s = fresh();
                sym(s, entryTo, (CharClass) e);
                return s;
            }
            if (e instanceof Ast.Tag) {
                Ast.Tag t = (Ast.Tag) e;
                int s = fresh();
                if (t.fixedOn != 0) {
                    // Fixed tag: omit from NFA. Position reconstructed at match time
                    // from tag[fixedOn] - fixedOffset (see MatchResult.reconstructFixed).
                    eps(s, entryTo, 1);
                } else {
                    taggedEps(s, entryTo, 1, t.tag);
                }
                return s;
            }
            if (e instanceof Ast.Assertion) {
                int s = fresh();
                // The unified assertion family: kinds are resolved meanings
                // (the one policy-pending kind, a bare $ outside multiline,
                // was rewritten by the meaning-resolution pass against
                // END_OF_TEXT_ONLY — \z on the RE2-lineage side, java's
                // before-final-terminator reading otherwise), so the kind
                // maps one-to-one onto the anchor bit and the builder
                // consults no policy: m-^ is BEGIN_TEXT (line begin,
                // terminator-set-aware at match time), plain ^ and \A are
                // position-0 only (ABS_BEGIN), m-$ is END_TEXT, \z is
                // ABS_END, java's \Z is its own predicate (FINAL_END) —
                // not expressible over the other bits.
                anchorEps(s, entryTo, 1, anchorBit(((Ast.Assertion) e).kind));
                return s;
            }
            return -1;
        }

        /** The assertion kind's anchor bit — the one-to-one mapping (see
         *  the buildLeaf assertion case). A DOLLAR here is a bug: the
         *  meaning-resolution pass rewrites it before the builder runs,
         *  so an unresolved one fails loudly rather than silently taking
         *  a wrong reading. */
        private static int anchorBit(Ast.AssertionKind kind) {
            switch (kind) {
                case TEXT_START :
                    return ABS_BEGIN;
                case LINE_START :
                    return BEGIN_TEXT;
                case TEXT_END :
                    return ABS_END;
                case LINE_END :
                    return END_TEXT;
                case FINAL_END :
                    return FINAL_END;
                case WORD_BOUNDARY :
                    return WORD_BOUNDARY;
                case NON_WORD_BOUNDARY :
                    return NO_WORD_BOUNDARY;
                case PREV_MATCH_END :
                    return PREV_MATCH_END;
                case GRAPH_BOUNDARY :
                    return GRAPH_BOUNDARY;
                case LINE_START_UNIX :
                    return BEGIN_TEXT_UNIX;
                case LINE_END_UNIX :
                    return END_TEXT_UNIX;
                case DOLLAR_UNIX :
                    return FINAL_END_UNIX;
                case FINAL_END_UNIX :
                    return FINAL_END_UNIX;
                case LINE_START_OTHER :
                    return BEGIN_TEXT_OTHER;
                case LINE_END_OTHER :
                    return END_TEXT_OTHER;
                case DOLLAR_OTHER :
                case FINAL_END_OTHER :
                    return FINAL_END_OTHER;
                default :
                    throw new IllegalStateException("unresolved policy assertion reached the builder: " + kind);
            }
        }

        /** Push a node to enter (leaf or container — decided at dispatch). */
        private static void pushNode(ArrayDeque<BuildFrame> stack, Ast e, int entryTo) {
            BuildFrame f = new BuildFrame();
            f.node = e;
            f.entryTo = entryTo;
            stack.push(f);
        }

        /** Prepend ntag (negative-tag) states for every group in {@code body}
         *  ahead of {@code target} — descending group number, so a group's
         *  no-match marker sits closer to the body it belongs to — and
         *  return the new chain head. */
        private int ntagChain(Ast body, int target) {
            BitSet bodyGroups = new BitSet();
            collectGroups(body, bodyGroups);
            for (int g = bodyGroups.length(); (g = bodyGroups.previousSetBit(g - 1)) >= 0;) {
                int ntagState = fresh();
                taggedEps(ntagState, target, 1, -(2 * g));
                target = ntagState;
            }
            return target;
        }

        /**
         * Start the next BOUNDED_ZWE unit. Mandatory units ({@code {n}}'s n
         * copies, {@code {n,}}'s first n-1) build the body into a fresh copy
         * exit X; optional units ({@code {n,m}}'s m-n suffix levels) first
         * mint a controller C with the skip edge (ntag-prefixed, like the
         * QUEST's initial skip) and chain into it. The {n,} plus tail is
         * pushed whole — its hub dedup already models the guard for the
         * unbounded iterations.
         */
        private void zweNextUnit(BuildFrame f, ArrayDeque<BuildFrame> stack) {
            boolean tailUnit = f.zweTail && f.zweDone == f.zweUnits - 1;
            if (tailUnit) {
                boolean lazy = f.bodyPri != 1;
                Ast.Repeat plus = new Ast.Repeat(f.node, 1, Integer.MAX_VALUE, !lazy);
                plus.zeroWidthExit = true; // the body qualified the outer mark; the tail re-loops it
                plus.possessive = f.forkBody != 0 || f.forkExit != 0;
                pushNode(stack, plus, f.entryTo);
                return;
            }
            boolean optional = f.zweDone >= f.zweMandatory;
            if (optional) {
                int c = fresh();
                if (f.forkBody != 0 || f.forkExit != 0) {
                    forkEps(c, ntagChain(f.node, f.entryTo), f.skipPri, f.forkExit);
                } else {
                    eps(c, ntagChain(f.node, f.entryTo), f.skipPri);
                }
                if (f.zweIn >= 0) {
                    eps(f.zweIn, c, 1);
                    f.zweIn = -1;
                } else if (f.zweEntry < 0) {
                    f.zweEntry = c;
                }
                f.zweCtl = c;
            }
            f.zweExit = fresh();
            f.zweLo = counter;
            pushNode(stack, f.node, f.zweExit);
        }

        /**
         * Finding 2 (campaign 2026-10-16) — the zero-width-exit split of one
         * desugared copy. java.util.regex compiles a bounded quantifier over
         * a body that can match empty through a choice point as
         * {@code Prolog}+{@code Loop}; the Loop guard {@code i >
         * locals[begin]} forces the loop to EXIT after any zero-width
         * iteration (even under cmin — the count check sits inside the
         * guard, so the exit is legal with fewer iterations too). The plain
         * structural desugar's concatenated copies admit {@code [ε, consume]}
         * paths java's backtracker never explores — the campaign's
         * {@code (\A|.?o*.){3}} matches() divergences.
         *
         * <p>The split partitions each copy's paths by zero-width
         * provenance since the copy's entry: the ε-reachable subgraph R is
         * DUPLICATED (tags and assertion masks carried — java reports the
         * exiting iteration's group spans); the duplicates' arrivals at the
         * copy exit re-route to the QUANTIFIER's exit, their consuming
         * edges rejoin the original nodes (a consumed iteration continues
         * to the next copy). The original entry is left orphaned — every
         * path starts pure at the duplicate and switches to the original
         * side on its first consuming edge.
         *
         * @param entry the copy fragment's entry (from the body build)
         * @param exit the copy's exit node X (fragment flows into it)
         * @param qExit the quantifier's exit (the Repeat's entryTo)
         * @param lo node id captured before the body build; the fragment
         *        minted [{@code lo}, {@code counter}-1] and its exit's
         *        only outside target is {@code exit}
         * @return the copy's PURE entry (the entry's duplicate), or
         *         {@code entry} when no pure-ε path reaches the exit
         *         (nothing to redirect — the guard cannot fire)
         */
        private int zweSplit(int entry, int exit, int qExit, int lo) {
            int hi = counter - 1;
            if (entry < lo || entry > hi) {
                return entry; // pass-through leaf: no interior to split
            }
            // zero-width adjacency of the fragment (all ε flavors — plain,
            // tagged, assertion-gated — are zero-width; symbol edges consume)
            int span = hi - lo + 1;
            List<int[]>[] adj = new List[span];
            int epsSnapshot = eps.size();
            for (int i = 0; i < epsSnapshot; i++) {
                meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
                int[] e = eps.get(i);
                int u = e[0];
                if (u >= lo && u <= hi) {
                    List<int[]> bucket = adj[u - lo];
                    if (bucket == null) {
                        bucket = new ArrayList<>();
                        adj[u - lo] = bucket;
                    }
                    bucket.add(e);
                }
            }
            BitSet reach = new BitSet(span);
            ArrayDeque<Integer> work = new ArrayDeque<>();
            reach.set(entry - lo);
            work.add(entry);
            boolean reachesExit = false;
            while (!work.isEmpty()) {
                int u = work.poll();
                List<int[]> edges = adj[u - lo];
                if (edges == null) {
                    continue;
                }
                for (int[] e : edges) {
                    int v = e[1];
                    if (v == exit) {
                        reachesExit = true;
                    } else if (v >= lo && v <= hi && !reach.get(v - lo)) {
                        reach.set(v - lo);
                        work.add(v);
                    } else if (v < lo || v > hi) {
                        throw new IllegalStateException("zero-width-exit split: edge leaves the copy fragment");
                    }
                }
            }
            if (!reachesExit) {
                return entry; // every copy completion consumes — guard never fires
            }
            int[] dup = new int[span];
            for (int u = reach.nextSetBit(0); u >= 0; u = reach.nextSetBit(u + 1)) {
                dup[u] = fresh();
            }
            for (int i = 0; i < epsSnapshot; i++) {
                int[] e = eps.get(i);
                int u = e[0];
                if (u < lo || u > hi || !reach.get(u - lo)) {
                    continue;
                }
                int v = e[1];
                int tv;
                if (v == exit) {
                    tv = qExit; // the redirect: a zero-width copy exits the quantifier
                } else if (v >= lo && v <= hi && reach.get(v - lo)) {
                    tv = dup[v - lo];
                } else {
                    throw new IllegalStateException("zero-width-exit split: edge leaves the copy fragment");
                }
                zwEps(dup[u - lo], tv, e[2], e[3], e[4]);
            }
            int symSnapshot = syms.size();
            for (int i = 0; i < symSnapshot; i++) {
                int u = syms.get(i)[0];
                if (u >= lo && u <= hi && reach.get(u - lo)) {
                    sym(dup[u - lo], syms.get(i)[1], symClasses.get(i));
                }
            }
            return dup[entry - lo];
        }

        /** Raw ε-edge emitter for the split's duplicates (tag + assertion
         *  mask both preserved from the original edge). */
        private void zwEps(int from, int to, int pri, int tag, int emptyMask) {
            meter.tick(BudgetWeights.TNFA_BUILD_ACTION_TICKS);
            charge(BudgetWeights.TNFA_EPS_EDGE_BYTES);
            eps.add(new int[]{from, to, pri, tag, emptyMask, 0});
        }

        /** Collect group numbers (1-based) used anywhere in the AST subtree.
         *  Iterative worklist — visitation order is irrelevant (set union). */
        private static void collectGroups(Ast root, BitSet out) {
            ArrayDeque<Ast> work = new ArrayDeque<>();
            work.push(root);
            while (!work.isEmpty()) {
                Ast e = work.pop();
                if (e instanceof Ast.Tag) {
                    Ast.Tag t = (Ast.Tag) e;
                    int g = (t.tag + 1) / 2;
                    out.set(g);
                } else if (e instanceof Ast.Concat) {
                    work.addAll(((Ast.Concat) e).children);
                } else if (e instanceof Ast.Alt) {
                    work.addAll(((Ast.Alt) e).children);
                } else if (e instanceof Ast.Repeat) {
                    work.push(((Ast.Repeat) e).body);
                }
            }
        }

        /** One node in the iterative nullable fold. */
        private static final class NFrame {
            Ast node;
            boolean resumed;
            List<Ast> ch;
            int idx;
        }

        /**
         * Whether {@code e} can match the empty string (the syntactic analogue
         * of re2j's {@code Frag.nullable}, which drives its
         * {@code x* → (x+)?} star compilation for nullable bodies). Anchors and
         * word boundaries are zero-width, hence nullable; symbol-bearing nodes
         *  are not. Iterative fold: concat is an AND over children,
         *  alternation an OR, and a repeat with {@code min > 0} passes its
         *  body's answer through ({@code min == 0} is nullable without
         *  visiting the body); the AND/OR folds short-circuit, as the
         *  semantics permit.
         */
        private static boolean isNullable(Ast root) {
            ArrayDeque<NFrame> stack = new ArrayDeque<>();
            boolean result = true;
            NFrame f0 = new NFrame();
            f0.node = root;
            stack.push(f0);
            while (!stack.isEmpty()) {
                NFrame f = stack.pop();
                Ast e = f.node;
                if (!f.resumed) {
                    if (e instanceof Ast.Symbol || e instanceof CharClass) {
                        result = false;
                        continue;
                    }
                    if (e instanceof Ast.Repeat) {
                        if (((Ast.Repeat) e).min == 0) {
                            result = true;
                            continue;
                        }
                        f.resumed = true; // pass-through: result = body's
                        stack.push(f);
                        NFrame c = new NFrame();
                        c.node = ((Ast.Repeat) e).body;
                        stack.push(c);
                        continue;
                    }
                    if (e instanceof Ast.Concat || e instanceof Ast.Alt) {
                        boolean isConcat = e instanceof Ast.Concat;
                        f.ch = isConcat ? ((Ast.Concat) e).children : ((Ast.Alt) e).children;
                        f.idx = 0;
                        f.resumed = true;
                        if (f.ch.isEmpty()) {
                            result = isConcat;
                            continue;
                        }
                        stack.push(f);
                        NFrame c = new NFrame();
                        c.node = f.ch.get(0);
                        stack.push(c);
                        continue;
                    }
                    result = true; // Empty, Tag, anchors, word boundaries
                    continue;
                }
                if (e instanceof Ast.Concat) {
                    if (!result) {
                        continue;
                    } // AND: one non-nullable child settles it
                    f.idx++;
                    if (f.idx < f.ch.size()) {
                        stack.push(f);
                        NFrame c = new NFrame();
                        c.node = f.ch.get(f.idx);
                        stack.push(c);
                    }
                    continue; // result stays true (child was nullable)
                }
                if (e instanceof Ast.Alt) {
                    if (result) {
                        continue;
                    } // OR: one nullable child settles it
                    f.idx++;
                    if (f.idx < f.ch.size()) {
                        stack.push(f);
                        NFrame c = new NFrame();
                        c.node = f.ch.get(f.idx);
                        stack.push(c);
                    }
                    // else: result stays false (child was non-nullable)
                }
                // Repeat pass-through: result already holds the body's answer
            }
            return result;
        }

        Tnfa build(int start, int accept, int tagCount, int groupCount, boolean multiline, boolean unicodeWordBoundary,
            int[] wordRanges, GraphemeTables graphemeTables, Map<String, Integer> namedGroups, int[] fixedBase,
            int[] fixedOffset, boolean[] dissolvedTags, boolean[] surfaceFinalTags, boolean multiValuedTags,
            Semantics semantics, boolean hasSupplementaryStarts, boolean rootBeginAnchor) {
            int n = eps.size();
            int[] eFrom = new int[n], eTo = new int[n], ePri = new int[n], eTag = new int[n], eEmpty = new int[n];
            int[] eFork = new int[n];
            for (int i = 0; i < n; i++) {
                int[] e = eps.get(i);
                eFrom[i] = e[0];
                eTo[i] = e[1];
                ePri[i] = e[2];
                eTag[i] = e[3];
                eEmpty[i] = e[4];
                eFork[i] = e[5];
            }
            int[] sFrom = syms.stream().mapToInt(a -> a[0]).toArray();
            int[] sTo = syms.stream().mapToInt(a -> a[1]).toArray();
            CharClass[] sClass = symClasses.toArray(new CharClass[0]);
            return new Tnfa(counter, eFrom, eTo, ePri, eTag, eEmpty, eFork, possessiveForks, cutRejectForks, sFrom, sTo,
                sClass, start, accept, tagCount, groupCount, multiline, unicodeWordBoundary, wordRanges, graphemeTables,
                namedGroups, fixedBase, fixedOffset, dissolvedTags, surfaceFinalTags, multiValuedTags, semantics,
                hasSupplementaryStarts, rootBeginAnchor);
        }
    }
}
