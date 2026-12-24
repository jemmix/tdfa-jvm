package io.github.jemmix.tdfa.core.dfa;

import io.github.jemmix.tdfa.core.ast.Alphabet;
import io.github.jemmix.tdfa.core.ast.GraphemeTables;
import io.github.jemmix.tdfa.core.dialect.Terminators;
import io.github.jemmix.tdfa.core.emit.EmittedSurface;
import io.github.jemmix.tdfa.core.engine.ChunkSource;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import io.github.jemmix.tdfa.core.engine.MatchScratch;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.engine.TagTree;
import io.github.jemmix.tdfa.core.engine.WholeEngine;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Executes a compiled {@link Tdfa} against an input char sequence using the flat packed arrays.
 * <p>
 * Zero-width assertions ( ^ $ \A \z \b \B ) are encoded per-state (entryMask, acceptMask) and
 * per-transition (requiredMask in {@link Tdfa#ranges}). At every position we compute the set of
 * flags that hold (BEGIN_TEXT, END_TEXT, WORD_BOUNDARY, NO_WORD_BOUNDARY) and consult these
 * masks:
 * - on entering a state, {@code stateEntryMask[state]} must be a subset of positionFlags;
 * - on taking a transition, the range's {@code requiredMask} must be a subset of positionFlags;
 * - on declaring a match, {@code stateAcceptMask[state]} must be a subset of positionFlags.
 * <p>
 * Tier A optimizations + JIT-friendly shape (post-disassembly analysis):
 * - Single load per char for accept+dispatch (stateMeta packs all three)
 * - Skip int[] regs alloc when registerCount == 0
 * - Lazy accept snapshot
 * - String specialization
 */
public final class TdfaRunner implements RegexEngine, WholeEngine, StreamEngine {
    /**
     * After this many failed extract walks the candidate loop switches to a
     * boolean pre-filter per candidate (cheaper to reject, same answer).
     * Single source of truth: the ASM-emitted candidate loop bakes the same
     * value into its compare — read this constant at emit time
     * ({@code TdfaAsmBackend}), never hard-code it.
     */
    @EmittedSurface
    public static final int ADAPTIVE_PREFILTER_AFTER = 3;
    /**
     * Failed-walk budget for the literal-prefix candidate scan before it
     * falls back to the origin-sim/trigger ladder (complete search): bounds
     * dense-hit adversarial shapes (needle {@code a} on {@code aaaa…} with a
     * long tail) to a constant number of walks, keeping the ladder linear.
     * Real prefix queries (ip=-shaped) walk a handful of hits per call.
     * Single source of truth: the ASM-emitted prefix loop bakes the same
     * value at emit time — read this constant, never hard-code it.
     */
    @EmittedSurface
    public static final int PREFIX_WALK_BUDGET = 16;
    /** Sentinel from {@link #prefixScan}: the walk budget is spent — keep
     *  climbing the ladder (a complete search), do not answer null. */
    private static final MatchHolder PREFIX_BUDGET_OUT = new MatchHolder(-1, -1, null);
    /** Sentinel from {@link #prefixScan}/{@link #candScan} in boolean mode:
     *  a walk answered true — there is no match object to carry. */
    private static final MatchHolder SCAN_HIT_OUT = new MatchHolder(-2, -2, null);
    /**
     * Budget-exceeded sentinel for {@link #multiStateLeftmostStart}.
     */
    public static final int LSS_BUDGET = -2;
    /**
     * Runtime walk tracing ({@code -Dtdfa.trace}). Frozen at class init
     * ON PURPOSE: it is read in the per-character walk loop, where a
     * volatile/property read would pollute the hot path — set it before
     * first use. (Compile knobs, by contrast, are read once per compile;
     * see the policy note in {@link Tdfa}.)
     */
    private static final boolean WTRACE = Boolean.getBoolean("tdfa.trace");
    /**
     * DFAs at or below this state count get 256-entry (Latin-1) lookup tables; larger stay 128.
     */
    private static final int LATIN1_MAX_STATES = 8192;
    /**
     * DFAs above this state count skip the EAGER per-state x latinLimit ASCII
     * dispatch tables (asciiTarget + asciiRangeFlat ≈ 1 KB/state at the 128-wide
     * tier) and use the binary search instead. A 234 K-state
     * DFA would otherwise retain ~228 MB of dispatch tables — more than ALL of
     * its Tdfa tables combined; every normal post-minimize DFA (e.g. dictionary:
     * 6.8 K states) stays far below the cap and keeps the direct-dispatch fast
     * paths.
     */
    private static final int ASCII_TABLE_MAX_STATES = 16_384;

    private static final ThreadLocal<ArrayList<Strategy>> TRACE_BUF = ThreadLocal.withInitial(ArrayList::new);
    // The search-DFA memo that used to live here was DELETED (see
    // docs/search-dfa-memo-tradeoffs.md): on the measured regime it bought
    // 2-7x only for codepoint-lane wide-class scans of multi-KB inputs,
    // never engaged on the default (unit-semantics) surface's bounded-ASCII
    // patterns, and the unmemoized kill-point-aware scan it fell back to
    // was already competitive with re2j everywhere on the board. The
    // trigger rung now serves every scan via that raw simulation.
    /**
     * Origin-sim budget before falling back to the trigger/restart ladder
     * below it.
     */
    private static final int LSS_BUDGET_CHARS = 4096;
    /**
     * Inputs at or below this length use the first-char-set candidate scan
     * (bit test per char + exact walk per candidate) instead of the
     * multi-state simulation. Worst case is O(len²) walk steps (dense
     * candidates, long failing walks) — 64² = 4K steps bounds it while the
     * sim stays the better shape for haystack-scale inputs.
     */
    private static final int CAND_SCAN_MAX = 64;
    /**
     * Enabled by -Dtdfa.trace.strategy=true at startup, or at runtime via
     * {@link #setTracing(boolean)} (the strategy-conformance test). Volatile
     * load + never-taken branch is ~free on the hot paths.
     */
    private static volatile boolean TRACE = Boolean.getBoolean("tdfa.trace.strategy");
    /** Forced-strategy hook state (fuzz cross-rung differential; see
     *  {@link #setForcedStrategy}). */
    private static volatile boolean anyForced;
    private static final ThreadLocal<Strategy> FORCED = new ThreadLocal<>();
    // Streaming-driver outcomes (see the streaming section below).
    private static final int SW_CONFIRMED = 0;
    private static final int SW_DIED = 1;
    private static final int SW_PENDING = 2;
    /** Tri-state mask answer for an open frontier. */
    private static final int SME_NO = 0;
    private static final int SME_YES = 1;
    private static final int SME_PEND = 2;
    /** Sentinel for an undecidable position-flags word. */
    private static final int SPF_PEND = Integer.MIN_VALUE;

    /** {@link #probeEndFlags} bit: the search hit the region end (see {@link RegexEngine#PROBE_HIT_END}). */
    public static final int PROBE_HIT_END = RegexEngine.PROBE_HIT_END;

    /** {@link #probeEndFlags} bit: more input could undo the result (see {@link RegexEngine#PROBE_REQUIRE_END}). */
    public static final int PROBE_REQUIRE_END = RegexEngine.PROBE_REQUIRE_END;

    /** stateMeta bit 17: an E7 cut-reject-accept — an accepting state whose     *  accept configs carry a `\X` cluster fork's EXIT bit. The region walk
     *  rejects such an accept at a position where the region end cuts a
     *  surrogate pair and the cluster continues into the cut code point
     *  (java's XGrapheme fail-whole; see graphemeBreakAtPos and
     *  docs/cluster-cut-by-region-end.md). Bits 0 (accept) and 1-16
     *  (rangeCount) are the rest of the word. */
    static final int CUT_REJECT_META = 1 << 17;

    /** stateMeta bit 18: an E9 cut-reject-INTERNAL state — some config of
     *  its kernel carries a `\X` cluster fork's BODY bit from OUTSIDE the
     *  fork's entry zone (cluster code points CONSUMED; the atom's entry
     *  configs leave the state unmarked). java's `\X` is one node whose
     *  scan is capped at the region end: the atom's liveness there reads
     *  nothing, where a REAL loop (a*, java's own greedy probing) sets
     *  hitEnd — measured on the JDK over a cluster the region cuts: a*
     *  reports hitEnd, a\p{M}* hitEnd, \X nothing. The flag probes silence
     *  these states' end reads, except when the region end CUTS a pair at
     *  to-1: then every \X-internal state alive at to sits on the control
     *  path the scan entered through the cut's lone high half (no 2-unit
     *  step can land at to when the pair occupies to-1..to, and no other
     *  \X edge matches a lone high surrogate), and java's XGrapheme fails
     *  exactly there — the unbounded pairing pushes its boundary past to
     *  — hitEnd. The atom's ENTRY states (unmarked) keep their reads:
     *  entered at to, java's node fails with hitEnd (the i < to check). */
    static final int CUT_INTERNAL_META = 1 << 18;
    /**
     * E7: the kernel has CONSUMED cut-fork code points, WITHOUT bit 18's
     * entry exemption (a loop's next-iteration entry does not suppress it
     * — the \X+ give-back states stay checked). The E7 boundary check
     * requires this beside the accept mark (bit 17): bit 17 alone also
     * fires on DOWNSTREAM accepts (the fork's exit bit rides the
     * continuation), whose positions are the pattern's END, not the
     * atom's exit. See CUT_REJECT_META.
     */
    static final int CUT_CONSUMED_META = 1 << 19;

    /**
     * stateMeta bit 20: this state's accepts ride the POSSESSIVE-EXIT
     * COMPLETION GATE (the fork-grammar boundary's fixed-width possessive
     * face). The accept configs carry a possessive fork's pure-exit bit
     * while the fork's body is still live in the kernel — the exit's
     * accept raced the pending iteration, and java's kill fires exactly
     * when that iteration COMPLETES, a fact the flat artifact cannot
     * know at record time (the two-family trade-off: a start-time kill
     * breaks the mid-failure exits, a completion-time kill is late for
     * the early accept). Bits 21-31 carry the seed node of the compiled
     * lookahead; the accept consults it (see {@link #exitGateKills}) and
     * suppresses the recording when the raced iteration completes over
     * the actual input. Only forks whose body region is symbol-acyclic
     * ("just exponential" growth — one iteration's width is bounded)
     * grow a gate; the variable-width shapes neither gate nor refuse
     * (measured: their races do not manifest).
     */
    static final int EXIT_GATE_META = 1 << 20;

    final int[] stateMeta;
    /** The possessive-exit completion gate's node tables (null when the
     *  compile built none): rows are {@code (lo, hi, next)} codepoint
     *  triples, {@code next == -1} = the body died. See
     *  {@link #exitGateKills}. */
    final int[] gateRows;
    final int[] gateRowOff;
    final int[] gateRowCount;
    final byte[] gateDone;
    final int[] stateBase;
    final int[] ranges;
    final int[] ops;
    final int startState;
    final boolean rangesDisjoint;
    final int[] rhp; // tdfa.entryHiPrefix — prefix-max-hi per entry
    /**
     * Partial-whole side table (null = none; see Tdfa.wholeRanges): the
     * whole walk dispatches on these entries for the states in
     * {@link #wholeBase}, and on {@link #ranges} elsewhere.
     */
    final int[] wholeRanges;
    final int[] wholeBase;
    final int[] wholeCount;
    final int[] wholeRhp;

    final int stateCount;
    final int stateWords; // # of 32-bit words in state bitsets
    final int[] acceptBits; // bitset of accepting states (over-approximate)
    private final Tdfa tdfa;
    private final int[] stateFinalOpsOff;
    private final int[] stateEntryMask;
    private final int[] stateAcceptMask;
    /**
     * Position-aware final-ops table (null = uniform; see Tdfa.stateFinalOpsByMask).
     */
    private final int[] finalOpsByMask;
    /**
     * Position-aware accept-winner gate table (null = uniform; see
     * Tdfa.stateFinalGateByMask) — acceptGate's per-cell answer.
     */
    private final int[] finalGateByMask;

    private final int regSize;
    private final int startStateEntryMask;
    private final boolean longestMatch;
    private final int[] stopOnAcceptMask;
    /**
     * Uniform tier of the stop table (1 B/state) — see Tdfa.stopMaskUniform; exclusive with the above.
     */
    private final byte[] stopMaskUniform;

    /**
     * Tight 128-entry table for the SIMULATIONS: constant stride keeps the
     * hot loop's machine code compact (a 256-stride table measurably slows
     * pure-ASCII scans ~15%); codepoints >= 128 take the binary-search
     * branch.
     */
    private final int[] asciiTarget;
    /**
     * Wide Latin-1 (256-entry) table for the WALK paths (extract/matches),
     * where the doubled span buys direct dispatch on accented text. Same
     * object as asciiTarget (128) when the DFA is too large for wide tables.
     */
    private final int[] latinTarget;

    private final int[] asciiRangeFlat; // flat: [state * latinLimit + c] → range index (-1 = dead)
    /**
     * Table span in codepoints: 256 (Latin-1) normally, 128 when stateCount is
     * large enough that the doubled tables cost real memory (2 tables x
     * limit ints per state; 21K-state dictionary DFAs would pay ~42 MB at 256).
     */
    private final int latinLimit;

    private final boolean fastPath;
    /** Multi-valued artifact (BT22 §3.1): walks carry a TagTree for append ops. */
    private final boolean multi; // true = no masks + disjoint + not multiline
    /**
     * The compile's {@link Semantics}, copied from the artifact — the
     * match-time axes (terminator set, anchor EOL rules, boundary
     * discipline) belong to this tier. See {@link Semantics} for the
     * axis set, polarity, and membership rule.
     */
    private final Semantics semantics;
    /**
     * The compile's line-terminator set (the policy's terminators
     * component — the stock values are the full java.util.regex set
     * with the {@code \r\n} pair and {@code \n}-only; a custom set is
     * data like any other). Selects the BEGIN_TEXT/END_TEXT/FINAL_END
     * computations.
     */
    private final Terminators terminators;
    /**
     * EMPTY_LAST_LINE axis (set = RE2 side): a multiline {@code ^} may
     * match the empty last line after a trailing terminator; unset
     * (java.util.regex) never does — BEGIN_TEXT dies at {@code pos == len}.
     */
    private final boolean emptyLastLine;
    /** Whether the word pair counts a NON-SPACING MARK with a base
     *  character as word (java.util.regex's Bound rule — see
     *  {@link #hasBaseCharacter}); the RE2-lane word pair is plain
     *  table membership. */
    private final boolean markBaseRule;
    /**
     * CODEPOINT_BOUNDARIES axis (set = RE2 side) OR java's
     * hasSupplementary(pattern) (frozen on the artifact): candidate scans
     * and restart loops skip surrogate-pair interiors — exactly java's
     * StartS discipline, which the RE2 lineage applies unconditionally
     * and java.util.regex applies precisely when the pattern flipped the
     * fact (any surrogate unit in the source, a supplementary/lone or
     * full-universe-case-folded single-char literal, any complement, a
     * non-BMP written range, most {@code \p{...}}). The walks themselves
     * decode codepoints either way; the find()'s own {@code from} is
     * always tried as-is (java's StartS tries the first candidate even
     * interior) — this gates only the start-position enumeration after it.
     */
    private final boolean scanSkipsPairs;
    /**
     * Whether any mask / stop-table cell consults FINAL_END (the
     * plain-{@code $} predicate, the END_OF_TEXT_ONLY-unset reading) —
     * when true, positionFlags computes it.
     */
    private final boolean needsFinalEnd;
    /**
     * Whether the artifact consults the {@code $} end-anchor family —
     * FINAL_END ({@code $}, {@code \Z}), END_TEXT ({@code (?m)$}) or
     * their {@code (?-d)} twins — whose java node reads the unit before
     * the position against the full text regardless of bounds (see
     * {@link #usesDollarEnds()}).
     */
    private final boolean needsDollarEnds;
    /**
     * Derived (see {@link Tdfa#absBeginBound()}): every accepting path
     * crosses an {@code \A} gate, so no walk started past position 0 can
     * accept — the restart ladders collapse to the exact walk at the
     * origin (the root fix for the campaign 2026-10-16 finding-3
     * {@code .*}-anchor restart quadratic; subsumes the old
     * start-state-gated collapse).
     */
    private final boolean absBeginBound;
    /** java's {@code matchRoot instanceof Begin} shape (frozen from the
     * parse — see {@link Tdfa#rootBeginAnchor()}): java compiles these
     * without the {@code Start} wrapper, so the failed-search probe never
     * applies the Start rule. */
    private final boolean rootBeginAnchor;
    /** The source order of the artifact's gates (see {@link Tdfa#gateOrder};
     *  null when nothing to order) — the failure half of the end-flag
     *  probe walks a branch's gates in it — and the gates on an ε-cycle
     *  (see {@link Tdfa#cyclicGates}), which it credits unconditionally. */
    private final int[] gateOrder;
    private final int cyclicGates;
    /** E9: per-entry silencing flags over {@link #ranges} (see
     *  {@link Tdfa#rangeSil}) — null when the pattern has no {@code \X}. */
    private final byte[] rangeSil;
    /** E9: the same flags over {@link #wholeRanges}. */
    private final byte[] wholeRangeSil;
    /**
     * Cells per state in the posFlags-indexed tables (see
     * {@link Tdfa#posFlagCells()}); runtime posFlags values stay below it.
     */
    private final int posCells;
    private final boolean unicodeWordBoundary;
    private final int[] wordRanges; // Unicode \w ranges for \b when unicodeWordBoundary is true
    /**
     * Whether any mask / stop-table cell actually consults the word-boundary
     * flags — when false, positionFlags skips both word-class checks.
     */
    private final boolean needsWordFlags;
    /**
     * Whether any mask / cell consults the line-boundary flags (BEGIN_TEXT /
     * END_TEXT, the {@code ^}/{@code $} family) — when false (word-gate-only
     * patterns, the common word-scan shape), positionFlags skips both
     * lineBegin/lineEnd computations. Same derivation rule as
     * {@link #needsWordFlags}: the tables declare which bits they distinguish
     * ({@code Tdfa.posFlagDeps}); a bit no cell reads is free to leave
     * unset. Measured on the rebar words rows: the JDK terminator set's
     * multi-char lookback per accept position was a top self-time frame for
     * patterns with no line gate at all.
     */
    private final boolean needsLineFlags;
    /**
     * Whether any mask / cell consults {@code \G} (the previous-match base) —
     * such artifacts route every walk through the region-generalized generic
     * walk (the base is threaded like the region's bounds projections; the
     * fast lanes and their flag computations never see them).
     */
    private final boolean needsPrevEnd;
    /**
     * Whether any mask / cell consults {@code \b{g}} — such artifacts
     * evaluate the boundary via the cluster scan (java's operational
     * shape: forward from the previous match's end) and route through the
     * machinery like \G's (the scan reads the carrier's origin).
     */
    /** gcb class ids for the scanner — the gcb class alone: the InCB roles
     *  GB9c needs are read from the tables ({@link #gb9cState}). */
    private static final int GB_CR = 0, GB_LF = 1, GB_CONTROL = 2, GB_EXTEND = 3, GB_ZWJ = 4, GB_SPACING = 5, GB_L = 6,
        GB_V = 7, GB_LV = 8, GB_LVT = 9, GB_T = 10, GB_RI = 11, GB_PREPEND = 12, GB_EXTPICT = 13, GB_LC = 14,
        GB_OTHER = 15;

    private final boolean needsGraphBound;
    /**
     * Whether any mask consults the scoped {@code (?d)} unix family — the
     * formulas twin the line-anchor ones over Terminators.NL_ONLY.
     */
    private final boolean needsUnixBits;
    /**
     * Whether any mask consults the OTHER family — an explicit
     * {@code (?-d)} under a unix-default compile.
     */
    private final boolean needsOtherBits;
    /** The complement terminator set: the OTHER family's formulas run over
     *  the set the compile's axis did NOT select (JDK under a unix
     *  default; unreachable otherwise). */
    private final Terminators otherTerminators;
    /**
     * Word-class bitset over UTF-16 units (BMP): replaces the ASCII branch
     * chain / Unicode range binary search with one array load. Supplementary
     * codepoints still use the range search.
     */
    private final long[] wordBits;
    /**
     * First-character candidate set over UTF-16 units: a consuming match can
     * only start at p when input[p] is set (over-approximation when entries
     * carry required masks — the exact walk confirms). Built only when the
     * start state is NOT accepting (an accepting start admits zero-length
     * matches anywhere, which the candidate scan cannot see).
     */
    private final long[] startBits;
    /**
     * Accepting states whose acceptance is position-gated, packed flat as
     * {@code [state, mask, ...]} — null when no accepting state is gated
     * (the plain acceptBits intersection is then already exact). Non-null
     * switches the simulations' accept-liveness probes to the gate-aware
     * path ({@link #acceptLive}): a gated state's report is suppressed
     * while its gate cannot hold at the probed position. Two gate flavors
     * share the table: an accept mask (the walks' {@code sam} gate,
     * evaluated with the mask-directed predicate) on φ-free artifacts,
     * and the position-aware φ table's cells on artifacts that have one
     * (mask {@code -1}: the cell at the step's posFlags decides, exactly
     * as the walk's fm branch does). This is what lets the trigger's
     * products survive boundary-gated alternations ({@code
     * (.+$\D|.+ x\D+)\b}): the gate-blind sim reported those accepts
     * live at the scan's first step, and the restart ladder walked n
     * starts × O(n) walks behind it.
     */
    private final int[] maskedAcceptStates;
    /**
     * Whether any range entry carries a non-zero required mask — switches
     * the raw scan's transition stepping to the gate-aware path (a
     * candidate whose required mask cannot hold at the consumed position
     * is dead, exactly as the walks' own candidate loops treat it).
     * Mask-free artifacts keep the blind fast path.
     */
    private final boolean rangeMaskGates;
    /**
     * Eager ASCII dispatch tables present (rangesDisjoint ∧ small enough).
     */
    private final boolean asciiTables;
    /**
     * The wide-class dispatch index (see {@link WideDispatch}): O(1)
     * codepoint→range-entry lookup for wide Unicode classes, serving every
     * walk / simulation / raw-scan dispatch site the Latin-1 tables cannot
     * (codepoints at or above the Latin-1 table limit). Null when the
     * artifact does not qualify — sites then keep the binary search.
     */
    private final WideDispatch wide;

    // ===== strategy trace (conformance instrument) =====
    //
    // Records WHICH branch of the search ladder served each public entry
    // call. The interpreter records at its decision points; the ASM backend's
    // generator emits recordStrategy calls at the same points of its emitted
    // ladder (single template). The strategy-conformance test asserts both
    // backends produce identical sequences over a shape x length sweep — the
    // structural guard against the two ladders drifting (identical results
    // can hide a different algorithm).
    // Zero cost when disabled: TRACE is static final, branches prune.
    // TODO: revisit as first-class internals access (observer/event API) —
    // see TODO.md "internals access".
    /**
     * Exact-literal needle when the whole regex is a plain literal string
     * (single char-chain DFA, no captures/ops/masks): find()/leftmost-start
     * then use String.indexOf — the JIT's intrinsified, vectorized scan —
     * instead of DFA stepping. ~0.2 vs ~6.5 ns/char on ASCII haystacks.
     */
    private final String literalNeedle;
    /**
     * Required literal chain (see RunnerTables.detectPrefixChain): every
     * match must START by consuming the chain's steps, and the longest
     * case-stable run inside it is the needle — String.indexOf, the JIT's
     * intrinsified vectorized scan, enumerates exactly the possible match
     * starts (at a fixed offset when fold/class steps precede the run);
     * each hit gets an exact walk (masks, gates, tags and stop-on-accept
     * all evaluated by the walk). Null when the DFA has no usable chain,
     * or when the whole regex is a plain literal (literalNeedle already
     * serves that shape).
     */
    private final String prefixNeedle;
    /**
     * Units from the match start to {@link #prefixNeedle}'s first unit —
     * the fold/class steps ahead of the needle run, each one unit wide.
     * Zero on the v1 shape (the whole chain case-stable).
     */
    private final int prefixOffset;

    @EmittedSurface
    public TdfaRunner(Tdfa tdfa) {
        this.tdfa = tdfa;
        this.stateMeta = tdfa.stateMeta;
        this.stateBase = tdfa.stateBase;
        this.stateFinalOpsOff = tdfa.stateFinalOpsOff;
        this.finalOpsByMask = tdfa.stateFinalOpsByMask();
        this.finalGateByMask = tdfa.stateFinalGateByMask();
        this.stateEntryMask = tdfa.stateEntryMask;
        this.stateAcceptMask = tdfa.stateAcceptMask;
        this.ranges = tdfa.ranges;
        this.ops = tdfa.ops;
        this.gateRows = tdfa.gateRows;
        this.gateRowOff = tdfa.gateRowOff;
        this.gateRowCount = tdfa.gateRowCount;
        this.gateDone = tdfa.gateDone;
        this.wholeRanges = tdfa.wholeRanges;
        this.wholeBase = tdfa.wholeBase;
        this.wholeCount = tdfa.wholeCount;
        this.wholeRhp = tdfa.wholeHiPrefix;
        this.regSize = tdfa.registerCount;
        this.startState = tdfa.startState;
        this.startStateEntryMask = tdfa.startStateEntryMask;
        this.rangesDisjoint = RunnerTables.checkRangesDisjoint(tdfa);
        this.rhp = tdfa.entryHiPrefix;
        this.latinLimit = tdfa.stateCount <= LATIN1_MAX_STATES ? 256 : 128;
        this.asciiTables = rangesDisjoint && tdfa.stateCount <= ASCII_TABLE_MAX_STATES;
        if (asciiTables) {
            this.asciiRangeFlat = RunnerTables.buildAsciiRangeFlat(tdfa, latinLimit);
            this.latinTarget = RunnerTables.buildAsciiTarget(tdfa, latinLimit);
            this.asciiTarget = latinLimit == 128 ? latinTarget : RunnerTables.buildAsciiTarget(tdfa, 128);
        } else {
            this.asciiRangeFlat = null;
            this.asciiTarget = null;
            this.latinTarget = null;
        }
        this.fastPath = computeFastPath(tdfa);
        this.wide = WideDispatch.build(tdfa, rangesDisjoint);
        this.longestMatch = tdfa.longestMatch;
        this.multi = tdfa.multiValued;
        this.semantics = tdfa.semantics();
        // Frozen pivot selections (see fields): one read per axis here, none
        // in the walks.
        this.terminators = semantics.terminators();
        this.emptyLastLine = semantics.isEmptyLastLine();
        this.markBaseRule = !semantics.isPlainWordPair();
        this.scanSkipsPairs = semantics.isCodepointBoundaries() || tdfa.hasSupplementaryStarts;
        this.posCells = tdfa.posFlagCells();
        this.stopOnAcceptMask = tdfa.stopOnAcceptMask;
        this.stopMaskUniform = tdfa.stopMaskUniform;
        this.stateCount = tdfa.stateCount;
        this.stateWords = (tdfa.stateCount + 31) >>> 5;
        this.acceptBits = RunnerTables.buildAcceptBits(tdfa);
        this.literalNeedle = RunnerTables.detectLiteralNeedle(tdfa);
        TdfaRunner.PrefixChain chain = this.literalNeedle == null ? RunnerTables.detectPrefixChain(tdfa) : null;
        this.prefixNeedle = chain == null ? null : chain.needle;
        this.prefixOffset = chain == null ? 0 : chain.offset;
        this.unicodeWordBoundary = tdfa.unicodeWordBoundary;
        this.wordRanges = tdfa.wordRanges;
        // Derived, not inferred: the tables themselves declare which posFlag bits
        // they distinguish (see Tdfa.posFlagDeps) — no per-consumer model to keep in sync.
        this.needsWordFlags = (tdfa.posFlagDeps() & (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY)) != 0;
        this.needsLineFlags = (tdfa.posFlagDeps() & (Tnfa.BEGIN_TEXT | Tnfa.END_TEXT)) != 0;
        this.needsFinalEnd = (tdfa.posFlagDeps() & Tnfa.FINAL_END) != 0;
        this.needsDollarEnds = (tdfa.posFlagDeps()
            & (Tnfa.FINAL_END | Tnfa.END_TEXT | Tnfa.FINAL_END_OTHER | Tnfa.END_TEXT_OTHER)) != 0;
        this.needsPrevEnd = (tdfa.posFlagDeps() & Tnfa.PREV_MATCH_END) != 0;
        this.needsGraphBound = (tdfa.posFlagDeps() & Tnfa.GRAPH_BOUNDARY) != 0;
        this.needsUnixBits =
            (tdfa.posFlagDeps() & (Tnfa.BEGIN_TEXT_UNIX | Tnfa.END_TEXT_UNIX | Tnfa.FINAL_END_UNIX)) != 0;
        this.needsOtherBits =
            (tdfa.posFlagDeps() & (Tnfa.BEGIN_TEXT_OTHER | Tnfa.END_TEXT_OTHER | Tnfa.FINAL_END_OTHER)) != 0;
        // The complement set: JDK under a unix default; under a JDK
        // default the OTHER family is unreachable (needsOtherBits false)
        // and the value is inert.
        this.otherTerminators = Terminators.JDK;
        // Derived (see Tdfa.absBeginBound): every accepting path crosses an
        // \A gate — restart enumeration past the origin is provably fruitless.
        this.absBeginBound = tdfa.absBeginBound();
        this.rootBeginAnchor = tdfa.rootBeginAnchor();
        this.gateOrder = tdfa.gateOrder;
        this.cyclicGates = tdfa.cyclicGates;
        this.rangeSil = tdfa.rangeSil;
        this.wholeRangeSil = tdfa.wholeRangeSil;
        this.wordBits = RunnerTables.buildWordBits(tdfa.unicodeWordBoundary ? tdfa.wordRanges : null);
        this.startBits =
            (literalNeedle == null && (tdfa.stateMeta[tdfa.startState] & 1) == 0) ? buildStartBits() : null;
        this.maskedAcceptStates = buildMaskedAcceptStates();
        this.rangeMaskGates = rangeMaskGates(tdfa);
    }

    /**
     * The gated-accepting table for the simulations (see
     * {@link #maskedAcceptStates}): on φ-free artifacts every accepting
     * state whose accept mask is non-zero carries that mask; on artifacts
     * with the position-aware φ table EVERY accepting state carries
     * {@code -1} (the cell at the step's posFlags is authoritative for
     * all of them). The reads mirror the walks' own accept branches, so
     * the simulation's suppression and the walk's acceptance stay one
     * formula.
     */
    private int[] buildMaskedAcceptStates() {
        final int[] fm = this.finalOpsByMask;
        int n = 0;
        if (fm != null) {
            for (int s = 0; s < stateCount; s++) {
                if ((stateMeta[s] & 1) != 0) {
                    n++;
                }
            }
        } else if (stateAcceptMask != null) {
            for (int s = 0; s < stateCount; s++) {
                if ((stateMeta[s] & 1) != 0 && stateAcceptMask[s] != 0) {
                    n++;
                }
            }
        }
        if (n == 0) {
            return null;
        }
        int[] out = new int[n * 2];
        int i = 0;
        for (int s = 0; s < stateCount; s++) {
            if ((stateMeta[s] & 1) == 0) {
                continue;
            }
            int gate;
            if (fm != null) {
                gate = -1;
            } else if (stateAcceptMask != null && stateAcceptMask[s] != 0) {
                gate = stateAcceptMask[s];
            } else {
                continue;
            }
            out[i++] = s;
            out[i++] = gate;
        }
        return out;
    }

    /** Whether any range entry (find side — the only table the raw scans
     *  step) carries a required mask — the raw scan then gates its
     *  transitions on it (see {@link #rangeMaskGates}). */
    private static boolean rangeMaskGates(Tdfa tdfa) {
        int[] rg = tdfa.ranges;
        for (int i = 4; i < rg.length; i += 5) {
            if (rg[i] != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Public stable hook for the ASM backend's delegate-mode decision
     * (implementation lives in RunnerTables).
     */
    public static String detectLiteralNeedle(Tdfa tdfa) {
        return RunnerTables.detectLiteralNeedle(tdfa);
    }

    /**
     * Required literal chain of the compiled DFA — its case-stable needle
     * run plus the run's offset from the match start — or null
     * (implementation lives in RunnerTables). Public stable hook: the ASM
     * backend asks at emit time so INLINED classes bake needle + offset in
     * as class constants — the emitted prefix loop and the VM's use the
     * same pair by construction.
     */
    public static PrefixChain detectPrefixChain(Tdfa tdfa) {
        return RunnerTables.detectPrefixChain(tdfa);
    }

    /**
     * End guard of an indexOf needle hit at {@code idx}: the hit must not
     * end on the high half of a surrogate pair — the walk decodes the whole
     * pair there and cannot match the needle's last unit as a lone symbol.
     * The start guard (codepoint-boundary semantics: the WALK start, which
     * sits {@code offset} units before the hit on fold-prefixed chains, is
     * not a pair interior) is evaluated separately — by the scan loops here
     * and inline in the ASM-emitted prefix loop via {@code
     * Alphabet.pairInterior}, exactly like the candidate scan's guard.
     * Public static: the emitted prefix loop binds it by name+descriptor at
     * emit time.
     */
    @EmittedSurface
    public static boolean prefixHitUsableUnit(String s, int idx, int needleLen) {
        return !RunnerTables.needleEndOverlapsPair(s, idx, needleLen);
    }

    // ===== shared candidate-scan loops =====
    //
    // Both scans enumerate exactly the positions a leftmost match can start
    // at and run an exact walk per candidate — written once each,
    // parameterized by mode: boolean ladders (find) pass extract=false and
    // get the cheap no-allocation walk per candidate; extract ladders
    // (match) pass extract=true and get the register-recording walk plus
    // the adaptive boolean pre-filter after repeated failures (the C12
    // mechanism — prefiltering a boolean walk with a boolean walk would be
    // the same work twice, so bool mode has no prefilter). The walk itself
    // is mode-selected by the runner's fastPath (boolWalkAt/extractWalkAt),
    // since each ladder site is reached in exactly one mode.

    /** Boolean single-start walk for the scan loops: thin wrapper over the
     *  extract walk (the C7 scope-2 fold — pays regs cost on failed walks). */
    private boolean boolWalkAt(String input, int start, int to, MatchScratch sc) {
        return extractWalkAt(input, start, to, sc) != null;
    }

    /**
     * The possessive-exit completion gate (Tdfa's gateRows): at a GATED
     * accept, walk the compiled lookahead over the actual input from the
     * accept position. True = the raced iteration COMPLETES over this
     * input — java's possessive kill fires and the accept must not
     * record (the caller continues the walk); false = the body dies
     * first or the input ends — the accept commits. One node per
     * codepoint (the walk mirrors the main dispatch's codepoint/width
     * handling); the table is acyclic by construction (the fork's body
     * region is symbol-acyclic), the step counter a belt against a
     * malformed table.
     */
    private boolean exitGateKills(CharSequence input, int pos, int to, int meta) {
        final int[] rows = this.gateRows;
        final int[] rowOff = this.gateRowOff;
        final int[] rowCnt = this.gateRowCount;
        final byte[] done = this.gateDone;
        int node = (meta >>> 21) & 0x7FF;
        if (WTRACE) {
            System.err.println("[gate] consult pos=" + pos + " to=" + to + " node=" + node);
        }
        int steps = done.length + 1; // belt: acyclic by construction
        while (steps-- > 0) {
            if (done[node] != 0) {
                return true; // the iteration completes: java's kill fires
            }
            if (pos >= to) {
                return false; // no input left: the body cannot complete
            }
            int c = Alphabet.decode(input, pos, to);
            int off = rowOff[node];
            int cnt = rowCnt[node];
            int next = -1;
            for (int r = 0; r < cnt; r++) {
                int o = (off + r) * 3;
                if (c >= rows[o] && c <= rows[o + 1]) {
                    next = rows[o + 2];
                    break;
                }
            }
            if (next < 0) {
                return false; // the body dies on this codepoint: the accept commits
            }
            node = next;
            pos += c > 0xFFFF ? 2 : 1;
        }
        return false; // unreachable on a well-formed table
    }

    /** Extract single-start walk for the scan loops, mode-selected. */
    private MatchHolder extractWalkAt(String input, int start, int to, MatchScratch sc) {
        return fastPath ? tryStartFast(input, start, to, sc) : extractFrom(input, start, to, sc);
    }

    /**
     * Literal-chain candidate scan: every match must contain the needle at
     * {@link #prefixOffset} units from its start, so indexOf enumerates
     * exactly the possible starts (candidate = hit − offset, always ≥
     * searchFrom by the loop's own arithmetic) — no hits means no match.
     * The resume floor is the HIT floor (idx + 1): the next candidate's hit
     * may sit as early as idx + 1 when needle hits are denser than the
     * offset (needle "a" at offset 1 on "a☺aa"). The end guard is evaluated
     * at the hit, the start guard at the candidate; word gates ride the
     * exact walk, which evaluates them at the candidate position.
     * <p>
     * Boolean mode (extract=false) runs a boolean walk per candidate and
     * returns {@link #SCAN_HIT_OUT} on a hit. Extract mode (extract=true)
     * runs an extract walk per candidate, pre-filtered by the boolean walk
     * after {@link #ADAPTIVE_PREFILTER_AFTER} failed extract walks, and
     * returns the match on a hit. Both modes return null when no hits
     * remain (no match can exist) or {@link #PREFIX_BUDGET_OUT} when the
     * walk budget is spent (dense-hit adversarial shapes — the caller falls
     * through to a complete-search ladder).
     */
    private MatchHolder prefixScan(String input, int searchFrom, int to, boolean extract, MatchScratch sc) {
        final String needle = this.prefixNeedle;
        final int nlen = needle.length();
        final int off = this.prefixOffset;
        int hitFloor = searchFrom + off;
        int walks = 0;
        while (true) {
            int idx = input.indexOf(needle, hitFloor);
            if (idx < 0) {
                return null;
            }
            hitFloor = idx + 1;
            int cand = idx - off;
            if (RunnerTables.needleEndOverlapsPair(input, idx, nlen)) {
                continue;
            }
            if (scanSkipsPairs && Alphabet.pairInterior(input, cand)) {
                continue;
            }
            if (extract) {
                if (walks >= ADAPTIVE_PREFILTER_AFTER && !boolWalkAt(input, cand, to, sc)) {
                    if (++walks > PREFIX_WALK_BUDGET) {
                        return PREFIX_BUDGET_OUT;
                    }
                    continue;
                }
                MatchHolder h = extractWalkAt(input, cand, to, sc);
                if (h != null) {
                    return h;
                }
            } else if (boolWalkAt(input, cand, to, sc)) {
                return SCAN_HIT_OUT;
            }
            if (++walks > PREFIX_WALK_BUDGET) {
                return PREFIX_BUDGET_OUT;
            }
        }
    }

    /**
     * First-char-set candidate scan (short inputs): one bit test per char,
     * exact walk per candidate. Coverage is complete — startBits is only
     * built when the start state cannot accept, so every match consumes a
     * first char carrying its bit.
     * <p>
     * Boolean mode (extract=false) runs a boolean walk per candidate and
     * returns {@link #SCAN_HIT_OUT} on a hit. Extract mode (extract=true)
     * runs an extract walk per candidate, pre-filtered by the boolean walk
     * after {@link #ADAPTIVE_PREFILTER_AFTER} failed extract walks
     * (dense-candidate no-match shapes), and returns the match on a hit.
     * Both modes return null when the scan exhausts with no hit.
     */
    private MatchHolder candScan(String input, int from, int to, boolean extract, MatchScratch sc) {
        final long[] sb = this.startBits;
        int fails = 0;
        for (int p = from; p < to; p++) {
            char c = input.charAt(p);
            if ((sb[c >>> 6] >>> (c & 63) & 1L) == 0L) {
                continue;
            }
            if (scanSkipsPairs && c >= 0xDC00 && Alphabet.pairInterior(input, p)) {
                continue;
            }
            if (extract) {
                if (fails >= ADAPTIVE_PREFILTER_AFTER && !boolWalkAt(input, p, to, sc)) {
                    continue;
                }
                MatchHolder h = extractWalkAt(input, p, to, sc);
                if (h != null) {
                    return h;
                }
                fails++;
            } else if (boolWalkAt(input, p, to, sc)) {
                return SCAN_HIT_OUT;
            }
        }
        return null;
    }

    /**
     * Record a strategy decision point (no-op unless tracing). Public: the
     * ASM backend's emitted ladder calls it from generated classes.
     */
    @EmittedSurface
    public static void trace(Strategy s) {
        if (TRACE) {
            TRACE_BUF.get().add(s);
        }
    }

    /**
     * Enable/disable strategy tracing at runtime (conformance-test hook).
     */
    public static void setTracing(boolean on) {
        TRACE = on;
    }

    /**
     * Snapshot and clear this thread's recorded strategy sequence.
     */
    public static List<Strategy> traceSnapshot() {
        ArrayList<Strategy> buf = TRACE_BUF.get();
        List<Strategy> out = Collections.unmodifiableList(new ArrayList<>(buf));
        buf.clear();
        return out;
    }

    // ===== forced-strategy hook (fuzz cross-rung differential) =====
    //
    // Test-only: starts the VM search ladder AT a given rung instead of at
    // the top — every rung at or above the forced one is skipped, rungs
    // below it still run (their natural fall-through, budgets included).
    // Only the three complete-search rungs are forceable: any of them can
    // answer any find() alone, so a forced run must return exactly what the
    // natural ladder returns — the invariant the fuzzer checks per case.
    // ORIGIN_SIM is valid only on fastPath DFAs (mask-free simulation) and
    // degrades to the trigger scan otherwise. The ASM tier ignores the hook
    // entirely: its emitted ladder is frozen at compile time, and parity is
    // preserved because both ladders must agree with the oracle anyway.
    // Zero cost when unused: one volatile read per entry call.
    /**
     * Force this thread's VM search entries to start at {@code s} (null =
     * natural ladder). Not consulted by the ASM backend or the anchored
     * entries ({@code matches()}/{@code lookingAt()}); callers must clear
     * it in a {@code finally}.
     */
    public static void setForcedStrategy(Strategy s) {
        if (s != null) {
            anyForced = true;
        }
        FORCED.set(s);
    }

    static Strategy forcedStrategy() {
        return anyForced ? FORCED.get() : null;
    }

    /**
     * Pooled register file for walk leaves: grow-only reuse of
     * {@code MatchScratch.regs} — the same carrier the interpreter's walks
     * use — shared with the ASM-generated tier, whose {@code extractOne}/
     * {@code wholeOne} leaves call this hook by name (INVOKESTATIC, no
     * receiver: monomorphic by construction). One carrier per
     * {@link io.github.jemmix.tdfa.core.engine.Matcher} (the caller owns the
     * lifetime).
     *
     * <p>Correctness contract: contents are undefined on take — callers fill
     * {@code [0, n)} before reading — and callers must clone before the
     * array escapes (walks clone into their result holder on success). The
     * returned array may be longer than {@code n} (grown by a
     * capture-heavier pattern on this carrier); only {@code [0, n)} is
     * meaningful, and downstream consumers (MatchHolder/MatchResult) index
     * within the pattern's register count, never the array length.
     */
    @EmittedSurface
    public static int[] takeRegs(int n, MatchScratch sc) {
        // sc may be null from carrier-free engines' direct callers
        // (CompiledRegex/findAll shape); allocate a fresh carrier per call.
        return (sc != null ? sc : new MatchScratch()).takeRegs(n);
    }

    /**
     * Multi-valued tag tree carrier hook: the tree the walk's append ops
     * allocate in, reset for this walk ({@link MatchScratch#takeTree()}).
     * Linked by name from generated engines ({@code extractOne}/
     * {@code wholeOne} leaves); only multi-valued artifacts call it.
     */
    @EmittedSurface
    public static TagTree takeTree(MatchScratch sc) {
        return (sc != null ? sc : new MatchScratch()).takeTree();
    }

    /**
     * One multi-valued append ({@link Tdfa#OP_APPEND_POS}):
     * {@code tree.append(head, value)} as a static hook the generated
     * engines link by name.
     */
    @EmittedSurface
    public static int appendVal(int head, int value, TagTree tree) {
        return tree.append(head, value);
    }

    /**
     * Set state {@code s} in {@code next} (if absent) with origin {@code o} in
     * {@code originNext}; min-merge if already present. {@code originNext} is
     * only read for states whose bit is set in {@code next} (implying a
     * this-step write), so stale values are never observed.
     */
    private static void setOrigin(int[] next, int[] originNext, int s, int o) {
        int w = s >>> 5, b = 1 << (s & 31);
        if ((next[w] & b) == 0) {
            next[w] |= b;
            originNext[s] = o;
        } else if (o < originNext[s]) {
            originNext[s] = o;
        }
    }

    private static void applyOps(int[] ops, int opsOff, int[] regs, int pos, TagTree tree) {
        for (int j = opsOff;; j += 3) {
            int op = ops[j];
            if (op == Tdfa.OP_END) {
                return;
            }
            int dst = ops[j + 1];
            if (op == Tdfa.OP_SET_POS) {
                regs[dst] = pos;
            } else if (op == Tdfa.OP_COPY) {
                regs[dst] = regs[ops[j + 2]];
            } else if (op == Tdfa.OP_SET_NIL) {
                regs[dst] = -1;
            } else if (op == Tdfa.OP_APPEND_POS) {
                // multi-valued artifacts only (validated at construction);
                // tree is non-null exactly for those walks
                regs[dst] = tree.append(regs[ops[j + 2]], pos);
            } else {
                regs[dst] = -1;
            }
        }
    }

    /**
     * Wide-class dispatch (see {@link #wide}): the range-entry index for
     * {@code cp} in {@code state} — {@code -1} dead, {@link
     * Integer#MIN_VALUE} state not indexed (caller keeps its binary
     * search). Exact wherever built: disjoint ranges admit at most one
     * containing entry, so this resolves precisely the entry the binary
     * search finds; masks, dead markers, and ops stay in the entry.
     */
    private int wideRangeIndex(int state, int cp) {
        return wide.rangeIndex(state, cp);
    }

    /**
     * The containing entry's target for {@code cp} in state {@code s} by
     * binary search ({@code -1} dead or absent) — the disjoint artifacts'
     * dispatch, shared by the simulations' non-indexed states and the
     * paths with no wide index (see {@link WideDispatch}). Fast-path
     * callers guarantee pairwise-disjoint ranges, so the one entry the
     * search finds is the whole answer.
     */
    private int disjointTarget(int s, int c) {
        final int[] rg = this.ranges;
        int base = stateBase[s];
        int rlo = 0, rhi = ((stateMeta[s] >>> 1) & 0xFFFF) - 1;
        while (rlo <= rhi) {
            int mid = (rlo + rhi) >>> 1;
            int mo = (base + mid) * 5;
            if (c < rg[mo]) {
                rhi = mid - 1;
            } else if (c > rg[mo + 1]) {
                rlo = mid + 1;
            } else {
                return rg[mo + 2];
            }
        }
        return -1;
    }

    @EmittedSurface
    @Override
    public int groupCount() {
        return tdfa.groupCount;
    }

    @EmittedSurface
    @Override
    public Map<String, Integer> namedGroups() {
        return tdfa.namedGroups;
    }

    // ===== Lazy search-DFA (trigger scan with kill-point windows) =====

    @EmittedSurface
    @Override
    public int programSize() {
        return tdfa.stateCount;
    }

    @EmittedSurface
    @Override
    public boolean matches(CharSequence input) {
        if (input instanceof String) {
            String s = (String) input;
            if (fastPath) {
                trace(Strategy.ANCHORED_FAST);
                return runStringAnchoredFast(s);
            }
            trace(Strategy.ANCHORED);
            return runStringAnchored(s) >= 0;
        }
        trace(Strategy.GENERIC);
        return runGeneric(input, 0, input.length(), true, new MatchScratch()) != null;
    }

    @EmittedSurface
    @Override
    public boolean find(CharSequence input) {
        if (input instanceof String) {
            String s = (String) input;
            Strategy force = forcedStrategy();
            if (force != null) {
                return forcedSearch(s, 0, s.length(), new MatchScratch(), force) != null;
            }
            int len = s.length();
            if (literalNeedle != null) {
                trace(Strategy.LITERAL);
                return RunnerTables.literalIndexOf(s, literalNeedle, 0, scanSkipsPairs) >= 0;
            }
            MatchScratch sc = new MatchScratch();
            if (fastPath) {
                return runStringFindFast(s, len, sc);
            }
            int maxStart = absBeginBound ? 0 : len;
            if (maxStart > 0) {
                // One exact walk from 0 first: for prefix-chain DFAs (e.g.
                // \p{L}{256}) a match at/near 0 answers in O(len) while the
                // trigger's raw-scan pre-check is O(len^2) in live-set size.
                trace(Strategy.EXACT_FROM);
                if (runStringMatchFrom(s, 0, len) >= 0) {
                    return true;
                }
                // Literal-prefix candidate scan (see prefixScan): no
                // hits ⇒ no match. Budget exhaustion falls through to the
                // trigger scan + restart loop below.
                if (prefixNeedle != null) {
                    trace(Strategy.PREFIX);
                    MatchHolder ph = prefixScan(s, 1, len, false, null);
                    if (ph == SCAN_HIT_OUT) {
                        return true;
                    }
                    if (ph == null) {
                        return false;
                    }
                }
                // Short inputs: first-char-set candidate scan with exact
                // (mask-aware) walks instead of the raw-scan simulation.
                if (startBits != null && len <= CAND_SCAN_MAX) {
                    trace(Strategy.CAND_SCAN);
                    return candScan(s, 1, len, false, null) != null;
                }
                // The trigger scan and the origin sim step CODEPOINTS; under
                // unit semantics (CODEPOINT_BOUNDARIES unset) the unit twin
                // of the raw scan carries the interior-unit starts and
                // bounds the complete restart loop the same way.
                int w = scanSkipsPairs ? triggerScan(s, 0, len, sc) : unitTrigger(s, 0, len, sc);
                if (w < 0) {
                    return false;
                }
                trace(Strategy.WALK_RESTART);
                for (int from = Math.max(w, 1); from <= maxStart; from++) {
                    if (scanSkipsPairs && Alphabet.pairInterior(s, from)) {
                        continue;
                    }
                    int res = runStringMatchFrom(s, from, len);
                    if (res >= 0) {
                        return true;
                    }
                }
                return false;
            }
            trace(Strategy.EXACT_FROM);
            return runStringMatchFrom(s, 0, len) >= 0;
        }
        trace(Strategy.GENERIC);
        return runGeneric(input, 0, input.length(), false, new MatchScratch()) != null;
    }

    /**
     * Carrier-aware match: {@code sc} holds this call's reusable buffers
     * (see {@link MatchScratch}); a {@link io.github.jemmix.tdfa.core.engine.Matcher}
     * passes its own carrier so iteration pools across calls, carrier-less
     * callers may pass null (a fresh carrier is allocated on demand).
     */
    @EmittedSurface
    @Override
    public boolean usesPrevMatchEnd() {
        return needsPrevEnd;
    }

    /** {@inheritDoc} — {@code \b{g}}: the boundary scan reads the
     *  carrier's origin; emitted shells route such artifacts to the
     *  machinery (emission-time selection). */
    @Override
    public boolean usesGraphemeBounds() {
        return needsGraphBound;
    }

    /** {@inheritDoc} — the {@code $} family reads the unit before the
     *  position against the full text (java's {@code Dollar}), bounds or
     *  none: a region view starting at a {@code \r\n}'s {@code \n} would
     *  hide the {@code \r}. */
    @Override
    public boolean usesDollarEnds() {
        return needsDollarEnds;
    }

    @EmittedSurface
    @Override
    public MatchResult match(CharSequence input, int from, MatchScratch sc) {
        // Interface contract (see RegexEngine.match): clean bounds failure,
        // never the walk's raw StringIndexOutOfBoundsException.
        if (from < 0 || from > input.length()) {
            throw fromOutOfBounds(from, input.length());
        }
        if (sc == null) {
            if (needsPrevEnd) {
                // \G consults the previous-match base — semantic state only
                // the matcher's carrier carries. Never silently debase.
                throw new UnsupportedOperationException(
                    "\\G patterns require the scratch carrier (the previous-match base) — pass the matcher's carrier");
            }
            sc = new MatchScratch();
        }
        MatchHolder h;
        if (needsPrevEnd || needsUnixBits || needsOtherBits || (needsGraphBound && !(input instanceof String))) {
            // \G / the unix and other-bit families / the region and
            // CharSequence paths of \b{g} never ride the fast lanes: their
            // flag tables carry the extra dimensions and every predicate
            // consults the threaded bases (\b{g}'s scan origin rides the
            // carrier) — the region seam's posture, one walk family for the
            // family of bases.
            trace(Strategy.GENERIC);
            h = runGeneric(input, from, input.length(), false, false, sc, 0, input.length(), 0, input.length(),
                gBase(sc), gbOrig(sc));
        } else if (needsGraphBound) {
            // E5 (docs/grapheme-scan-ladder.md): a graph-boundary artifact
            // over a String rides the SEARCH LADDER — the precomposed origin
            // consult (sc.gbFirstB) answers the graph bit in O(1), so the
            // linear candidate scan serves it exactly like the word-boundary
            // family. The restart-per-position walk (runGeneric) was the
            // quadratic every HANG_ENGINE record sat on. The fast lane stays
            // graph-free (its walks are sc-less); the region and view paths
            // route above.
            String sg = (String) input;
            h = runStringExtract(sg, from, sg.length(), sc);
        } else if (input instanceof String) {
            String s = (String) input;
            Strategy force = forcedStrategy();
            h = force != null ? forcedSearch(s, from, s.length(), sc, force)
                : fastPath ? runStringExtractFast(s, from, s.length(), sc) : runStringExtract(s, from, s.length(), sc);
        } else {
            trace(Strategy.GENERIC);
            h = runGeneric(input, from, input.length(), false, sc);
        }
        if (h == null) {
            return null;
        }
        if (tdfa.fixedBase != null) {
            MatchResult.reconstructFixed(h.regs, tdfa.finalRegBase, tdfa.fixedBase, tdfa.fixedOffset);
        }
        return new MatchResult(h.regs, tdfa.finalRegBase, tdfa.groupCount, h.matchStart, h.matchEnd, h.tree);
    }

    /**
     * The shared out-of-range {@code from} failure: the interpreter checks
     * inline, and the generated INLINED match ladders link this hook on their
     * cold branch so both tiers throw the identical polite message instead
     * of the raw walk failure (a beyond-length {@code from} would otherwise
     * surface as a corrupt match or a wrong {@code null}).
     */
    @EmittedSurface
    public static IndexOutOfBoundsException fromOutOfBounds(int from, int len) {
        return new IndexOutOfBoundsException("from: " + from + ", length: " + len);
    }

    /**
     * Whole-input match ({@link WholeEngine#matchWhole}): anchored at 0, runs
     * to end-of-input, and succeeds iff an accept config is ALIVE exactly at
     * EOF — mid-walk accepts (multiline {@code $}, unanchored prefixes) are
     * stepped past, never recorded. Requires transitions that keep
     * full-match continuations past an earlier higher-priority accept
     * ({@code (a|ab)} on {@code "ab"}): either a cut-free artifact
     * ({@link io.github.jemmix.tdfa.core.determinize.Determinizer#compileUnpruned}), a pruned artifact whose cut never
     * fired, or a pruned artifact with its partial-whole side table — the
     * walk then dispatches on the side entries of the states whose cut
     * deleted continuations ({@link Tdfa#wholeRanges}).
     *
     * <p>Transition machinery is a verbatim transplant of {@link #extractFrom}'s
     * (flat dispatch / binary search / most-specific-mask ownership with dead
     * markers, entry masks checked before ops run); only the accept protocol
     * differs: no stop table, one gate + φ application at EOF.
     *
     * <p>Carrier-aware whole match — see {@link #match(CharSequence, int, MatchScratch)}
     * for the reuse contract.
     */
    @EmittedSurface
    @Override
    public MatchResult matchWhole(CharSequence input, MatchScratch sc) {
        if (sc == null) {
            if (needsPrevEnd) {
                throw new UnsupportedOperationException(
                    "\\G patterns require the scratch carrier (the previous-match base) — pass the matcher's carrier");
            }
            sc = new MatchScratch();
        }
        if (needsPrevEnd || needsGraphBound || needsUnixBits || needsOtherBits) {
            // \G / \b{g} artifacts serve the whole discipline through the
            // region-generalized walk (match's routing, the (t, t) shape).
            trace(Strategy.GENERIC);
            MatchHolder h = runGeneric(input, 0, input.length(), true, true, sc, 0, input.length(), 0, input.length(),
                gBase(sc), gbOrig(sc));
            if (h == null) {
                return null;
            }
            if (tdfa.fixedBase != null) {
                MatchResult.reconstructFixed(h.regs, tdfa.finalRegBase, tdfa.fixedBase, tdfa.fixedOffset);
            }
            return new MatchResult(h.regs, tdfa.finalRegBase, tdfa.groupCount, h.matchStart, h.matchEnd, h.tree);
        }
        trace(input instanceof String ? Strategy.ANCHORED : Strategy.GENERIC);
        MatchHolder h = wholeWalk(input, 0, input.length(), sc);
        if (h == null) {
            return null;
        }
        if (tdfa.fixedBase != null) {
            MatchResult.reconstructFixed(h.regs, tdfa.finalRegBase, tdfa.fixedBase, tdfa.fixedOffset);
        }
        return new MatchResult(h.regs, tdfa.finalRegBase, tdfa.groupCount, h.matchStart, h.matchEnd, h.tree);
    }

    /**
     * Whole-walk (String and generic CharSequence); null = not a full match. See {@link #matchWhole}.
     */
    private MatchHolder wholeWalk(CharSequence input, int from, int to, MatchScratch sc) {
        final int[] sm = this.stateMeta;
        final int[] rg = this.ranges;
        final int[] op = this.ops;
        final int[] sem = this.stateEntryMask;
        final int[] sam = this.stateAcceptMask;
        final int[] arf = this.asciiRangeFlat; // non-null iff rangesDisjoint
        final int limit = this.latinLimit;
        final int[] regs;
        final TagTree tree = multi ? takeTree(sc) : null;
        if (regSize == 0) {
            regs = null;
        } else {
            regs = takeRegs(regSize, sc);
            Arrays.fill(regs, 0, regSize, -1);
        }
        int state = startState;
        int pos = from;

        // Entry check for start state — inline
        {
            int entryReq = sem[state];
            if (entryReq != 0 && !maskSatisfiedCS(input, pos, to, entryReq)) {
                return null;
            }
        }

        int posFlags = -1;
        final int[] wrg = this.wholeRanges;
        final int[] wBase = this.wholeBase;
        final int[] wCount = this.wholeCount;
        final int[] wRhp = this.wholeRhp;
        while (pos < to) {
            int c = Alphabet.decode(input, pos, to);
            // Partial-whole side table: states whose pike cut deleted
            // continuations dispatch on their UNCUT whole relation; every
            // other state's whole relation IS the pruned one.
            final int[] table;
            final int[] tableRhp;
            int base, count;
            boolean wholeState = wrg != null && wBase[state] >= 0;
            if (wholeState) {
                table = wrg;
                tableRhp = wRhp;
                base = wBase[state];
                count = wCount[state];
            } else {
                table = rg;
                tableRhp = rhp;
                base = stateBase[state];
                count = (sm[state] >>> 1) & 0xFFFF;
            }
            int chosen = -1, chosenTarget = 0;
            int ri;
            if (wholeState) {
                ri = Integer.MIN_VALUE; // flat/walk tables index the pruned layout
            } else if (arf != null && c < limit) {
                // Disjoint ranges: at most one entry contains c, so entry
                // priority is moot and the flat table is exact.
                ri = arf[state * limit + c];
            } else if (wide != null) {
                // Same exactness contract as the flat table above (see
                // WideDispatch); MIN_VALUE = not indexed → binary search.
                ri = wideRangeIndex(state, c);
            } else {
                ri = Integer.MIN_VALUE;
            }
            if (ri == Integer.MIN_VALUE) {
                // Binary search rightmost entry with lo <= c, then walk back
                // while the per-state prefix-max-hi still reaches c; the MOST
                // SPECIFIC satisfied mask owns the step (see extractFrom).
                int rlo = 0, rhi = count - 1, anchor = -1;
                while (rlo <= rhi) {
                    int mid = (rlo + rhi) >>> 1;
                    if (table[(base + mid) * 5] <= c) {
                        anchor = mid;
                        rlo = mid + 1;
                    } else {
                        rhi = mid - 1;
                    }
                }
                int best = -1, bestSpec = -1;
                for (int i = anchor; i >= 0 && tableRhp[base + i] >= c; i--) {
                    int o = (base + i) * 5;
                    if (c <= table[o + 1]) {
                        int requiredMask = table[o + 4];
                        if (requiredMask != 0) {
                            if (posFlags < 0) {
                                posFlags = positionFlagsCS(input, pos, to);
                            }
                            if ((posFlags & requiredMask) != requiredMask) {
                                continue;
                            }
                        }
                        int spec = Integer.bitCount(requiredMask);
                        if (spec >= bestSpec) {
                            best = i;
                            bestSpec = spec;
                        } // >= : lower index wins ties
                    }
                }
                if (best >= 0) {
                    int o = (base + best) * 5;
                    int target = table[o + 2];
                    if (target < 0) {
                        return null;
                    } // dead marker of the owning context
                    chosen = o;
                    chosenTarget = target;
                }
            } else if (ri >= 0) {
                int o = (base + ri) * 5;
                int target = table[o + 2];
                if (target >= 0) {
                    int requiredMask = table[o + 4];
                    boolean ok = requiredMask == 0;
                    if (!ok) {
                        if (posFlags < 0) {
                            posFlags = positionFlagsCS(input, pos, to);
                        }
                        ok = (posFlags & requiredMask) == requiredMask;
                    }
                    if (ok) {
                        chosen = o;
                        chosenTarget = target;
                    }
                }
            }
            if (chosen < 0) {
                return null;
            } // dead: no full match through this prefix
              // Target entry mask is a position predicate, evaluated BEFORE the
              // transition's ops run (see extractFrom).
            int width = c > 0xFFFF ? 2 : 1;
            int entryReqNext = sem[chosenTarget];
            if (entryReqNext != 0 && !maskSatisfiedCS(input, pos + width, to, entryReqNext)) {
                return null;
            }
            if (regs != null) {
                int opsOff = table[chosen + 3];
                if (opsOff != 0) {
                    applyOps(op, opsOff, regs, pos, tree);
                }
            }
            state = chosenTarget;
            if (width == 2) {
                pos++;
            }
            pos++;
            posFlags = -1;
        }
        // EOF: an alive accept config here consumed exactly [from, to) — a
        // full match. Gate and apply the winner's φ reading EOF-time registers.
        if ((sm[state] & 1) == 0) {
            return null;
        }
        int eofFlags = positionFlagsCS(input, to, to);
        final int[] fm = this.finalOpsByMask;
        if (fm != null) {
            int cell = fm[state * posCells + eofFlags];
            if (cell < 0) {
                return null;
            } // no accept config alive under these posFlags
            if (regs != null && cell != 0) {
                applyOps(op, cell, regs, to, tree);
            }
        } else {
            int acceptMask = sam[state];
            if (acceptMask != 0 && (eofFlags & acceptMask) != acceptMask) {
                return null;
            }
            if (regs != null) {
                applyFinalOps(state, regs, to, tree);
            }
        }
        return new MatchHolder(from, to, regs == null ? new int[0] : regs.clone(), multi ? tree.snapshot() : null);
    }

    /**
     * String find with anchor enforcement and register extraction.
     */
    private MatchHolder runStringExtract(String input, int from, int to, MatchScratch sc) {
        int maxStart = absBeginBound ? 0 : to;
        // One exact walk from `from` first (match at/near from is the common
        // case and answers in O(len) — cheaper than any pre-check; see find()).
        {
            trace(Strategy.EXACT_FROM);
            MatchHolder direct = extractFrom(input, from, to, sc);
            if (direct != null) {
                return direct;
            }
        }
        // Literal-prefix candidate scan (see prefixScan): no hits ⇒
        // no match. Budget exhaustion falls through to the trigger scan,
        // which is a complete search.
        if (maxStart > 0 && prefixNeedle != null) {
            trace(Strategy.PREFIX);
            MatchHolder hp = prefixScan(input, from + 1, to, true, sc);
            if (hp != PREFIX_BUDGET_OUT) {
                return hp; // the hit, or no hits at all — either way decided
            }
        }
        // Short inputs: first-char-set candidate scan with exact (mask-aware)
        // walks instead of the trigger scan + restart loop. Zero-length
        // matches are impossible here (startBits is only built when the start
        // state cannot accept), so bit coverage is complete.
        if (maxStart > 0 && startBits != null && to - from <= CAND_SCAN_MAX) {
            trace(Strategy.CAND_SCAN);
            return candScan(input, from + 1, to, true, sc);
        }
        // Trigger scan: multi-state pass that both proves no-match and
        // bounds the restart loop to the kill-point window (no configuration
        // alive before W can produce a match). Under unit semantics the
        // codepoint-stepped proof would miss interior-unit starts, so the
        // unit twin of the raw scan serves instead — same two products
        // (no-match proof, kill-point window) with the interior seeds
        // folded in (see unitRawScan).
        if (maxStart > 0) {
            int w = scanSkipsPairs ? triggerScan(input, from, to, sc) : unitTrigger(input, from, to, sc);
            if (w < 0) {
                return null;
            }
            if (w > from + 1) {
                from = w - 1;
            }
        }
        trace(Strategy.WALK_RESTART);
        for (int startSearch = from + 1; startSearch <= maxStart; startSearch++) {
            if (scanSkipsPairs && Alphabet.pairInterior(input, startSearch)) {
                continue;
            }
            if (WTRACE) {
                System.err.println("[walk] === start " + startSearch);
            }
            MatchHolder h = extractFrom(input, startSearch, to, sc);
            if (h != null) {
                return h;
            }
        }
        return null;
    }

    /**
     * Forced-strategy search (fuzz cross-rung differential, see
     * {@link #setForcedStrategy}): answers the same question as the two
     * ladders above but ENTERS at the forced rung, keeping the natural
     * fall-through below it. Every path must return exactly what the
     * natural ladder returns — that equivalence is the invariant the fuzzer
     * asserts per case.
     */
    private MatchHolder forcedSearch(String input, int from, int to, MatchScratch sc, Strategy force) {
        if (sc == null) {
            sc = new MatchScratch();
        }
        switch (force) {
            case ORIGIN_SIM :
                if (fastPath && scanSkipsPairs) {
                    // Verbatim rung 2 of runStringExtractFast: budgeted sim
                    // with the live-set handoff to the trigger on exhaustion
                    // (one pass, see originSimRungTop), exact walk, defensive
                    // restart. (The prefix/candidate scans above it are
                    // skipped — the sim is a complete search on its own.)
                    trace(Strategy.ORIGIN_SIM);
                    int leftmost = originSimRungTop(input, from, to, LSS_BUDGET_CHARS, sc);
                    if (leftmost < 0) {
                        return null;
                    }
                    MatchHolder h = tryStartFast(input, leftmost, to, sc);
                    if (h != null) {
                        return h;
                    }
                    trace(Strategy.WALK_RESTART);
                    return restartExtract(input, leftmost + 1, to, from, sc);
                }
                // The mask-free sim is fastPath-only; degrade to the trigger
                // scan (the generic ladder's complete search).
                // fall through
            case RAW_SCAN : {
                // The lane's own trigger rung: the codepoint memo under
                // CODEPOINT_BOUNDARIES, the unit raw scan (interior seeds,
                // see unitTrigger) under unit semantics — both bound the
                // restart loop to the kill-point window below, mirroring
                // the natural ladder's routing.
                int w = scanSkipsPairs ? triggerScan(input, from, to, sc) : unitTrigger(input, from, to, sc);
                if (w < 0) {
                    return null;
                }
                // The caller's `from` gets the same unguarded exact walk the
                // natural ladders give it first (mid-pair starts included —
                // find(int) can land there); the restart loop then resumes at
                // max(from+1, w), mirroring the generic ladder's
                // `from = w-1; loop from from+1` — which never walks w-1
                // itself, a potential pair interior.
                trace(Strategy.EXACT_FROM);
                MatchHolder h = fastPath ? tryStartFast(input, from, to, sc) : extractFrom(input, from, to, sc);
                if (h != null) {
                    return h;
                }
                trace(Strategy.WALK_RESTART);
                int maxStart = absBeginBound ? from : to;
                for (int s = Math.max(from + 1, w); s <= maxStart; s++) {
                    if (scanSkipsPairs && Alphabet.pairInterior(input, s)) {
                        continue;
                    }
                    h = fastPath ? tryStartFast(input, s, to, sc) : extractFrom(input, s, to, sc);
                    if (h != null) {
                        return h;
                    }
                }
                return null;
            }
            case WALK_RESTART :
            default :
                return forcedRestart(input, from, to, sc);
        }
    }

    /**
     * The restart floor under a forced entry: an exact walk at every viable
     * start. {@code from} itself is walked even when it sits inside a
     * surrogate pair, mirroring the EXACT_FROM-at-from call every natural
     * ladder makes; later starts keep the pair-interior guard. Viable is
     * decided by the kill-point window — the same scan every natural
     * restart site consults ({@link #triggerScan}/{@link #unitTrigger},
     * the #76/#77 bound): no accept live anywhere proves no match at all,
     * and every surviving configuration started at or after {@code W}, so
     * starts below {@code W} are provably dead walks. Without it the floor
     * is n restarts x O(n) walks — the campaign 2026-10-24 finding-4
     * family ($/\B/^ gates after unbounded class-plus on stretched
     * no-match inputs) spent 20–36 s here per find, tripping the 10 s
     * watchdog as HANG_ENGINE; the windowed floor answers in one scan
     * plus the surviving window's walks.
     */
    private MatchHolder forcedRestart(String input, int from, int to, MatchScratch sc) {
        trace(Strategy.WALK_RESTART);
        MatchHolder h = fastPath ? tryStartFast(input, from, to, sc) : extractFrom(input, from, to, sc);
        int maxStart = absBeginBound ? from : to;
        if (h != null || maxStart == from) {
            return h;
        }
        int w = scanSkipsPairs ? triggerScan(input, from, to, sc) : unitTrigger(input, from, to, sc);
        if (w < 0) {
            return null;
        }
        for (int s = Math.max(from + 1, w); s <= maxStart; s++) {
            if (scanSkipsPairs && Alphabet.pairInterior(input, s)) {
                continue;
            }
            h = fastPath ? tryStartFast(input, s, to, sc) : extractFrom(input, s, to, sc);
            if (h != null) {
                return h;
            }
        }
        return null;
    }

    /**
     * One exact single-start walk; null = no match starting at startSearch.
     */
    private MatchHolder extractFrom(String input, int startSearch, int to, MatchScratch sc) {
        final int[] sm = this.stateMeta;
        final int[] rg = this.ranges;
        final int[] op = this.ops;
        final int[] sem = this.stateEntryMask;
        final int[] sam = this.stateAcceptMask;
        final int[] arf = this.asciiRangeFlat; // non-null iff rangesDisjoint
        final int limit = this.latinLimit;
        // Pooled regs (per-call carrier): the candidate-scan loops call this
        // per candidate and most walks fail — no allocation on that path. The
        // success path clones (line below) before returning, so the pool is
        // never handed out.
        final int[] regs;
        final TagTree tree = multi ? takeTree(sc) : null;
        if (regSize == 0) {
            regs = null;
        } else {
            regs = takeRegs(regSize, sc);
            Arrays.fill(regs, 0, regSize, -1);
        }
        int state = startState;
        int lastAcceptPos = -1;
        boolean haveAccept = false;
        int pos = startSearch;

        // Entry check for start state — inline
        {
            int entryReq = sem[state];
            if (entryReq != 0 && !maskSatisfied(input, pos, to, entryReq, sc)) {
                return null;
            }
        }

        int posFlags = -1;
        // E7's boundary state (the region walk's twin — see the check below
        // and docs/cluster-cut-by-region-end.md): the last CONFIRMED cluster
        // boundary at or before the current position, re-seeded per restart
        // (java's nextBoundary's own fresh-state contract).
        int gbPrev = startSearch;
        for (;; pos++) {
            int meta = sm[state];
            if (WTRACE) {
                System.err.println("[walk] pos=" + pos + " state=" + state + " accept=" + ((meta & 1) != 0));
            }
            if ((meta & 1) != 0) {
                // E7 (the region walk's twin, quoted there): an accept on
                // the atom's own tail state (bits 17 AND 19 — bit 17 alone
                // also fires on downstream accepts, whose positions are the
                // pattern's END, not the atom's exit) is real only when the
                // exit position is a grapheme-cluster boundary — java's
                // XGrapheme fails the whole atom when its boundary lands
                // past the region end, so the give-back's truncated accepts
                // ([0,1) of \X\B on "a\u0301", [0,2) of \X\b on a Devanagari
                // conjunct) never match. This lane's default-bounds finds
                // were the unchecked hole: the region walk has carried the
                // check since the E7 landing, but the give-back accepts here
                // fired unimpeded.
                boolean cutRejected = false;
                if ((meta & CUT_REJECT_META) != 0 && (meta & CUT_CONSUMED_META) != 0 && pos < to) {
                    int scanLimit = Math.min(pos + 2, input.length());
                    int b = nextGraphemeBoundary(input, gbPrev, scanLimit);
                    while (b < pos) {
                        gbPrev = b;
                        b = nextGraphemeBoundary(input, b, scanLimit);
                    }
                    cutRejected = b != pos;
                    if (!cutRejected) {
                        gbPrev = pos;
                    }
                }
                if (!cutRejected) {
                    // The possessive-exit completion gate: the accept rode a
                    // possessive fork's pure exit while the fork's body is
                    // still live in this kernel — java's kill fires iff the
                    // pending iteration completes, decided here by the
                    // compiled lookahead over the actual input (the one
                    // timing the flat artifact could not know: too early
                    // kills the mid-failure exits of family B, too late
                    // records the early accept of family A). Suppressed →
                    // the walk continues, exactly as java's backtracker
                    // would after the exit died.
                    if ((meta & EXIT_GATE_META) != 0 && exitGateKills(input, pos, to, meta)) {
                        cutRejected = true;
                    }
                }
                if (!cutRejected) {
                    final int[] fm = this.finalOpsByMask;
                    if (fm != null) {
                        // Position-aware table is authoritative: cell >= 0 = an
                        // accept config is alive under these posFlags (the gate
                        // the sam-intersection only approximates), cell = its φ.
                        if (posFlags < 0) {
                            posFlags = positionFlags(input, pos, to, sc);
                        }
                        int cell = fm[state * posCells + posFlags];
                        if (WTRACE) {
                            System.err.println("[walk]   fmCell=" + cell + " M=" + Integer.toBinaryString(posFlags));
                        }
                        if (cell >= 0) {
                            lastAcceptPos = pos;
                            haveAccept = true;
                            if (regs != null && cell != 0) {
                                applyOps(op, cell, regs, pos, tree);
                            }
                            if (!longestMatch && stopNow(state, posFlags)) {
                                break;
                            }
                        }
                    } else {
                        int acceptMask = sam[state];
                        if (acceptMask == 0) {
                            lastAcceptPos = pos;
                            haveAccept = true;
                            if (regs != null) {
                                applyFinalOps(state, regs, pos, tree);
                            }
                            if (!longestMatch) {
                                // stopNow ignores posFlags when the stop table is
                                // uniform (assertion-free) — skip the 2×charAt +
                                // word lookups; other readers recompute lazily.
                                if (posFlags < 0 && stopMaskUniform == null) {
                                    posFlags = positionFlags(input, pos, to, sc);
                                }
                                if (stopNow(state, posFlags)) {
                                    break;
                                }
                            }
                        } else {
                            if (posFlags < 0) {
                                posFlags = positionFlags(input, pos, to, sc);
                            }
                            if ((posFlags & acceptMask) == acceptMask) {
                                if (WTRACE) {
                                    System.err.println("[walk]   sam accept M=" + Integer.toBinaryString(posFlags)
                                        + " stop=" + stopNow(state, posFlags));
                                }
                                lastAcceptPos = pos;
                                haveAccept = true;
                                if (regs != null) {
                                    applyFinalOps(state, regs, pos, tree);
                                }
                                if (!longestMatch && stopNow(state, posFlags)) {
                                    break;
                                }
                            }
                        }
                    }
                } // !cutRejected
            }
            if (pos >= to) {
                break;
            }
            int c = Alphabet.decode(input, pos, to);
            int base = stateBase[state];
            int count = (meta >>> 1) & 0xFFFF;
            int chosen = -1, chosenTarget = 0;
            int ri;
            if (arf != null && c < limit) {
                // Disjoint ranges: at most one entry contains c, so entry
                // priority is moot and the flat table is exact.
                ri = arf[state * limit + c];
            } else if (wide != null) {
                // Wide dispatch: exact under the same disjointness contract
                // (see WideDispatch); MIN_VALUE = state not indexed → the
                // binary search below (overlapping masked artifacts).
                ri = wideRangeIndex(state, c);
            } else {
                ri = Integer.MIN_VALUE;
            }
            if (ri == Integer.MIN_VALUE) {
                // Binary search rightmost entry with lo <= c, then walk back
                // while the per-state prefix-max-hi still reaches c: visits
                // exactly the entries that can contain c, in
                // lowest-index-first priority order.
                int rlo = 0, rhi = count - 1, anchor = -1;
                while (rlo <= rhi) {
                    int mid = (rlo + rhi) >>> 1;
                    if (rg[(base + mid) * 5] <= c) {
                        anchor = mid;
                        rlo = mid + 1;
                    } else {
                        rhi = mid - 1;
                    }
                }
                // Walk back over containing entries. Ownership: the MOST
                // SPECIFIC satisfied mask wins (popcount of requiredMask);
                // ties fall to the lowest index (determinizer order). Pure
                // "lowest index" is wrong once overlapping contexts' ranges
                // differ in lo — a more-specific (e.g. dead-marker) entry at
                // a HIGHER lo/index gets shadowed by a broad mask-0 range
                // (e.g. .+?\b[^\d]* extending past its \b-gated accept
                // through the lazy body's '.' entry).
                int best = -1, bestSpec = -1;
                for (int i = anchor; i >= 0 && rhp[base + i] >= c; i--) {
                    int o = (base + i) * 5;
                    if (c <= rg[o + 1]) {
                        int requiredMask = rg[o + 4];
                        if (requiredMask != 0) {
                            if (posFlags < 0) {
                                posFlags = positionFlags(input, pos, to, sc);
                            }
                            if ((posFlags & requiredMask) != requiredMask) {
                                continue;
                            }
                        }
                        int spec = Integer.bitCount(requiredMask);
                        if (spec >= bestSpec) {
                            best = i;
                            bestSpec = spec;
                        } // >= : lower index wins ties
                    }
                }
                if (best >= 0) {
                    int o = (base + best) * 5;
                    int target = rg[o + 2];
                    if (target < 0) {
                        // Dead marker of the OWNING context (lowest satisfied):
                        // no continuation exists under this posFlags — lower-
                        // specificity ranges belong to contexts not alive here.
                        if (WTRACE) {
                            System.err.println("[walk]   c=" + Integer.toHexString(c) + " DEAD idx " + best + " mask="
                                + Integer.toBinaryString(rg[o + 4]) + " (M=" + Integer.toBinaryString(posFlags) + ")");
                        }
                        break;
                    }
                    if (WTRACE) {
                        System.err.println("[walk]   c=" + Integer.toHexString(c) + " pick idx " + best + " lo="
                            + Integer.toHexString(rg[o]) + " mask=" + Integer.toBinaryString(rg[o + 4]) + " -> "
                            + target + " (M=" + Integer.toBinaryString(posFlags) + ")");
                    }
                    chosen = o;
                    chosenTarget = target;
                }
            } else if (ri >= 0) {
                int o = (base + ri) * 5;
                int target = rg[o + 2];
                if (target >= 0) {
                    int requiredMask = rg[o + 4];
                    boolean ok = requiredMask == 0;
                    if (!ok) {
                        if (posFlags < 0) {
                            posFlags = positionFlags(input, pos, to, sc);
                        }
                        ok = (posFlags & requiredMask) == requiredMask;
                    }
                    if (ok) {
                        chosen = o;
                        chosenTarget = target;
                    }
                }
            }
            if (chosen < 0) {
                break;
            }
            // Target entry mask is a position predicate, evaluated BEFORE the
            // transition's ops run: a mask-failing transition is never taken,
            // so its tag writes must not contaminate the register file (a
            // later-recorded accept would read them — e.g. a skipped group
            // reporting empty instead of null).
            int width = c > 0xFFFF ? 2 : 1;
            int entryReqNext = sem[chosenTarget];
            if (entryReqNext != 0 && !maskSatisfied(input, pos + width, to, entryReqNext, sc)) {
                break;
            }
            if (regs != null) {
                int opsOff = rg[chosen + 3];
                if (opsOff != 0) {
                    applyOps(op, opsOff, regs, pos, tree);
                }
            }
            state = chosenTarget;
            if (width == 2) {
                pos++;
            }
            posFlags = -1;
        }
        if (!haveAccept) {
            return null;
        }
        int[] r = regs == null ? new int[0] : regs.clone();
        // Final ops already applied eagerly at accept-record time (BT22's
        // declaration semantics): they read the accept-time register values.
        // A lazy replay here would read end-of-walk values — any transition
        // taken between the accept and the break clobbers working registers
        // and inverts group spans (group start > end).
        return new MatchHolder(startSearch, lastAcceptPos, r, multi ? tree.snapshot() : null);
    }

    /**
     * Build the first-char candidate bitset from the start state's outgoing
     * ranges (dead targets excluded; mask-gated entries included — sound
     * over-approximation, the exact walk confirms). Ranges above the BMP OR
     * in the high-surrogate block: a supplementary first char begins with a
     * high surrogate unit, so those positions stay candidates.
     */
    private long[] buildStartBits() {
        final int[] sm = this.stateMeta, rg = this.ranges;
        int meta = sm[startState];
        int base = stateBase[startState], cnt = (meta >>> 1) & 0xFFFF;
        long[] bits = new long[1024];
        boolean any = false;
        for (int i = 0; i < cnt; i++) {
            int o = (base + i) * 5;
            if (rg[o + 2] < 0) {
                continue;
            } // dead: never a first char
            int lo = Math.max(rg[o], 0), hi = Math.min(rg[o + 1], 0xFFFF);
            for (int c = lo; c <= hi; c++) {
                bits[c >>> 6] |= 1L << (c & 63);
            }
            if (rg[o + 1] > 0xFFFF) {
                for (int c = 0xD800; c <= 0xDBFF; c++) {
                    bits[c >>> 6] |= 1L << (c & 63);
                }
            }
            any = true;
        }
        return any ? bits : null;
    }

    /**
     * Accept liveness of a simulation state set at {@code pos}: plain
     * acceptBits intersection when no accepting state is gated (the
     * exact fast path), else per-accepting-state — an ungated accept
     * reports immediately; a gated one only when its gate holds at
     * {@code pos} (accept mask via the mask-directed predicate; φ cell
     * via the step's posFlags — the walks' own branches, see
     * maskedAcceptStates). Suppression only ever DELAYS the trigger's
     * products (a later window W, or the -1 no-match proof); an accept
     * that can hold is still reported, so the restart ladder's
     * enumeration stays complete. {@code flags} is the caller's
     * one-element posFlags cache for the position — the φ lookups share
     * it (computed at most once per position, and only when a gated
     * accept is actually live).
     */
    private boolean acceptLive(String input, int pos, int to, int[] live, int[] flags, MatchScratch sc) {
        final int[] ab = acceptBits;
        if (maskedAcceptStates == null) {
            for (int w = 0; w < stateWords; w++) {
                if ((live[w] & ab[w]) != 0) {
                    return true;
                }
            }
            return false;
        }
        for (int w = 0; w < stateWords; w++) {
            int both = live[w] & ab[w];
            while (both != 0) {
                int bit = Integer.numberOfTrailingZeros(both);
                both &= both - 1;
                if (acceptStateLive(input, pos, to, (w << 5) + bit, flags, sc)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The per-state gate probe: 0-mask accepts hold, φ cells decide by
     *  the step's posFlags, masked ones by the mask-directed predicate. */
    private boolean acceptStateLive(String input, int pos, int to, int s, int[] flags, MatchScratch sc) {
        final int[] sam = stateAcceptMask;
        final int[] fm = this.finalOpsByMask;
        // gate: -1 = φ cell decides, 0 = ungated, else the accept mask
        int gate = fm != null ? -1 : (sam == null ? 0 : sam[s]);
        if (gate == 0) {
            return true; // ungated accept
        }
        if (gate < 0) {
            if (flags[0] < 0) {
                flags[0] = positionFlags(input, pos, to, sc);
            }
            return fm[s * posCells + flags[0]] >= 0;
        }
        return maskSatisfied(input, pos, to, gate, sc);
    }

    /**
     * The unit-semantics trigger entry (see {@link #unitRawScan}): raw —
     * the interior seeds break the memo's pure-row algebra — traced
     * RAW_SCAN like the codepoint lane's raw fallback. Same contract as
     * {@link #triggerScan}: kill-point window start or -1 = no match.
     */
    private int unitTrigger(String input, int from, int to, MatchScratch sc) {
        trace(Strategy.RAW_SCAN);
        return unitRawScan(input, from, to, from, null, sc);
    }

    /**
     * The trigger rung: the kill-point-aware unmemoized multi-state scan.
     * (The lazily determinized search-DFA memo that used to serve this
     * rung above 2 048 chars was deleted — the priced tradeoff and the
     * restoration criteria live in docs/search-dfa-memo-tradeoffs.md.)
     * Returns the kill-point window start W — every configuration alive
     * before W is dead, so the restart loop may start there — or -1 =
     * no match at all. If the memo is ever restored the trigger rung
     * re-diverges from RAW_SCAN — a two-line revert.
     */
    private int triggerScan(String input, int from, int to, MatchScratch sc) {
        trace(Strategy.RAW_SCAN);
        return rawScan(input, from, to, from, null, sc);
    }

    /**
     * Uncapped fallback: the unmemoized multi-state simulation with kill-point
     * tracking (kill = the pre-seed step set is empty). Returns W or -1.
     * {@code unitSeeds} adds the unit-semantics interior seeds (see
     * {@link #unitRawScan}).
     */
    private int rawScan(String input, int from, int to, int wIn, int[] liveIn, MatchScratch sc) {
        return rawScan(input, from, to, wIn, liveIn, sc, false);
    }

    /**
     * The unit-semantics trigger bound: {@link #rawScan} with the
     * interior-unit seeds on. The codepoint-stepped simulation re-seeds
     * only at codepoint boundaries; under unit semantics a match may also
     * start at the INTERIOR unit of a surrogate pair, consuming the low
     * surrogate as a lone BMP char and rejoining the codepoint-aligned
     * stream one unit later — so at every {@code adv == 2} step the scan
     * additionally merges {@code delta(startState, lone low unit)} into
     * the next live set. With the interior seeds included, the two
     * trigger products are sound under unit semantics exactly as under
     * codepoint semantics: no accept live anywhere means no match at all
     * ({@code -1}), and a live accept means every surviving configuration
     * started at or after {@code W} (an interior config's origin is the
     * pair's low position, which participates in the emptiness test and
     * so never lets W advance past it). This is the bound the
     * unit-semantics restart ladder was missing — the campaign
     * 2026-10-16 finding-3 residue ({@code .+zz}-style tails, multiline
     * gates) turns from n restarts x O(n) walks into one linear pass
     * plus the restarts the window admits.
     */
    private int unitRawScan(String input, int from, int to, int wIn, int[] liveIn, MatchScratch sc) {
        return rawScan(input, from, to, wIn, liveIn, sc, true);
    }

    /**
     * One state's transition step for the raw scan: OR every target the
     * state's entries admit for {@code c} into {@code next} (the wakeup
     * semantics — ALL containing entries, masked artifacts included),
     * returning whether anything fired. Wide-indexed states dispatch in
     * one lookup (disjoint ⇒ the single containing entry); the rest keep
     * the anchor search + prefix-max walk-back.
     */
    private boolean scanStep(int s, int c, String input, int pos, int to, int[] next, MatchScratch sc) {
        final int[] rg = this.ranges;
        final WideDispatch wd = this.wide;
        int ri = wd != null ? wd.rangeIndex(s, c) : WideDispatch.NONE;
        if (ri != WideDispatch.NONE) {
            if (ri < 0) {
                return false;
            }
            int mo = (stateBase[s] + ri) * 5;
            int t = rg[mo + 2];
            if (t >= 0 && (!rangeMaskGates || maskSatisfied(input, pos, to, rg[mo + 4], sc))) {
                next[t >>> 5] |= 1 << (t & 31);
                return true;
            }
            return false;
        }
        boolean fired = false;
        int base = stateBase[s];
        int count = (stateMeta[s] >>> 1) & 0xFFFF;
        int rlo = 0, rhi = count - 1, anchor = -1;
        while (rlo <= rhi) {
            int mid = (rlo + rhi) >>> 1;
            if (rg[(base + mid) * 5] <= c) {
                anchor = mid;
                rlo = mid + 1;
            } else {
                rhi = mid - 1;
            }
        }
        for (int i = anchor; i >= 0 && rhp[base + i] >= c; i--) {
            int mo = (base + i) * 5;
            if (c <= rg[mo + 1]) {
                int t = rg[mo + 2];
                if (t >= 0 && (!rangeMaskGates || maskSatisfied(input, pos, to, rg[mo + 4], sc))) {
                    next[t >>> 5] |= 1 << (t & 31);
                    fired = true;
                }
            }
        }
        return fired;
    }

    private int rawScan(String input, int from, int to, int wIn, int[] liveIn, MatchScratch sc, boolean unitSeeds) {
        final int nwords = stateWords;
        int[] live = sc.takeLive(nwords);
        int[] next = sc.takeNext(nwords);
        if (liveIn != null) {
            System.arraycopy(liveIn, 0, live, 0, nwords); // exact continuation
        } else {
            Arrays.fill(live, 0, nwords, 0);
            live[startState >>> 5] |= 1 << (startState & 31);
        }
        final int ss = startState;
        final int ssMask = 1 << (ss & 31);
        // Seed-only regime: the live set is exactly the re-seeded start
        // state — the shape of every sparse-candidate scan between kills.
        // The step is then ONE dispatch instead of the bitset iteration
        // (same products: targets ∪ reseed, kill ⇒ W advance). Single-word
        // DFAs only — wider ones re-derive the flag from `next` anyway.
        boolean seedOnly = nwords == 1 && live[0] == ssMask;
        int W = wIn;
        int[] pf = {-1}; // per-position posFlags cache (φ-gated probes)
        for (int pos = from; pos <= to; pos++) {
            pf[0] = -1;
            if (acceptLive(input, pos, to, live, pf, sc)) {
                return W;
            }
            if (pos == to) {
                break;
            }
            int c = Alphabet.decode(input, pos, to);
            int adv = Alphabet.width(c);
            Arrays.fill(next, 0, nwords, 0);
            boolean empty = true;
            if (seedOnly) {
                if (scanStep(ss, c, input, pos, to, next, sc)) {
                    empty = false;
                }
            } else {
                for (int w = 0; w < nwords; w++) {
                    int bits = live[w];
                    while (bits != 0) {
                        int bit = Integer.numberOfTrailingZeros(bits);
                        bits &= bits - 1;
                        if (scanStep((w << 5) + bit, c, input, pos, to, next, sc)) {
                            empty = false;
                        }
                    }
                }
            }
            if (unitSeeds && adv == 2) {
                // Interior-unit ORIGIN at pos+1 (a real pair), empty-match
                // case first: the start state accepting at pos+1 (nothing
                // consumed) is a match starting and ending at the low unit
                // — probed here because the scan's accept checks only run
                // at codepoint positions.
                if ((stateMeta[startState] & 1) != 0) {
                    pf[0] = -1; // the probe's position is pos+1, not pos
                    if (acceptStateLive(input, pos + 1, to, startState, pf, sc)) {
                        return W;
                    }
                }
                // Interior-unit start at pos+1 (a real pair): the low unit
                // consumed as a lone BMP char rejoins the aligned stream at
                // pos+2 — merge its start-state targets into the next set,
                // gated on required masks like every other transition.
                if (scanStep(startState, input.charAt(pos + 1), input, pos + 1, to, next, sc)) {
                    empty = false;
                }
            }
            // Always re-seed: after a kill the live set must be the pure seed
            // (match may start at pos+1), not empty — an empty live set would
            // kill every subsequent step too and mask real matches.
            next[ss >>> 5] |= ssMask;
            if (empty) {
                W = pos + adv;
            }
            if (nwords == 1) {
                seedOnly = next[0] == ssMask;
            }
            int[] tmp = live;
            live = next;
            next = tmp;
            if (adv == 2) {
                pos++;
            }
        }
        return -1;
    }

    // ===== ASM ladder hooks: strategy pieces the generated ladder calls.
    // TdfaRunner is final, so these invokevirtual sites are monomorphic and
    // inline wherever emitted. The generated ladder mirrors
    // runStringExtractFast exactly; the strategy-conformance test asserts
    // trace equality between backends. =====

    /**
     * Defensive restart walk (sim and walk disagreed on a fast-path DFA):
     * per-unit scan from {@code fromStart} with the pair-interior guard and
     * an exact extract at each position. Public: the ASM-emitted ladder
     * delegates here instead of emitting its own loop — one definition.
     * {@code sc} may be null (carrier-free engines' cold fallback).
     */
    @EmittedSurface
    public MatchHolder restartExtract(String input, int fromStart, int to, int from0, MatchScratch sc) {
        if (sc == null) {
            sc = new MatchScratch();
        }
        // Abs-begin-bound artifact: every walk from fromStart >= 1 crosses
        // an \A gate at pos > 0 and dies (see Tdfa.absBeginBound) — the
        // loop is provably fruitless. All callers pass fromStart >= 1.
        if (absBeginBound) {
            return null;
        }
        for (int s = fromStart; s <= to; s++) {
            if (scanSkipsPairs && Alphabet.pairInterior(input, s)) {
                continue;
            }
            MatchHolder h = tryStartFast(input, s, to, sc);
            if (h != null) {
                return h;
            }
        }
        return null;
    }

    /**
     * First-char candidate bitset, or null when the start state accepts.
     */
    @EmittedSurface
    public long[] startBits() {
        return startBits;
    }

    /**
     * Max input length for the candidate scan.
     */
    @EmittedSurface
    public int candScanMax() {
        return CAND_SCAN_MAX;
    }

    /**
     * Char budget for the origin sim before the trigger fallback.
     */
    @EmittedSurface
    public int originSimBudget() {
        return LSS_BUDGET_CHARS;
    }

    /**
     * Origin-sim leftmost start; {@link #LSS_BUDGET} = budget exhausted.
     * {@code sc} may be null (carrier-free engines' cold fallback).
     */
    @EmittedSurface
    public int originSimLeftmost(CharSequence input, int from, int to, int budget, MatchScratch sc) {
        return multiStateLeftmostStart(input, from, to, budget, sc != null ? sc : new MatchScratch());
    }

    /**
     * Kill-point trigger scan (see {@link #triggerScan}): window start W, or -1 = no match.
     * {@code sc} may be null (carrier-free engines' cold fallback).
     */
    @EmittedSurface
    public int triggerScanTop(String input, int from, int to, MatchScratch sc) {
        return triggerScan(input, from, to, sc != null ? sc : new MatchScratch());
    }

    /**
     * Rung 2's sim/trigger core in one hook (see {@code runStringExtractFast}):
     * the budgeted origin sim and — on budget exhaustion — the trigger raw
     * scan CONTINUING from the sim's live set, position, and kill-point
     * window instead of re-scanning from {@code from}. Before the handoff
     * the same 4 096+ budget chars were simulated twice per restart window
     * (the wide-dispatch fix's measured ~2.1× residue on wide-class scans);
     * now the pair scans once. Answers are identical to the fresh-scan
     * composition it replaces ({@link #originSimLeftmost} →
     * {@link #triggerScanTop} → {@code originSimLeftmost} over the window):
     * fastPath guarantees the sim's disjoint-target step resolves the same
     * single entry the raw scan's wakeup step ORs, its plain accept-bits
     * check is the raw scan's ungated one, and the parked window follows
     * {@link #rawScan}'s kill rule step for step — so the continuation is
     * state-identical to a fresh trigger scan at that position, and the
     * windowed re-sim that follows sees the same W. Returns the leftmost
     * match start in {@code [from, to]}, or -1 = no match (the
     * {@link #LSS_BUDGET} sentinel never escapes; it is consumed by the
     * handoff). Traces {@code RAW_SCAN} exactly when the trigger continues,
     * where the fresh-scan ladder traced it. Valid where the sim is:
     * fastPath artifacts on the codepoint lane.
     * {@code sc} may be null (carrier-free engines' cold fallback).
     */
    @EmittedSurface
    public int originSimRungTop(String input, int from, int to, int budget, MatchScratch sc) {
        sc = sc != null ? sc : new MatchScratch();
        // Caller-owned one-element slot: the runner stays field-free
        // (the finality gate) — the sim fills slot 0 with the immutable
        // bail state, only at the bail.
        final SimHandoff[] handoff = {null};
        int leftmost = multiStateLeftmostStart(input, from, to, budget, sc, handoff);
        if (leftmost != LSS_BUDGET) {
            return leftmost;
        }
        trace(Strategy.RAW_SCAN);
        int w = rawScan(input, handoff[0].pos, to, handoff[0].w, handoff[0].live, sc);
        if (w < 0) {
            return -1;
        }
        return multiStateLeftmostStart(input, w, to, sc);
    }

    /**
     * The unit-semantics trigger bound (see {@link #unitTrigger}): window
     * start W, or -1 = no match. Emitted-ladder hook — the ASM tier
     * delegates so both ladders run the ONE scan definition.
     * {@code sc} may be null (carrier-free engines' cold fallback).
     */
    @EmittedSurface
    public int unitTriggerTop(String input, int from, int to, MatchScratch sc) {
        return unitTrigger(input, from, to, sc != null ? sc : new MatchScratch());
    }

    /**
     * Boolean single-start walk (fastPath only): does a match start at from?
     */
    @EmittedSurface
    public boolean booleanMatchFrom(String input, int from, int to) {
        return matchFromFast(input, from, to);
    }

    /**
     * Multi-state simulation with per-state origin tracking; returns the
     * leftmost start position of any match in {@code [from, to]}, or -1.
     *
     * <p>Only called when {@link #fastPath} holds (disjoint ranges, no entry/
     * accept/required masks, not multiline) — otherwise the mask-free
     * transition-following would over-approximate. {@link #stopOnAcceptMask}
     * (Perl early-stop) only shortens matches, never removes them, so it is
     * safely ignored here: accept-live at p with origin o implies a match
     * starting at o exists.
     *
     * <p>{@code origin[s]} = smallest seed position from which s is live.
     * The start state is re-seeded at every position (unanchored search), so
     * its origin is always {@code from}; state bits and origins move in lockstep:
     * {@code next} is zeroed each step, so "bit already set in next" exactly
     * identifies re-reachable states (origin = min) vs first-arrival (origin = set).
     */
    private int multiStateLeftmostStart(CharSequence input, int from, int to, MatchScratch sc) {
        return multiStateLeftmostStart(input, from, to, -1, sc);
    }

    /**
     * Budgeted variant: aborts with {@link #LSS_BUDGET} after {@code budget}
     * chars without an accept (dense matches early-stop far inside; a distant
     * or absent match is better served by the trigger raw scan, so the
     * caller falls back to it instead of bitset-scanning the whole tail).
     */
    private int multiStateLeftmostStart(CharSequence input, int from, int to, int budget, MatchScratch sc) {
        return multiStateLeftmostStart(input, from, to, budget, sc, null);
    }

    /**
     * The sim→trigger handoff (see {@link #originSimRungTop} and
     * {@link #rawScan(String, int, int, int, int[], MatchScratch)}): what the
     * budgeted sim holds at its {@link #LSS_BUDGET} bail — the position its
     * live set describes (the first boundary past the budget limit; the
     * accept check there has NOT run), the kill-point window a raw scan
     * started at {@code from} would have tracked to that position, and the
     * live-set array itself. Allocated by the rung caller, written only at
     * the bail, consumed by the trigger continuation within the same
     * operation.
     */
    private static final class SimHandoff {
        final int pos;
        final int w;
        final int[] live;

        SimHandoff(int pos, int w, int[] live) {
            this.pos = pos;
            this.w = w;
            this.live = live;
        }
    }

    /**
     * Handoff-carrying twin of the budgeted variant: with {@code handoff}
     * non-null, the sim additionally tracks the raw scan's kill-point window
     * ({@code w}: advanced to {@code pos + adv} on every step where no
     * target fired, exactly {@link #rawScan}'s {@code empty} rule) and parks
     * its live set, position, and window at the budget bail, so the trigger
     * continuation starts state-identical to a fresh scan from
     * {@code from} — one pass over the budget window, not two.
     */
    private int multiStateLeftmostStart(CharSequence input, int from, int to, int budget, MatchScratch sc,
        SimHandoff[] handoff) {
        final int nwords = stateWords;
        if (nwords == 0) {
            return -1;
        }
        final int[] rg = ranges;
        final int[] at = asciiTarget;
        final WideDispatch wd = this.wide;
        final int[] ab = acceptBits;
        final int ss = startState;

        int[] live = sc.takeLive(nwords);
        int[] next = sc.takeNext(nwords);
        int[] origin = sc.takeOrigin(stateCount);
        int[] originNext = sc.takeOriginNext(stateCount);
        // Origins are DOUBLE-BUFFERED with the state sets: origin[] pairs with
        // live[], originNext[] with next[]. All arrivals in a step write to
        // originNext (bit test against next), while old-live origins in origin[]
        // stay readable for the whole step — a single buffer would corrupt a
        // state's own origin mid-step when another path's arrival (or the fresh
        // re-seed) targets a still-live state before its self-loop reads it
        // (e.g. +1/step origin drift on (\d+)\.(\d+)... over "ip=192.168.1.77").
        // Stale originNext values are never read: a bit present in next implies
        // a this-step write (first arrival sets, later arrivals min-merge).
        Arrays.fill(live, 0, nwords, 0);
        live[ss >>> 5] |= 1 << (ss & 31);
        origin[ss] = from;
        // Seed-only regime (see the transition step below): single-word DFAs
        // track "live == {ss}" in one compare per step.
        final int ssBit = 1 << (ss & 31);
        boolean seedOnly = nwords == 1;

        int best = -1;
        int killW = from; // the raw scan's kill-point window (SimHandoff twin)
        final int limit = budget < 0 ? Integer.MAX_VALUE : from + budget;
        for (int pos = from; pos <= to; pos++) {
            if (best < 0 && pos > limit) {
                if (handoff != null) {
                    handoff[0] = new SimHandoff(pos, killW, live);
                }
                return LSS_BUDGET;
            }
            // accept check with origin tracking
            for (int w = 0; w < nwords; w++) {
                int bits = live[w] & ab[w];
                while (bits != 0) {
                    int bit = Integer.numberOfTrailingZeros(bits);
                    bits &= bits - 1;
                    int s = (w << 5) + bit;
                    if (best < 0 || origin[s] < best) {
                        best = origin[s];
                    }
                }
            }
            if (best >= 0) {
                // Can any future accept beat `best`? Future accept origins are
                // either origins of currently-live states or seeds > pos. The
                // scan may stop early only once that is decided: a partial min
                // below `best` (no return is possible), or one at `from` — the
                // origin floor, nothing can be smaller. A partial min merely
                // EQUAL to `best` proves nothing: a smaller origin can sit in
                // an unscanned word, so the scan must continue.
                int minLive = Integer.MAX_VALUE;
                for (int w = 0; w < nwords && minLive >= best && minLive > from; w++) {
                    int bits = live[w];
                    while (bits != 0) {
                        int bit = Integer.numberOfTrailingZeros(bits);
                        bits &= bits - 1;
                        int s = (w << 5) + bit;
                        if (origin[s] < minLive) {
                            minLive = origin[s];
                        }
                    }
                }
                if (best <= pos && best <= minLive) {
                    return best;
                }
            }
            if (pos == to) {
                break;
            }

            int c = Alphabet.decode(input, pos, to);
            int adv = Alphabet.width(c);

            Arrays.fill(next, 0, nwords, 0); // grown carrier: zero only our prefix
            boolean fired = false; // rawScan's `empty` twin: no target ⇒ kill
            if (seedOnly) {
                // Seed-only regime (see rawScan): the live set is exactly the
                // re-seeded start state — the sparse-scan shape between
                // kills. One dispatch instead of the bitset iteration; the
                // origin carried to the target is origin[ss], exactly what
                // the general loop below would read for the lone live state.
                int ri = wd != null ? wd.rangeIndex(ss, c) : WideDispatch.NONE;
                int target;
                if (ri == WideDispatch.NONE) {
                    target = disjointTarget(ss, c);
                } else if (ri >= 0) {
                    target = rg[(stateBase[ss] + ri) * 5 + 2];
                } else {
                    target = -1;
                }
                if (target >= 0) {
                    setOrigin(next, originNext, target, origin[ss]);
                    fired = true;
                }
            } else if (at != null && c < 128) {
                for (int w = 0; w < nwords; w++) {
                    int bits = live[w];
                    while (bits != 0) {
                        int bit = Integer.numberOfTrailingZeros(bits);
                        bits &= bits - 1;
                        int s = (w << 5) + bit;
                        int target = at[s * 128 + c];
                        if (target >= 0) {
                            setOrigin(next, originNext, target, origin[s]);
                            fired = true;
                        }
                    }
                }
            } else if (wd != null && c >= 128) {
                // Wide classes past Latin-1: one index lookup per live state
                // (see WideDispatch) — the sim's per-char cost on unicode
                // text drops from a range search to a couple of loads.
                // Narrow states under the index threshold keep the search.
                for (int w = 0; w < nwords; w++) {
                    int bits = live[w];
                    while (bits != 0) {
                        int bit = Integer.numberOfTrailingZeros(bits);
                        bits &= bits - 1;
                        int s = (w << 5) + bit;
                        int ri = wd.rangeIndex(s, c);
                        int target;
                        if (ri == WideDispatch.NONE) {
                            target = disjointTarget(s, c);
                        } else if (ri >= 0) {
                            target = rg[(stateBase[s] + ri) * 5 + 2];
                        } else {
                            target = -1;
                        }
                        if (target >= 0) {
                            setOrigin(next, originNext, target, origin[s]);
                            fired = true;
                        }
                    }
                }
            } else {
                for (int w = 0; w < nwords; w++) {
                    int bits = live[w];
                    while (bits != 0) {
                        int bit = Integer.numberOfTrailingZeros(bits);
                        bits &= bits - 1;
                        int s = (w << 5) + bit;
                        // rangesDisjoint == true on the fast path — binary search
                        int target = disjointTarget(s, c);
                        if (target >= 0) {
                            setOrigin(next, originNext, target, origin[s]);
                            fired = true;
                        }
                    }
                }
            }
            setOrigin(next, originNext, ss, pos + adv); // unanchored re-seed (min-merge if already re-added)
            if (!fired) {
                killW = pos + adv; // kill: nothing alive before pos + adv (rawScan's rule)
            }
            if (nwords == 1) {
                seedOnly = next[0] == ssBit;
            }

            int[] tmp = live;
            live = next;
            next = tmp;
            int[] to2 = origin;
            origin = originNext;
            originNext = to2;
            if (adv == 2) {
                pos++;
            }
        }
        return best;
    }

    /**
     * Ultra-tight anchored match for DFAs with no masks and disjoint ranges.
     * Uses a flat precomputed target table: one array load per char.
     * Falls back to {@link #runStringAnchored} on non-ASCII input.
     */
    private boolean runStringAnchoredFast(String input) {
        final int to = input.length();
        final int[] sm = this.stateMeta;
        final int[] at = this.latinTarget;
        int state = startState;
        final int limit = this.latinLimit;
        for (int pos = 0; pos < to; pos++) {
            char c = input.charAt(pos);
            if (c >= limit) {
                return runStringAnchored(input) >= 0;
            }
            state = at[state * limit + c];
            if (state < 0) {
                return false;
            }
        }
        return (sm[state] & 1) != 0;
    }

    // ===== Fast paths: no masks, disjoint ranges, ASCII-only =====

    /**
     * Unanchored boolean search via single-pass multi-state simulation. O(n × |states|).
     */
    private boolean runStringFindFast(String input, int to, MatchScratch sc) {
        // Literal-prefix candidate scan first (see prefixScan): no hits ⇒
        // no match. Budget exhaustion falls through to the ladders below
        // (complete searches).
        if (prefixNeedle != null) {
            trace(Strategy.PREFIX);
            MatchHolder ph = prefixScan(input, 0, to, false, null);
            if (ph == SCAN_HIT_OUT) {
                return true;
            }
            if (ph == null) {
                return false;
            }
        }
        // Short inputs: first-char-set candidate scan (one bit test per char,
        // exact walk per candidate) beats the raw-scan live-set simulation.
        if (startBits != null && to <= CAND_SCAN_MAX) {
            trace(Strategy.CAND_SCAN);
            return candScan(input, 0, to, false, null) != null;
        }
        // Unit semantics: the unit raw-scan trigger (interior seeds, see
        // unitTrigger) — no match anywhere answers false in one pass; a
        // window bounds the per-unit walk floor below it.
        if (!scanSkipsPairs) {
            int w = unitTrigger(input, 0, to, sc);
            if (w < 0) {
                return false;
            }
            trace(Strategy.WALK_RESTART);
            for (int from = Math.max(1, w); from <= to; from++) {
                if (matchFromFast(input, from, to)) {
                    return true;
                }
            }
            return false;
        }
        return triggerScan(input, 0, to, sc) >= 0;
    }

    /**
     * Tight boolean walk for fastPath DFAs: does some match start exactly at
     * {@code from}? Flat range-index dispatch below {@code latinLimit},
     * disjoint binary search above; no regs, no masks (fastPath guarantees
     * all zero), no PERL stop logic — any accept is a match for boolean
     * purposes, so the first accepting state returns true. Never called when
     * the start state accepts (startBits is null then), so no empty-match
     * check is needed before the first step.
     */
    private boolean matchFromFast(String input, int from, int to) {
        final int[] sm = this.stateMeta;
        final int[] arf = this.asciiRangeFlat;
        final int[] rg = this.ranges;
        final int limit = this.latinLimit;
        int state = startState;
        int pos = from;
        while (pos < to) {
            int c = Alphabet.decode(input, pos, to);
            int adv = Alphabet.width(c);
            int ri;
            if (c < limit) {
                ri = arf[state * limit + c];
            } else if (wide != null) {
                ri = wideRangeIndex(state, c);
            } else {
                ri = Integer.MIN_VALUE;
            }
            if (ri == Integer.MIN_VALUE) {
                int base = stateBase[state], cnt = (sm[state] >>> 1) & 0xFFFF;
                int rlo = 0, rhi = cnt - 1;
                ri = -1;
                while (rlo <= rhi) {
                    int mid = (rlo + rhi) >>> 1;
                    int mo = (base + mid) * 5;
                    if (c < rg[mo]) {
                        rhi = mid - 1;
                        continue;
                    }
                    if (c > rg[mo + 1]) {
                        rlo = mid + 1;
                        continue;
                    }
                    ri = mid;
                    break;
                }
            }
            if (ri < 0) {
                return false;
            }
            int target = rg[(stateBase[state] + ri) * 5 + 2];
            if (target < 0) {
                return false;
            }
            state = target;
            pos += adv;
            if ((sm[state] & 1) != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Fast extract with register updates.
     */
    private MatchHolder runStringExtractFast(String input, int from, int to, MatchScratch sc) {
        if (literalNeedle != null) {
            trace(Strategy.LITERAL);
            int idx = RunnerTables.literalIndexOf(input, literalNeedle, from, scanSkipsPairs);
            return idx < 0 ? null : new MatchHolder(idx, idx + literalNeedle.length(), new int[0]);
        }
        // 1) Try ONE single-start walk from `from` — the common short-input case
        //    (match at/near the start) never needs the simulation at all.
        trace(Strategy.EXACT_FROM);
        MatchHolder h = tryStartFast(input, from, to, sc);
        if (h != null) {
            return h;
        }
        // 1a) Literal-prefix candidate scan (see prefixScan): the
        //     intrinsified vectorized indexOf beats the per-char ladders
        //     below on any needle-prefixed shape; no hits ⇒ no match at all
        //     (the exact walk above ruled out a start at `from`). On budget
        //     exhaustion fall through to the sim/trigger ladder, a complete
        //     search from `from`.
        if (prefixNeedle != null) {
            trace(Strategy.PREFIX);
            h = prefixScan(input, from + 1, to, true, sc);
            if (h != PREFIX_BUDGET_OUT) {
                return h; // the hit, or no hits at all — either way decided
            }
        }
        // 1b) Short inputs: first-char-set candidate scan. Coverage is exact
        //     (start state not accepting — else startBits is null — so every
        //     match consumes a first char carrying its bit); each candidate
        //     gets an exact walk, so the first hit is the true leftmost match.
        if (startBits != null && to - from <= CAND_SCAN_MAX) {
            trace(Strategy.CAND_SCAN);
            return candScan(input, from + 1, to, true, sc);
        }
        // 2) No match starting at `from`: budgeted origin-tracking sim. Dense
        //    matches early-stop inside the budget and never touch the trigger
        //    (an unconditional pre-scan would double the work on dense findAll
        //    scans). A distant/absent match exhausts the budget and hands the
        //    sim's live set + position to the trigger raw scan (one pass over
        //    the budget window, not two — see originSimRungTop), which bounds
        //    the window to [W, to] via kill points; the sim then finishes over
        //    just that window. Retrying every failed start with a full walk
        //    instead costs O(n) restarts × O(n) walk = O(n²) on dense-match
        //    regexes like [a-zA-Z]+ing.
        //    Unit semantics (CODEPOINT_BOUNDARIES unset): the sim/trigger
        //    steps codepoints, so the unit raw-scan trigger serves (interior
        //    seeds, see unitTrigger) — same window bound, one linear pass
        //    before the restart floor.
        if (!scanSkipsPairs) {
            int w = unitTrigger(input, from, to, sc);
            if (w < 0) {
                return null;
            }
            trace(Strategy.WALK_RESTART);
            return restartExtract(input, Math.max(from + 1, w), to, from, sc);
        }
        trace(Strategy.ORIGIN_SIM);
        int leftmost = originSimRungTop(input, from, to, LSS_BUDGET_CHARS, sc);
        if (leftmost < 0) {
            return null;
        }
        h = tryStartFast(input, leftmost, to, sc);
        if (h != null) {
            return h;
        }
        // 3) Defensive: the sim and the walk must agree on fast-path DFAs; if
        //    they ever don't, fall back to the plain per-start restart loop
        //    rather than return a wrong null.
        trace(Strategy.WALK_RESTART);
        return restartExtract(input, leftmost + 1, to, from, sc);
    }

    /**
     * One single-start extract walk (no restart loop); null if no match starts
     * exactly at {@code start}. Non-Latin-1 codepoints dispatch through the
     * wide index where the artifact has one (keeping the walk inline, pair
     * advance and all); otherwise they fall back to the generic exact walk
     * from the SAME start (single-start semantics — callers treat null as
     * "no match here", not "no match anywhere").
     */
    private MatchHolder tryStartFast(String input, int start, int to, MatchScratch sc) {
        final int[] sm = this.stateMeta;
        final int[] arf = this.asciiRangeFlat;
        final int[] rg = this.ranges;
        final int[] op = this.ops;
        // Leftmost-first stopOnAccept: pre-load the mask table when not in
        // longest-match mode so the inner loop can short-circuit on first
        // accepting state (matching the slow path).
        final boolean pm = !this.longestMatch;
        // Pooled regs (caller's carrier): no allocation on the (frequent)
        // failed-walk path. On success the array is cloned into the MatchHolder
        // before returning, so the pool is never handed out. NOTE: the
        // non-ASCII fallback below re-enters the generic extract path, which
        // refills the same carrier — safe: it never aliases a live caller's
        // [0, regSize) window (each taker refills before use).
        final int[] regs;
        final TagTree tree = multi ? takeTree(sc) : null;
        if (regSize == 0) {
            regs = null;
        } else {
            regs = takeRegs(regSize, sc);
            Arrays.fill(regs, 0, regSize, -1);
        }
        int state = startState;
        int lastAcceptPos = -1;
        boolean haveAccept = false;
        int posFlags = -1; // lazy: -1 means not yet computed for current pos
        int pos = start;
        for (; pos <= to; pos++) {
            int meta = sm[state];
            if ((meta & 1) != 0) {
                // The possessive-exit completion gate (see extractFrom's
                // check): a gated accept records only when the raced
                // iteration does NOT complete over the actual input.
                if ((meta & EXIT_GATE_META) != 0 && exitGateKills(input, pos, to, meta)) {
                    // fall through to the transition — the accept is
                    // suppressed, the walk continues (java's kill).
                } else {
                    final int[] fm = this.finalOpsByMask;
                    if (fm != null) {
                        if (posFlags < 0) {
                            posFlags = positionFlags(input, pos, to);
                        }
                        int cell = fm[state * posCells + posFlags];
                        // cell < 0 (position-suppressed accept): do NOT record and
                        // do NOT stop — fall through to the transition, exactly
                        // like extractFrom (a `continue` here would skip the
                        // transition and freeze the walk state while pos advanced).
                        if (cell >= 0) {
                            haveAccept = true;
                            lastAcceptPos = pos;
                            if (regs != null && cell != 0) {
                                applyOps(op, cell, regs, pos, tree);
                            }
                            if (pm && stopNow(state, posFlags)) {
                                break;
                            }
                        }
                    } else {
                        haveAccept = true;
                        lastAcceptPos = pos;
                        if (regs != null) {
                            applyFinalOps(state, regs, pos, tree);
                        }
                        if (pm) {
                            if (stopMaskUniform == null) {
                                posFlags = positionFlags(input, pos, to);
                            }
                            if (stopNow(state, posFlags)) {
                                break;
                            }
                        }
                    }
                }
            }
            if (pos == to) {
                break;
            }
            char cu = input.charAt(pos);
            int ri;
            int width = 1;
            if (cu < latinLimit) {
                ri = arf[state * latinLimit + cu];
            } else if (wide != null) {
                // Wide dispatch covers the non-Latin-1 span in place — the
                // walk keeps its registers/accept state instead of bailing
                // to extractFrom. MIN_VALUE (state not indexed) still bails.
                int cp = Alphabet.decode(input, pos, to);
                ri = wideRangeIndex(state, cp);
                if (ri != Integer.MIN_VALUE) {
                    width = cp > 0xFFFF ? 2 : 1;
                }
            } else {
                ri = Integer.MIN_VALUE;
            }
            if (ri == Integer.MIN_VALUE) {
                return extractFrom(input, start, to, sc);
            }
            if (ri < 0) {
                break;
            }
            int mo = (stateBase[state] + ri) * 5;
            int target = rg[mo + 2];
            if (target < 0) {
                break;
            }
            if (regs != null) {
                int opsOff = rg[mo + 3];
                if (opsOff != 0) {
                    applyOps(op, opsOff, regs, pos, tree);
                }
            }
            state = target;
            if (width == 2) {
                pos++;
            }
            // posFlags belongs to the OLD position — invalidate (extractFrom /
            // matchFrom / anchored / generic all reset here; skipping the
            // reset feeds stale flags to the next accept / stopNow probe).
            posFlags = -1;
        }
        if (haveAccept) {
            // Eager finals at accept-record time (see extractFrom).
            return new MatchHolder(start, lastAcceptPos, regs == null ? new int[0] : regs.clone(),
                multi ? tree.snapshot() : null);
        }
        return null;
    }

    /**
     * Anchored String match. Returns lastAcceptPos (>=0) on match, -1 on no match. No allocation.
     */
    private int runStringAnchored(String input) {
        final int[] sm = this.stateMeta;
        final int[] rg = this.ranges;
        final int[] sem = this.stateEntryMask;
        final int[] sam = this.stateAcceptMask;
        final int to = input.length();

        int state = startState;
        int lastAcceptPos = -1;

        // Entry check for start state — inline
        {
            int entryReq = sem[state];
            if (entryReq != 0 && !maskSatisfied(input, 0, to, entryReq)) {
                return -1;
            }
        }

        int posFlags = -1; // lazy: -1 means not yet computed for current pos
        for (int pos = 0; pos <= to; pos++) {
            int meta = sm[state];
            if ((meta & 1) != 0) {
                int acceptMask = sam[state];
                if (acceptMask == 0) {
                    lastAcceptPos = pos;
                } else {
                    if (posFlags < 0) {
                        posFlags = positionFlags(input, pos, to);
                    }
                    if ((posFlags & acceptMask) == acceptMask) {
                        lastAcceptPos = pos;
                    }
                }
            }
            if (pos == to) {
                break;
            }
            int c = Alphabet.decode(input, pos, to);
            int base = stateBase[state];
            int count = (meta >>> 1) & 0xFFFF;
            boolean matched = false;
            if (asciiTables) {
                // ASCII fast path: direct table lookup; wide classes keep it
                // past Latin-1 via the wide dispatch index (exact under the
                // same disjointness; MIN_VALUE → binary search below).
                int ri;
                if (c < latinLimit) {
                    ri = asciiRangeFlat[state * latinLimit + c];
                } else if (wide != null) {
                    ri = wideRangeIndex(state, c);
                } else {
                    ri = -2;
                }
                if (ri >= 0) {
                    int mo = (base + ri) * 5;
                    int target = rg[mo + 2];
                    if (target >= 0) {
                        int requiredMask = rg[mo + 4];
                        boolean maskOk = requiredMask == 0;
                        if (!maskOk) {
                            if (posFlags < 0) {
                                posFlags = positionFlags(input, pos, to);
                            }
                            maskOk = (posFlags & requiredMask) == requiredMask;
                        }
                        if (maskOk) {
                            state = target;
                            if (c > 0xFFFF) {
                                pos++;
                            }
                            int entryReq = sem[state];
                            if (entryReq == 0 || maskSatisfied(input, pos + 1, to, entryReq)) {
                                matched = true;
                            } else {
                                return lastAcceptPos == to ? lastAcceptPos : -1;
                            }
                        }
                    }
                } else if (ri == -1) {
                    break; // dead ASCII char
                } else {
                    // Non-ASCII: binary search
                    int rlo = 0, rhi = count - 1;
                    while (rlo <= rhi) {
                        int mid = (rlo + rhi) >>> 1;
                        int mo = (base + mid) * 5;
                        if (c < rg[mo]) {
                            rhi = mid - 1;
                            continue;
                        }
                        if (c > rg[mo + 1]) {
                            rlo = mid + 1;
                            continue;
                        }
                        int target = rg[mo + 2];
                        if (target < 0) {
                            break;
                        }
                        int requiredMask = rg[mo + 4];
                        if (requiredMask != 0) {
                            if (posFlags < 0) {
                                posFlags = positionFlags(input, pos, to);
                            }
                            if ((posFlags & requiredMask) != requiredMask) {
                                break;
                            }
                        }
                        state = target;
                        if (c > 0xFFFF) {
                            pos++;
                        }
                        int entryReq = sem[state];
                        if (entryReq != 0) {
                            if (!maskSatisfied(input, pos + 1, to, entryReq)) {
                                return lastAcceptPos == to ? lastAcceptPos : -1;
                            }
                        }
                        matched = true;
                        break;
                    }
                }
            } else {
                // Non-disjoint state: binary search + prefix-max walk. Ownership
                // protocol (same as extractFrom / runStringMatchFrom /
                // runGeneric): the MOST SPECIFIC satisfied mask wins (popcount of
                // requiredMask), ties to the lowest index; a dead marker of the
                // OWNING entry kills the walk — no fallthrough to lower-specificity
                // entries, whose contexts are not alive here. A pure
                // lowest-index + transparent-dead rule would let matches()
                // return true where match()/find() find nothing on
                // overlapping-mask-context patterns.
                int rlo = 0, rhi = count - 1, anchor = -1;
                while (rlo <= rhi) {
                    int mid = (rlo + rhi) >>> 1;
                    if (rg[(base + mid) * 5] <= c) {
                        anchor = mid;
                        rlo = mid + 1;
                    } else {
                        rhi = mid - 1;
                    }
                }
                int chosen = -1, chosenTarget = 0;
                int best = -1, bestSpec = -1;
                for (int i = anchor; i >= 0 && rhp[base + i] >= c; i--) {
                    int o = (base + i) * 5;
                    if (c <= rg[o + 1]) {
                        int requiredMask = rg[o + 4];
                        if (requiredMask != 0) {
                            if (posFlags < 0) {
                                posFlags = positionFlags(input, pos, to);
                            }
                            if ((posFlags & requiredMask) != requiredMask) {
                                continue;
                            }
                        }
                        int spec = Integer.bitCount(requiredMask);
                        if (spec >= bestSpec) {
                            best = i;
                            bestSpec = spec;
                        } // >= : lower index wins ties
                    }
                }
                if (best >= 0) {
                    int o = (base + best) * 5;
                    int target = rg[o + 2];
                    if (target >= 0) {
                        chosen = o;
                        chosenTarget = target;
                    }
                    // target < 0: dead marker of the owning context — leave
                    // chosen < 0; the walk ends (matched=false) and the final
                    // lastAcceptPos check decides, exactly like extractFrom's
                    // loop break.
                }
                if (chosen >= 0) {
                    state = chosenTarget;
                    if (c > 0xFFFF) {
                        pos++;
                    }
                    int entryReq = sem[state];
                    if (entryReq != 0) {
                        if (!maskSatisfied(input, pos + 1, to, entryReq)) {
                            return lastAcceptPos == to ? lastAcceptPos : -1;
                        }
                    }
                    matched = true;
                }
            }
            if (!matched) {
                break;
            }
            posFlags = -1;
        }
        return lastAcceptPos == to ? lastAcceptPos : -1;
    }

    /**
     * String match from position, returns lastAcceptPos or -1. No allocation.
     */
    private int runStringMatchFrom(String input, int from, int to) {
        final int[] sm = this.stateMeta;
        final int[] rg = this.ranges;
        final int[] sem = this.stateEntryMask;
        final int[] sam = this.stateAcceptMask;
        final int[] arf = this.asciiRangeFlat; // non-null iff rangesDisjoint
        final int limit = this.latinLimit;
        int state = startState;
        int lastAcceptPos = -1;
        boolean haveAccept = false;
        int pos = from;

        // Entry check for start state — inline
        {
            int entryReq = sem[state];
            if (entryReq != 0 && !maskSatisfied(input, pos, to, entryReq)) {
                return -1;
            }
        }

        int posFlags = -1;
        for (;; pos++) {
            int meta = sm[state];
            if ((meta & 1) != 0) {
                // The possessive-exit completion gate (see extractFrom's
                // check): a gated accept records only when the raced
                // iteration does NOT complete over the actual input —
                // no `continue` here (it would skip the transition and
                // freeze the walk state); the suppressed accept simply
                // falls through to the step below.
                boolean gateKilled = (meta & EXIT_GATE_META) != 0 && exitGateKills(input, pos, to, meta);
                int acceptMask = sam[state];
                if (acceptMask == 0) {
                    if (!gateKilled) {
                        haveAccept = true;
                        lastAcceptPos = pos;
                    }
                    if (!longestMatch) {
                        if (posFlags < 0 && stopMaskUniform == null) {
                            posFlags = positionFlags(input, pos, to);
                        }
                        if (stopNow(state, posFlags)) {
                            break;
                        }
                    }
                } else {
                    if (posFlags < 0) {
                        posFlags = positionFlags(input, pos, to);
                    }
                    if ((posFlags & acceptMask) == acceptMask && !gateKilled) {
                        haveAccept = true;
                        lastAcceptPos = pos;
                        if (!longestMatch && stopNow(state, posFlags)) {
                            break;
                        }
                    }
                }
            }
            if (pos >= to) {
                break;
            }
            int c = Alphabet.decode(input, pos, to);
            int base = stateBase[state];
            int count = (meta >>> 1) & 0xFFFF;
            boolean matched = false;
            int riFlat;
            if (arf != null && c < limit) {
                riFlat = arf[state * limit + c];
            } else if (wide != null) {
                // Wide dispatch (exact under disjointness — see WideDispatch);
                // MIN_VALUE = state not indexed → the binary search below.
                riFlat = wideRangeIndex(state, c);
            } else {
                riFlat = Integer.MIN_VALUE;
            }
            if (riFlat != Integer.MIN_VALUE) {
                // disjoint flat lookup: exact (priority moot, single entry)
                if (riFlat >= 0) {
                    int mo = (base + riFlat) * 5;
                    int target = rg[mo + 2];
                    if (target < 0) {
                        return haveAccept ? lastAcceptPos : -1;
                    }
                    int requiredMask = rg[mo + 4];
                    if (requiredMask != 0) {
                        if (posFlags < 0) {
                            posFlags = positionFlags(input, pos, to);
                        }
                        if ((posFlags & requiredMask) != requiredMask) {
                            return haveAccept ? lastAcceptPos : -1;
                        }
                    }
                    state = target;
                    if (c > 0xFFFF) {
                        pos++;
                    }
                    int entryReq = sem[state];
                    if (entryReq != 0 && !maskSatisfied(input, pos + 1, to, entryReq)) {
                        return haveAccept ? lastAcceptPos : -1;
                    }
                    matched = true;
                }
            } else if (rangesDisjoint) {
                int rlo = 0, rhi = count - 1;
                while (rlo <= rhi) {
                    int mid = (rlo + rhi) >>> 1;
                    int mo = (base + mid) * 5;
                    if (c < rg[mo]) {
                        rhi = mid - 1;
                        continue;
                    }
                    if (c > rg[mo + 1]) {
                        rlo = mid + 1;
                        continue;
                    }
                    int target = rg[mo + 2];
                    if (target < 0) {
                        return haveAccept ? lastAcceptPos : -1;
                    }
                    int requiredMask = rg[mo + 4];
                    if (requiredMask != 0) {
                        if (posFlags < 0) {
                            posFlags = positionFlags(input, pos, to);
                        }
                        if ((posFlags & requiredMask) != requiredMask) {
                            return haveAccept ? lastAcceptPos : -1;
                        }
                    }
                    state = target;
                    if (c > 0xFFFF) {
                        pos++;
                    }
                    int entryReq = sem[state];
                    if (entryReq != 0 && !maskSatisfied(input, pos + 1, to, entryReq)) {
                        return haveAccept ? lastAcceptPos : -1;
                    }
                    matched = true;
                    break;
                }
            } else {
                // Non-disjoint state: binary search + prefix-max walk.
                int rlo = 0, rhi = count - 1, anchor = -1;
                while (rlo <= rhi) {
                    int mid = (rlo + rhi) >>> 1;
                    if (rg[(base + mid) * 5] <= c) {
                        anchor = mid;
                        rlo = mid + 1;
                    } else {
                        rhi = mid - 1;
                    }
                }
                int chosen = -1, chosenTarget = 0;
                // Most-specific satisfied mask owns the step (popcount, ties
                // to lowest index) — see extractFrom for the protocol; no
                // fallthrough past a dead owning context, no shadowing of
                // specific entries by broad mask-0 ranges either.
                int bestSpec = -1;
                for (int i = anchor; i >= 0 && rhp[base + i] >= c; i--) {
                    int o = (base + i) * 5;
                    if (c <= rg[o + 1]) {
                        int requiredMask = rg[o + 4];
                        if (requiredMask != 0) {
                            if (posFlags < 0) {
                                posFlags = positionFlags(input, pos, to);
                            }
                            if ((posFlags & requiredMask) != requiredMask) {
                                continue;
                            }
                        }
                        int spec = Integer.bitCount(requiredMask);
                        if (spec >= bestSpec) {
                            chosen = o;
                            chosenTarget = rg[o + 2];
                            bestSpec = spec;
                        }
                    }
                }
                if (chosen < 0 || chosenTarget < 0) {
                    return haveAccept ? lastAcceptPos : -1; // owning context dead: no fallthrough
                }
                {
                    state = chosenTarget;
                    if (c > 0xFFFF) {
                        pos++;
                    }
                    int entryReq = sem[state];
                    if (entryReq != 0 && !maskSatisfied(input, pos + 1, to, entryReq)) {
                        return haveAccept ? lastAcceptPos : -1;
                    }
                    matched = true;
                }
            }
            if (!matched) {
                break;
            }
            posFlags = -1;
        }
        return haveAccept ? lastAcceptPos : -1;
    }

    private MatchHolder runGeneric(CharSequence input, int from, int to, boolean anchored, MatchScratch sc) {
        return runGeneric(input, from, to, anchored, anchored, sc, 0, to, 0, to, gBase(sc), gbOrig(sc));
    }

    /** The effective {@code \G} base of an operation from its carrier —
     *  {@code Integer.MIN_VALUE} when there is none (no position equals
     *  it, so every {@code \G} gate reads false; artifacts that consult
     *  the bit never run carrier-less through the matcher, and the cold
     *  probe entries pass what they know). */
    private static int gBase(MatchScratch sc) {
        return sc == null ? Integer.MIN_VALUE : sc.prevMatchEnd;
    }

    /** The \b{g} scan origin (java's matcher.last, 0-clamped). */
    private static int gbOrig(MatchScratch sc) {
        return sc == null ? 0 : sc.gbOrigin;
    }

    /**
     * The {@code \b{g}} predicate — java's GraphemeBound, live-probed and
     * source-pinned: TRUE at the node's start index ({@code gbFrom}, java's
     * startIndex case) and at/after its end index ({@code gbTo}); between
     * them, FALSE across a surrogate pair and wherever the position lies
     * strictly before the next cluster boundary scanned FORWARD from the
     * previous match's end ({@code gbO} — java's matcher.last) up to that
     * same end index. The position {@code gbO} itself reads FALSE when it
     * is not the start index — java's own quirk (nextBoundary(last) >
     * last), battery-pinned.
     *
     * <p>The pair is NOT the anchor bases: java's node takes it from
     * {@code transparentBounds} — the region edges under opaque bounds, the
     * text edges under transparent — where {@code Begin}/{@code End} follow
     * {@code anchoringBounds}. The two disagree in exactly two combos, as
     * mirror images ({@code \b{g}} on {@code e\u0301xy} with
     * {@code region(1,4)}: anchoring off and opaque holds at 1, anchoring
     * on and transparent holds at 2). Whether java's choice of flag is
     * intended is an open question under JDK-8394894; parity mirrors it
     * either way.
     */
    /**
     * E5 (docs/grapheme-scan-ladder.md): {@link #graphBoundaryHolds} with
     * the origin scan PRECOMPOSED — the first boundary after the carrier's
     * origin, computed once per op (the origin is op-constant) and cached
     * in {@code sc.gbFirstB}. The live predicate's scan term
     * {@code nextGraphemeBoundary(s, gbO, gbTo) <= pos} equals
     * {@code min(b1, gbTo) <= pos} (the scan returns the first boundary
     * after the origin, capped at its limit — both caps agree at the
     * early-out and at a cluster spanning the limit), so the ladder's mask
     * machinery answers the {@code \b{g}} bit in O(1) per gated step
     * instead of walking a cluster. Null {@code sc} (the sc-less lanes,
     * which graph artifacts never reach) reads FALSE — pass the carrier.
     */
    private boolean graphBoundaryHoldsFast(CharSequence s, int pos, int gbFrom, int gbTo, MatchScratch sc) {
        if (pos == gbFrom) {
            return true;
        }
        if (pos >= gbTo) {
            return true;
        }
        if (pos > 0 && Character.isHighSurrogate(s.charAt(pos - 1)) && Character.isLowSurrogate(s.charAt(pos))) {
            return false;
        }
        if (sc == null) {
            return nextGraphemeBoundary(s, 0, gbTo) <= pos; // sc-less lane: the reset origin
        }
        int b1 = sc.gbFirstB;
        if (b1 < 0) {
            b1 = sc.gbFirstB = nextGraphemeBoundary(s, sc.gbOrigin, s.length());
        }
        return Math.min(b1, gbTo) <= pos;
    }

    private boolean graphBoundaryHolds(CharSequence s, int pos, int gbFrom, int gbTo, int gbO) {
        if (pos == gbFrom) {
            return true;
        }
        if (pos >= gbTo) {
            return true;
        }
        if (pos > 0 && Character.isHighSurrogate(s.charAt(pos - 1)) && Character.isLowSurrogate(s.charAt(pos))) {
            return false;
        }
        return nextGraphemeBoundary(s, gbO, gbTo) <= pos;
    }

    private static int gbClass(GraphemeTables g, int cp) {
        if (g == null) {
            return GB_OTHER;
        }
        // The gcb class only — one int cannot carry a second role. The InCB
        // roles (linker, consonant, bracket extend) are read from the tables
        // where the GB9c run state is kept: every InCB linker is also
        // gcb.Extend, and InCB=Extend never reaches outside gcb.Extend ∪ ZWJ.
        if (GraphemeTables.in(g.extend, cp)) {
            return GB_EXTEND;
        }
        if (GraphemeTables.in(g.linkingConsonant, cp)) {
            return GB_LC;
        }
        if (cp == '\r') {
            return GB_CR;
        }
        if (cp == '\n') {
            return GB_LF;
        }
        if (GraphemeTables.in(g.control, cp)) {
            return GB_CONTROL;
        }
        if (GraphemeTables.in(g.zwj, cp)) {
            return GB_ZWJ;
        }
        if (GraphemeTables.in(g.spacingMark, cp)) {
            return GB_SPACING;
        }
        if (GraphemeTables.in(g.l, cp)) {
            return GB_L;
        }
        if (GraphemeTables.in(g.v, cp)) {
            return GB_V;
        }
        if (GraphemeTables.in(g.lv, cp)) {
            return GB_LV;
        }
        if (GraphemeTables.in(g.lvt, cp)) {
            return GB_LVT;
        }
        if (GraphemeTables.in(g.t, cp)) {
            return GB_T;
        }
        if (GraphemeTables.in(g.ri, cp)) {
            return GB_RI;
        }
        if (GraphemeTables.in(g.prepend, cp)) {
            return GB_PREPEND;
        }
        if (GraphemeTables.in(g.extPict, cp)) {
            return GB_EXTPICT;
        }
        return GB_OTHER;
    }

    /**
     * The first grapheme-cluster boundary strictly after {@code from}
     * (java's Grapheme.nextBoundary shape): the forward GB automaton —
     * GB3/4/5 (controls), GB6-8 (Hangul), GB9/9a/9b (joiners), GB9c
     * (linking), GB11 (emoji ZWJ), GB12/13 (RI parity), GB999. The scan
     * starts with fresh rule state at {@code from} (mid-cluster origins
     * degrade exactly like java's own nextBoundary contract).
     */
    private int nextGraphemeBoundary(CharSequence s, int from, int to) {
        if (from >= to) {
            return to;
        }
        int i = from;
        int prev = GB_OTHER;
        boolean first = true;
        int riParity = 0; // consecutive RIs before the current position, mod 2
        int gb11 = 0; // 0 none; 1 pict-run (+extends); 2 zwj after pict-run
        int gb9c = 0; // 0 none; 1 consonant run (no linker yet); 2 linker seen
        GraphemeTables g = tdfa.graphemeTables();
        while (i < to) {
            char c0 = s.charAt(i);
            // The pair decode is bounded by the INPUT's length, not the
            // scan limit: a high surrogate at to-1 pairs with the low one
            // outside — exactly java's Grapheme.nextBoundary (its
            // unbounded codePointAt), which XGrapheme's cut rule and the
            // \b{g} boundary both ride. The limit still bounds the LOOP:
            // the last code point at to-1 is read whole, its cluster runs
            // past the limit, and the returned boundary can exceed it.
            int cp = Character.isHighSurrogate(c0) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))
                ? Character.toCodePoint(c0, s.charAt(i + 1)) : c0;
            int w = cp > 0xFFFF ? 2 : 1;
            int cls = gbClass(g, cp);
            boolean boundary;
            if (first) {
                boundary = false;
                first = false;
            } else {
                boundary = gbBoundaryBetween(prev, cls, riParity, gb11, gb9c);
            }
            if (boundary) {
                return i;
            }
            // state update
            riParity = cls == GB_RI ? (riParity + 1) & 1 : 0;
            switch (cls) {
                case GB_EXTPICT :
                    gb11 = 1;
                    break;
                case GB_EXTEND :
                    break; // keeps gb11 (Extend* of a pict run)
                case GB_ZWJ :
                    gb11 = gb11 == 1 ? 2 : 0;
                    break;
                default :
                    gb11 = 0;
            }
            gb9c = gb9cState(g, cp, gb9c);
            prev = cls;
            i += w;
        }
        return to;
    }

    /**
     * The GB9c run state after {@code cp}: 0 none, 1 a consonant with no
     * linker yet, 2 a linker seen since the consonant. Keyed on the InCB
     * properties the rule names — {@code Consonant (Extend | Linker)* Linker
     * (Extend | Linker)* × Consonant} — never on the gcb class: a consonant
     * restarts the run, a linker arms it, an InCB extend (ZWJ included)
     * keeps it, and anything else ends it — a {@code gcb=Extend} mark
     * outside InCB (ZWNJ) included. Without tables there is no conjunct
     * rule.
     */
    private static int gb9cState(GraphemeTables g, int cp, int state) {
        if (g == null) {
            return 0;
        }
        if (GraphemeTables.in(g.linkingConsonant, cp)) {
            return 1;
        }
        if (state == 0) {
            return 0;
        }
        if (GraphemeTables.in(g.linker, cp)) {
            return 2;
        }
        return GraphemeTables.in(g.incbExtend, cp) ? state : 0;
    }

    /** The GB rules between the previous class and the current one, with
     *  the accumulated context (RI parity, GB11/GB9c run states). */
    private static boolean gbBoundaryBetween(int prev, int cls, int riParity, int gb11, int gb9c) {
        if (prev == GB_CR && cls == GB_LF) {
            return false; // GB3 — TR29 rule ORDER: CR × LF outranks GB4/GB5
        }
        if (cls == GB_CR || cls == GB_LF || cls == GB_CONTROL) {
            return true; // GB5
        }
        if (prev == GB_CR || prev == GB_LF || prev == GB_CONTROL) {
            return true; // GB4
        }
        // GB6-8 Hangul
        if (prev == GB_L && (cls == GB_L || cls == GB_V || cls == GB_LV || cls == GB_LVT)) {
            return false;
        }
        if ((prev == GB_LV || prev == GB_V) && (cls == GB_V || cls == GB_T)) {
            return false;
        }
        if ((prev == GB_LVT || prev == GB_T) && cls == GB_T) {
            return false;
        }
        if (cls == GB_EXTEND || cls == GB_ZWJ) {
            return false; // GB9
        }
        if (cls == GB_SPACING) {
            return false; // GB9a
        }
        if (prev == GB_PREPEND) {
            return false; // GB9b
        }
        if (prev == GB_ZWJ && cls == GB_EXTPICT && gb11 == 2) {
            return false; // GB11
        }
        if (cls == GB_LC && gb9c == 2) {
            return false; // GB9c
        }
        if (prev == GB_RI && cls == GB_RI && riParity == 1) {
            return false; // GB12/13
        }
        return true; // GB999
    }

    /**
     * The region-generalized walk (see {@link #matchRegion}): the four
     * extra bases are the java.util.regex bounds-family projections —
     * {@code bBase}/{@code eBase} the anchor bases (anchoring bounds: the
     * region edges; non-anchoring: the true text edges), {@code wFrom}/
     * {@code wTo} the word-predicate read window (opaque bounds: the
     * region; transparent: the whole input). The identity region
     * {@code (0, to, 0, to)} is exactly the plain walk — every legacy
     * caller routes through it that way. {@code anchored} is the START
     * discipline (one attempt at {@code from}, no restart scan);
     * {@code whole} the TAIL discipline (the accept must land at
     * {@code to}; the stop-table never fires early). Three stable
     * shapes: a scan {@code (f, f)}, a lookingAt PREFIX {@code (t, f)}
     * — one attempt, stop-table leftmost-first, accept anywhere in
     * {@code [from, to]} — and a whole match {@code (t, t)}.
     */
    private MatchHolder runGeneric(CharSequence input, int from, int to, boolean anchored, boolean whole,
        MatchScratch sc, int bBase, int eBase, int wFrom, int wTo, int gBase, int gbO) {
        // Carrier-regs reuse across restarts (the wholeWalk idiom): failed
        // restarts pay only the -1 refill, not a fresh allocation per start;
        // successful escapes clone into the MatchHolder, so reuse is safe.
        int startSearch = from;
        while (true) {
            final int[] regs;
            final TagTree tree = multi ? takeTree(sc) : null;
            if (regSize == 0) {
                regs = null;
            } else {
                regs = takeRegs(regSize, sc);
                Arrays.fill(regs, 0, regSize, -1);
            }
            int state = startState;
            int lastAcceptPos = -1;
            boolean haveAccept = false;
            int pos = startSearch;

            // Entry check for start state — inline
            {
                int entryReq = stateEntryMask[state];
                if (entryReq != 0
                    && !maskSatisfiedRgn(input, pos, to, entryReq, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                    if (anchored) {
                        return null;
                    }
                    if (absBeginBound) {
                        return null;
                    }
                    startSearch++;
                    if (scanSkipsPairs && Alphabet.pairInterior(input, startSearch)) {
                        startSearch++;
                    }
                    if (startSearch > to) {
                        return null;
                    }
                    continue;
                }
            }

            int posFlags = -1;
            // E7's boundary state: the last CONFIRMED cluster boundary at or
            // before the current position (the walk start before the first
            // confirm — java's nextBoundary's own fresh-state contract). Each
            // accept check re-scans forward from it with the limit pos+2, so
            // a pair the region cuts at pos decodes as its full code point —
            // the boundary at pos is then evaluated with the cut code
            // point's true class, never a limit-truncated lone half.
            int gbPrev = startSearch;
            for (;; pos++) {
                int meta = stateMeta[state];
                if ((meta & 1) != 0) {
                    // E7 (docs/cluster-cut-by-region-end.md): an accept through
                    // a \X cluster's EXIT is real only when the atom's exit
                    // position is a grapheme-cluster boundary — java's
                    // XGrapheme computes the cluster on the full text
                    // (pairing a cut high half with the low one outside) and
                    // fails the whole atom when its boundary lands past the
                    // region end, so a truncated cluster never matches. The
                    // boundary sequence from the walk's start is that scan's
                    // faithful position-local form. A cut inside the cluster,
                    // a cut AT the accept, or an accept before a GB11
                    // continuation — all are "not a boundary" and reject.
                    // BOTH marks are required: bit 17 alone also fires on
                    // DOWNSTREAM accepts (the fork's exit bit rides the
                    // continuation), and checking those validates the
                    // pattern's END instead of the atom's exit — \X.'s
                    // [1,3) on a Devanagari conjunct (the dot legitimately
                    // consumes into the next cluster) was rejected as
                    // mid-cluster where java matches it. Bit 18 (the state
                    // is the atom's own tail, the give-back kernel) pins the
                    // check to the exit itself; non-\X accepts carry no mark
                    // and are untouched.
                    boolean cutRejected = false;
                    if ((meta & CUT_REJECT_META) != 0 && (meta & CUT_CONSUMED_META) != 0 && pos < to) {
                        // The scan limit lets the code point AT pos decode
                        // whole (a cut pair there reads both halves, java's
                        // unbounded pairing); clamped to the input length —
                        // pos+2 only matters at a cut, which by definition
                        // ends inside the input.
                        int scanLimit = Math.min(pos + 2, input.length());
                        int b = nextGraphemeBoundary(input, gbPrev, scanLimit);
                        while (b < pos) {
                            gbPrev = b;
                            b = nextGraphemeBoundary(input, b, scanLimit);
                        }
                        cutRejected = b != pos;
                        if (!cutRejected) {
                            gbPrev = pos;
                        }
                    }
                    final int[] fm = this.finalOpsByMask;
                    // The possessive-exit completion gate (the region walk's
                    // twin of extractFrom's check): the accept rode a
                    // possessive fork's pure exit while its body is live —
                    // suppress the recording when the compiled lookahead
                    // says the pending iteration completes over the actual
                    // region input (java's kill timing, the one fact the
                    // flat artifact cannot know at record time).
                    boolean gateKilled =
                        (meta & EXIT_GATE_META) != 0 && !cutRejected && exitGateKills(input, pos, to, meta);
                    if (fm != null) {
                        if (posFlags < 0) {
                            posFlags = positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                        }
                        int cell = fm[state * posCells + posFlags];
                        if (cell >= 0 && !cutRejected && !gateKilled) {
                            lastAcceptPos = pos;
                            haveAccept = true;
                            if (regs != null && cell != 0) {
                                applyOps(ops, cell, regs, pos, tree);
                            }
                            if (!whole && !longestMatch && stopNow(state, posFlags)) {
                                break;
                            }
                        }
                    } else {
                        int acceptMask = stateAcceptMask[state];
                        if (acceptMask == 0) {
                            if (!cutRejected && !gateKilled) {
                                lastAcceptPos = pos;
                                haveAccept = true;
                                if (regs != null) {
                                    applyFinalOps(state, regs, pos, tree);
                                }
                            }
                            if (!whole && !longestMatch) {
                                if (posFlags < 0) {
                                    posFlags = positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                                }
                                if (stopNow(state, posFlags)) {
                                    break;
                                }
                            }
                        } else {
                            if (posFlags < 0) {
                                posFlags = positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                            }
                            if ((posFlags & acceptMask) == acceptMask && !cutRejected && !gateKilled) {
                                lastAcceptPos = pos;
                                haveAccept = true;
                                if (regs != null) {
                                    applyFinalOps(state, regs, pos, tree);
                                }
                                if (!whole && !longestMatch && stopNow(state, posFlags)) {
                                    break;
                                }
                            }
                        }
                    }
                }
                if (pos >= to) {
                    break;
                }
                int c = Alphabet.decode(input, pos, to);
                if (c <= 0xFFFF && Alphabet.cutPairAt(input, pos, to)) {
                    break; // a pair cut by the region end: java's node needs both units — dead
                }
                // The whole discipline dispatches on the UNCUT whole
                // relation of a state that has one (the partial-whole side
                // table — see wholeWalk). A dead marker is the leftmost-first
                // cut: the lower-priority alternative cannot win once the
                // higher one accepted at this position. find() and lookingAt()
                // honor it; matches() must backtrack through it when that
                // accept cannot end at `to` (|a over "aa" with region(0,1):
                // java's  accepts at 0, the end check fails, a matches).
                final int[] table;
                final int[] tableRhp;
                int base;
                int count;
                boolean wholeState = whole && wholeRanges != null && wholeBase[state] >= 0;
                if (wholeState) {
                    table = wholeRanges;
                    tableRhp = wholeRhp;
                    base = wholeBase[state];
                    count = wholeCount[state];
                } else {
                    table = ranges;
                    tableRhp = rhp;
                    base = stateBase[state];
                    count = (meta >>> 1) & 0xFFFF;
                }
                int chosen = -1, chosenTarget = 0;
                // The flat/wide tables index the pruned layout only.
                int riW = wholeState || wide == null ? Integer.MIN_VALUE : wideRangeIndex(state, c);
                if (riW != Integer.MIN_VALUE) {
                    // Wide dispatch (see WideDispatch): the one containing
                    // entry, exact under disjointness. A dead marker or an
                    // unsatisfied required mask ends the walk — no other
                    // entry contains c, so there is nothing to fall to.
                    if (riW >= 0) {
                        int o = (base + riW) * 5;
                        chosen = o;
                        chosenTarget = table[o + 2];
                        int requiredMask = table[o + 4];
                        if (requiredMask != 0) {
                            if (posFlags < 0) {
                                posFlags = positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                            }
                            if ((posFlags & requiredMask) != requiredMask) {
                                chosen = -1;
                            }
                        }
                    }
                } else {
                    // Binary search + prefix-max walk (CharSequence variant).
                    int rlo = 0, rhi = count - 1, anchor = -1;
                    while (rlo <= rhi) {
                        int mid = (rlo + rhi) >>> 1;
                        if (table[(base + mid) * 5] <= c) {
                            anchor = mid;
                            rlo = mid + 1;
                        } else {
                            rhi = mid - 1;
                        }
                    }
                    // Most-specific satisfied mask owns the step (popcount, ties
                    // to lowest index) — see extractFrom for the protocol.
                    int bestSpec = -1;
                    for (int i = anchor; i >= 0 && tableRhp[base + i] >= c; i--) {
                        int o = (base + i) * 5;
                        if (c <= table[o + 1]) {
                            int requiredMask = table[o + 4];
                            if (requiredMask != 0) {
                                if (posFlags < 0) {
                                    posFlags = positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                                }
                                if ((posFlags & requiredMask) != requiredMask) {
                                    continue;
                                }
                            }
                            int spec = Integer.bitCount(requiredMask);
                            if (spec >= bestSpec) {
                                chosen = o;
                                chosenTarget = table[o + 2];
                                bestSpec = spec;
                            }
                        }
                    }
                }
                if (chosen < 0 || chosenTarget < 0) {
                    break;
                }
                // Mask before ops — see extractFrom.
                int width = c > 0xFFFF ? 2 : 1;
                int entryReqNext = stateEntryMask[chosenTarget];
                if (entryReqNext != 0
                    && !maskSatisfiedRgn(input, pos + width, to, entryReqNext, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                    break;
                }
                if (regs != null) {
                    int opsOff = table[chosen + 3];
                    if (opsOff != 0) {
                        applyOps(ops, opsOff, regs, pos, tree);
                    }
                }
                state = chosenTarget;
                if (width == 2) {
                    pos++;
                }
                posFlags = -1;
            }
            if (haveAccept) {
                if (whole && lastAcceptPos != to) {
                    return null;
                }
                // Eager finals at accept-record time (see extractFrom).
                return new MatchHolder(startSearch, lastAcceptPos, regs == null ? new int[0] : regs.clone(),
                    multi ? tree.snapshot() : null);
            }
            if (anchored) {
                return null;
            }
            if (absBeginBound) {
                return null;
            }
            startSearch++;
            if (scanSkipsPairs && Alphabet.pairInterior(input, startSearch)) {
                startSearch++;
            }
            if (startSearch > to) {
                return null;
            }
        }
    }

    /**
     * Apply an accepting state's φ final ops into {@code regs} at the moment
     * the accept is recorded (BT22's match-declaration semantics). φ reads the
     * accept config's WORKING registers, which hold the correct values only at
     * accept time — any transition taken afterwards may clobber them. Later
     * accepts overwrite earlier ones (last write wins), so the register file at
     * walk end already carries the last accept's finals. Both tiers apply φ
     * eagerly — a lazy ψ replay at walk end would be unsound; with eager
     * application {@code pos == lastAcceptPos} always holds and φ is the
     * correct choice.
     */
    private void applyFinalOps(int state, int[] regs, int pos, TagTree tree) {
        int foff = stateFinalOpsOff[state];
        if (foff != 0) {
            applyOps(ops, foff, regs, pos, tree);
        }
    }

    /**
     * Determine whether to break the match loop on accept, based on the
     * position-aware per-(state, posFlags) cell of {@link Tdfa#stopOnAcceptMask}:
     * - {@link Tdfa#NEVER_STOP}: don't stop (sym-bearing config outranks accept
     * under this posFlags, or accept unreachable).
     * - 0: stop (accept is the highest-priority live outcome under this posFlags).
     * The {@code posFlags} argument is unused beyond the array index computed
     * by the caller; kept for signature parity.
     */
    private boolean stopNow(int state, int posFlags) {
        byte[] u = stopMaskUniform;
        if (u != null) {
            return u[state] == 0;
        }
        return stopOnAcceptMask[state * posCells + posFlags] != Tdfa.NEVER_STOP;
    }

    /**
     * Mask-directed subset test: {@code (positionFlags(s, pos, len) & mask)
     * == mask} evaluated bit-by-bit, cheapest bits first, WITHOUT
     * materialising the bits the mask never reads (the campaign 2026-10-16
     * finding-3 per-step cost: an {@code \A}-gated ladder step pays one
     * comparison here instead of the full line/word predicate battery).
     * Used at the single-shot consult sites — the start-state entry check
     * (once per walk) and the post-transition entry check (once per step,
     * for the position AFTER the consumed char, which no other probe of
     * the step reads) — while the candidate loops and accept/stop probes,
     * which may consult the same position's bits repeatedly within one
     * step, keep the one-shot cached {@link #positionFlags} computation
     * (a per-candidate mask-directed call recomputes the word pair per
     * candidate and measured 40% slower on the \b-heavy campaign seed).
     * Each bit's formula is the exact twin of the one in {@code
     * positionFlags}; the word pair is computed once when either boundary
     * bit is requested. A mask containing both {@code WORD_BOUNDARY} and
     * {@code NO_WORD_BOUNDARY} is unsatisfiable by construction — the
     * computed flags are exclusive, so the subset test can never hold.
     */
    private boolean maskSatisfied(String s, int pos, int len, int mask) {
        return maskSatisfied(s, pos, len, mask, null);
    }

    /** E5: the ladder's form — the graph bit via the precomposed consult. */
    private boolean maskSatisfied(String s, int pos, int len, int mask, MatchScratch sc) {
        if ((mask & Tnfa.GRAPH_BOUNDARY) != 0 && !graphBoundaryHoldsFast(s, pos, 0, len, sc)) {
            return false;
        }
        if ((mask & Tnfa.ABS_BEGIN) != 0 && pos != 0) {
            return false;
        }
        if ((mask & Tnfa.ABS_END) != 0 && pos != len) {
            return false;
        }
        if ((mask & Tnfa.BEGIN_TEXT) != 0 && !((emptyLastLine || pos < len) && (pos == 0 || lineBegin(s, pos, len)))) {
            return false;
        }
        if ((mask & Tnfa.END_TEXT) != 0 && !(pos == len || lineEnd(s, pos, len))) {
            return false;
        }
        if ((mask & Tnfa.FINAL_END) != 0 && !finalEnd(s, pos, len)) {
            return false;
        }
        int wb = mask & (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY);
        if (wb == (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY)) {
            return false;
        }
        if (wb != 0 && (isWordBefore(s, pos, 0) != isWordAt(s, pos, len, 0)) != (wb == Tnfa.WORD_BOUNDARY)) {
            return false;
        }
        return true;
    }

    /** CharSequence twin of {@link #maskSatisfied(String, int, int, int)}. */
    private boolean maskSatisfiedCS(CharSequence s, int pos, int len, int mask) {
        if ((mask & Tnfa.ABS_BEGIN) != 0 && pos != 0) {
            return false;
        }
        if ((mask & Tnfa.ABS_END) != 0 && pos != len) {
            return false;
        }
        if ((mask & Tnfa.BEGIN_TEXT) != 0 && !((emptyLastLine || pos < len) && (pos == 0 || lineBegin(s, pos, len)))) {
            return false;
        }
        if ((mask & Tnfa.END_TEXT) != 0 && !(pos == len || lineEnd(s, pos, len))) {
            return false;
        }
        if ((mask & Tnfa.FINAL_END) != 0 && !finalEnd(s, pos, len)) {
            return false;
        }
        int wb = mask & (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY);
        if (wb == (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY)) {
            return false;
        }
        if (wb != 0 && (isWordBefore(s, pos, 0) != isWordAt(s, pos, len, 0)) != (wb == Tnfa.WORD_BOUNDARY)) {
            return false;
        }
        return true;
    }

    /**
     * Compute the position-flags for `pos` in a String.
     */
    private int positionFlags(String s, int pos, int len) {
        return positionFlags(s, pos, len, null);
    }

    /**
     * E5: the ladder's form — the carrier threads the {@code \b{g}} origin
     * (and its precomposed first boundary). The graph bit joins the plain
     * flags exactly as {@link #positionFlagsRgn} computes it for the
     * region seam: the text edges (0, len) are the no-region window.
     */
    private int positionFlags(String s, int pos, int len, MatchScratch sc) {
        int flags = 0;
        // (emptyLastLine || pos < len): java's (?m)^ never matches at end
        // of input — not even at position 0 of an EMPTY input ("Perl does
        // not match ^ at end of input even after newline"); the RE2 side
        // (axis set) keeps today's unconditional position-0 begin.
        if (needsLineFlags) {
            if ((emptyLastLine || pos < len) && (pos == 0 || lineBegin(s, pos, len))) {
                flags |= Tnfa.BEGIN_TEXT;
            }
            if (pos == len || lineEnd(s, pos, len)) {
                flags |= Tnfa.END_TEXT;
            }
        }
        if (pos == 0) {
            flags |= Tnfa.ABS_BEGIN;
        } // \A: absolute start, never affected by (?m)
        if (pos == len) {
            flags |= Tnfa.ABS_END;
        } // \z: absolute end, never affected by (?m)
        if (needsFinalEnd && finalEnd(s, pos, len)) {
            flags |= Tnfa.FINAL_END;
        } // plain $ (END_OF_TEXT_ONLY unset): end, or before the final terminator run
        if (needsWordFlags) {
            boolean prevWord = isWordBefore(s, pos, 0);
            boolean currWord = isWordAt(s, pos, len, 0);
            if (prevWord != currWord) {
                flags |= Tnfa.WORD_BOUNDARY;
            } else {
                flags |= Tnfa.NO_WORD_BOUNDARY;
            }
        }
        if (needsGraphBound && graphBoundaryHoldsFast(s, pos, 0, len, sc)) {
            flags |= Tnfa.GRAPH_BOUNDARY;
        } // E5: \b{g} rides the ladder (the no-region window: the text edges)
        return flags;
    }

    // ===== Zero-width assertion position-flag computation =====

    /**
     * Same for a generic CharSequence.
     */
    private int positionFlagsCS(CharSequence s, int pos, int len) {
        int flags = 0;
        // (emptyLastLine || pos < len): java's (?m)^ never matches at end
        // of input — not even at position 0 of an EMPTY input ("Perl does
        // not match ^ at end of input even after newline"); the RE2 side
        // (axis set) keeps today's unconditional position-0 begin.
        if (needsLineFlags) {
            if ((emptyLastLine || pos < len) && (pos == 0 || lineBegin(s, pos, len))) {
                flags |= Tnfa.BEGIN_TEXT;
            }
            if (pos == len || lineEnd(s, pos, len)) {
                flags |= Tnfa.END_TEXT;
            }
        }
        if (pos == 0) {
            flags |= Tnfa.ABS_BEGIN;
        }
        if (pos == len) {
            flags |= Tnfa.ABS_END;
        }
        if (needsFinalEnd && finalEnd(s, pos, len)) {
            flags |= Tnfa.FINAL_END;
        }
        if (needsWordFlags) {
            boolean prevWord = isWordBefore(s, pos, 0);
            boolean currWord = isWordAt(s, pos, len, 0);
            if (prevWord != currWord) {
                flags |= Tnfa.WORD_BOUNDARY;
            } else {
                flags |= Tnfa.NO_WORD_BOUNDARY;
            }
        }
        return flags;
    }

    // ===== region bounds (the java.util.regex Matcher region family) =====

    /**
     * Region-generalized {@link #positionFlagsCS}: the anchor bases
     * ({@code bBase}/{@code eBase}) stand where the plain predicates use
     * position 0 / {@code len} — the region edges under anchoring bounds
     * (java's {@code Begin}/{@code End}/{@code Dollar} all consult
     * {@code matcher.from}/{@code to} when {@code anchoringBounds} is
     * set), the true text edges under non-anchoring bounds — and the
     * word pair reads within {@code [wFrom, wTo)} under opaque bounds
     * (java's {@code Bound.check} clamps its reads to the region) vs the
     * whole input under transparent bounds — and the grapheme boundary's
     * start/end pair follows the word pair's flag, not the anchors'
     * (java's {@code GraphemeBound} reads {@code transparentBounds} too).
     * The identity region
     * {@code (0, to, 0, to)} reduces to the plain computation.
     */
    private int positionFlagsRgn(CharSequence s, int pos, int to, int bBase, int eBase, int wFrom, int wTo, int gBase,
        int gbO) {
        int flags = 0;
        if ((emptyLastLine || pos < eBase) && (pos == bBase || lineBegin(s, pos, eBase))) {
            flags |= Tnfa.BEGIN_TEXT;
        }
        if (pos == eBase || lineEnd(s, pos, eBase)) {
            flags |= Tnfa.END_TEXT;
        }
        if (pos == bBase) {
            flags |= Tnfa.ABS_BEGIN;
        }
        if (pos == eBase) {
            flags |= Tnfa.ABS_END;
        }
        if (needsFinalEnd && finalEnd(s, pos, eBase)) {
            flags |= Tnfa.FINAL_END;
        }
        if (needsPrevEnd && pos == gBase) {
            flags |= Tnfa.PREV_MATCH_END;
        } // \G: the previous-match base (an op constant, like the region's bases)
          // \b{g} reads the TRANSPARENCY pair, not the anchor bases: java's
          // GraphemeBound takes its start/end index from transparentBounds
        if (needsGraphBound && graphBoundaryHolds(s, pos, wFrom, wTo, gbO)) {
            flags |= Tnfa.GRAPH_BOUNDARY;
        } // \b{g}: java's operational reading (see graphBoundaryHolds)
        if (needsUnixBits) {
            // The scoped (?d) family: the same formulas over the \n-only
            // terminator set (docs/scoped-unix-lines.md).
            if ((emptyLastLine || pos < eBase) && (pos == bBase || unixLineBegin(s, pos, eBase))) {
                flags |= Tnfa.BEGIN_TEXT_UNIX;
            }
            if (pos == eBase || unixLineEnd(s, pos, eBase)) {
                flags |= Tnfa.END_TEXT_UNIX;
            }
            if (unixFinalEnd(s, pos, eBase)) {
                flags |= Tnfa.FINAL_END_UNIX;
            }
        }
        if (needsOtherBits) {
            // The (?-d)-under-flag family: the same formulas over the
            // complement set (JDK under a unix default).
            if ((emptyLastLine || pos < eBase) && (pos == bBase || otherLineBegin(s, pos, eBase))) {
                flags |= Tnfa.BEGIN_TEXT_OTHER;
            }
            if (pos == eBase || otherLineEnd(s, pos, eBase)) {
                flags |= Tnfa.END_TEXT_OTHER;
            }
            if (otherFinalEnd(s, pos, eBase)) {
                flags |= Tnfa.FINAL_END_OTHER;
            }
        }
        if (needsWordFlags) {
            boolean prevWord = pos > wFrom && isWordBefore(s, pos, wFrom);
            // The right-side read decodes against the FULL input (java's
            // codePointAt is unbounded — a pair whose low sits past the
            // window end still forms); only the position gate uses wTo.
            boolean currWord = pos < wTo && isWordAt(s, pos, s.length(), wFrom);
            if (prevWord != currWord) {
                flags |= Tnfa.WORD_BOUNDARY;
            } else {
                flags |= Tnfa.NO_WORD_BOUNDARY;
            }
        }
        return flags;
    }

    /** The region walk's mask gate: full flags + subset (the plain walk's
     *  mask-directed {@link #maskSatisfiedCS} exists for hot-path economy;
     *  the region path is cold and takes the obviously-correct form). */
    private boolean maskSatisfiedRgn(CharSequence s, int pos, int to, int mask, int bBase, int eBase, int wFrom,
        int wTo, int gBase, int gbO) {
        return (positionFlagsRgn(s, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO) & mask) == mask;
    }

    /**
     * Region-confined search (the {@code java.util.regex.Matcher} bounds
     * family): the leftmost match with its start in {@code [scanFrom, to)},
     * every position predicate evaluated under the region's bases — see
     * {@link #positionFlagsRgn}. {@code regionFrom} is the REGION head
     * (the bases anchor there — java's {@code matcher.from}); {@code
     * scanFrom} the SEARCH start (a continuation find's resume point —
     * java's search index; always within {@code [regionFrom, to]}).
     * Serves the whole combinatorics of the bounds flags (the matcher
     * routes the default combo through the plain entry over a
     * subSequence view, where the identity bases and the view's
     * coordinates coincide; this entry carries the opt-out combos the
     * view cannot express — and the pair-split regions where the view
     * would lie). Absolute positions throughout — unlike the view
     * route, nothing needs rebasing.
     */
    @EmittedSurface // generated engines delegate here (TdfaAsmBackend)
    public MatchResult matchRegion(CharSequence input, int regionFrom, int scanFrom, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch sc) {
        if (regionFrom < 0 || scanFrom < regionFrom || scanFrom > to || to > input.length()) {
            throw new IndexOutOfBoundsException(
                "region: " + regionFrom + "," + scanFrom + "," + to + " (length " + input.length() + ")");
        }
        if (sc == null) {
            sc = new MatchScratch();
        }
        int bBase = anchoringBounds ? regionFrom : 0;
        int eBase = anchoringBounds ? to : input.length();
        int wFrom = transparentBounds ? 0 : regionFrom;
        int wTo = transparentBounds ? input.length() : to;
        trace(Strategy.GENERIC);
        MatchHolder h =
            runGeneric(input, scanFrom, to, false, false, sc, bBase, eBase, wFrom, wTo, gBase(sc), gbOrig(sc));
        if (h == null) {
            return null;
        }
        if (tdfa.fixedBase != null) {
            MatchResult.reconstructFixed(h.regs, tdfa.finalRegBase, tdfa.fixedBase, tdfa.fixedOffset);
        }
        return new MatchResult(h.regs, tdfa.finalRegBase, tdfa.groupCount, h.matchStart, h.matchEnd, h.tree);
    }

    /** Region-confined lookingAt (anchored at {@code from}; see {@link #matchRegion}): the
     *  PREFIX discipline — one attempt at {@code from}, the stop-table's
     *  leftmost-first winner, the accept anywhere in {@code [from, to]}
     *  (java's {@code lookingAt} = {@code match(from, NOANCHOR)}, whose
     *  LastNode accepts at any position — never the whole-tail rule). */
    @EmittedSurface // generated engines delegate here (TdfaAsmBackend)
    public MatchResult matchRegionLookingAt(CharSequence input, int from, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch sc) {
        if (from < 0 || to > input.length() || from > to) {
            throw new IndexOutOfBoundsException("region: " + from + "," + to + " (length " + input.length() + ")");
        }
        if (sc == null) {
            sc = new MatchScratch();
        }
        int bBase = anchoringBounds ? from : 0;
        int eBase = anchoringBounds ? to : input.length();
        int wFrom = transparentBounds ? 0 : from;
        int wTo = transparentBounds ? input.length() : to;
        trace(Strategy.GENERIC);
        MatchHolder h = runGeneric(input, from, to, true, false, sc, bBase, eBase, wFrom, wTo, gBase(sc), gbOrig(sc));
        if (h == null) {
            return null;
        }
        if (tdfa.fixedBase != null) {
            MatchResult.reconstructFixed(h.regs, tdfa.finalRegBase, tdfa.fixedBase, tdfa.fixedOffset);
        }
        return new MatchResult(h.regs, tdfa.finalRegBase, tdfa.groupCount, h.matchStart, h.matchEnd, h.tree);
    }

    /**
     * Region-confined whole match ({@code Matcher.matches()}'s discipline;
     * the bases contract of {@link #matchRegion}): ONE attempt at
     * {@code from} under the whole-tail rule — the accept must land at
     * {@code to}. The subSequence view serves the default-bounds combo
     * except when the region end CUTS a surrogate pair (the view would
     * hand the walk a genuinely-lone high surrogate; java's nodes read
     * the full codepoint and require both units inside the region) —
     * this seam serves exactly those regions (the bounded walk encodes
     * the cut-pair rule), under any bounds combo the artifact can bound.
     */
    @EmittedSurface // generated engines delegate here (TdfaAsmBackend)
    public MatchResult matchRegionWhole(CharSequence input, int from, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch sc) {
        if (from < 0 || to > input.length() || from > to) {
            throw new IndexOutOfBoundsException("region: " + from + "," + to + " (length " + input.length() + ")");
        }
        if (sc == null) {
            sc = new MatchScratch();
        }
        int bBase = anchoringBounds ? from : 0;
        int eBase = anchoringBounds ? to : input.length();
        int wFrom = transparentBounds ? 0 : from;
        int wTo = transparentBounds ? input.length() : to;
        trace(Strategy.GENERIC);
        MatchHolder h = runGeneric(input, from, to, true, true, sc, bBase, eBase, wFrom, wTo, gBase(sc), gbOrig(sc));
        if (h == null) {
            return null;
        }
        if (tdfa.fixedBase != null) {
            MatchResult.reconstructFixed(h.regs, tdfa.finalRegBase, tdfa.fixedBase, tdfa.fixedOffset);
        }
        return new MatchResult(h.regs, tdfa.finalRegBase, tdfa.groupCount, h.matchStart, h.matchEnd, h.tree);
    }

    @Override
    public boolean usesPositionPredicates() {
        return tdfa.posFlagDeps() != 0;
    }

    /**
     * The end-state probe behind {@code hitEnd()}/{@code requireEnd()} —
     * a cold, tagless re-derivation over the artifact, mirroring what
     * java's nodes record during the walk (live-JDK battery-pinned):
     *
     * <ul>
     * <li><b>On success</b> ({@code matched}, the winning match
     * {@code [matchStart, matchEnd]}): the walk is replayed from
     * {@code matchStart}. {@code hitEnd} fires when the walk survived to
     * the region end live (a quantifier still wanting input — java's
     * greedy probing) or an end-anchor predicate held on the winning
     * path ({@code $}/{@code \Z} and a word-boundary past the end also
     * set {@code requireEnd}; {@code \z} sets {@code hitEnd} only). A
     * walk that exits through the stop table — java's backtracker
     * winning quietly, e.g. {@code a|ab} completing at the end — sets
     * neither, exactly like a quiet literal completion.
     * <li><b>On failure</b> ({@code matched == false}, the last search
     * started at {@code matchStart}): an UNANCHORED failure
     * ({@code anchoredOp == false}, java's {@code find()}/{@code Start}
     * scan from {@code matchStart}) fires {@code hitEnd} when some
     * start's walk survived to the region end or the pattern is not
     * begin-rooted (java's {@code Start}-node rule: an unanchored search
     * that scanned to the end always reports {@code hitEnd}); an
     * ANCHORED failure ({@code anchoredOp == true}, java's
     * {@code matches()}/{@code lookingAt()} entry — the anchored walk
     * from {@code from}, no {@code Start} node, no scan) fires
     * {@code hitEnd} only when that one walk survived to the region end
     * wanting input. End-anchor gates that HELD during the walk set
     * their flags in either mode.
     * </ul>
     *
     * Region-aware throughout ({@code from}/{@code to}/bounds flags as
     * {@link #matchRegion}; the identity region serves unregioned
     * matchers).
     */
    @EmittedSurface // generated engines delegate here (TdfaAsmBackend)
    public int probeEndFlags(CharSequence input, int from, int to, boolean anchoringBounds, boolean transparentBounds,
        int matchStart, int matchEnd, boolean matched, boolean anchoredOp, boolean wholeOp, int gBase, int gbO) {
        int bBase = anchoringBounds ? from : 0;
        int eBase = anchoringBounds ? to : input.length();
        int wFrom = transparentBounds ? 0 : from;
        int wTo = transparentBounds ? input.length() : to;
        return matched
            ? probeSuccessEndFlags(input, to, bBase, eBase, wFrom, wTo, gBase, gbO, matchStart, matchEnd, wholeOp)
            : anchoredOp ? probeAnchoredFailureEndFlags(input, from, to, bBase, eBase, wFrom, wTo, gBase, gbO, wholeOp)
                : probeFailureEndFlags(input, matchStart, to, bBase, eBase, wFrom, wTo, gBase, gbO);
    }

    /** The success half of {@link #probeEndFlags}: a tagless replay of the
     *  winning walk with the gate/liveness bookkeeping. */
    private int probeSuccessEndFlags(CharSequence input, int to, int bBase, int eBase, int wFrom, int wTo, int gBase,
        int gbO, int matchStart, int matchEnd, boolean whole) {
        int flags = 0;
        int state = startState;
        int pos = matchStart;
        // The start-state entry gate.
        flags |= heldEndGateBits(stateEntryMask[state], input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        boolean stoppedAtFinalAccept = false;
        while (pos <= to) {
            int meta = stateMeta[state];
            if ((meta & 1) != 0 && pos <= matchEnd) {
                // Which gate (if any) declared the accept here.
                int gate = acceptGate(state, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                if (gate >= 0) {
                    flags |= heldEndGateBits(gate, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                    if (pos == matchEnd && !longestMatch
                        && stopNow(state, positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO))) {
                        stoppedAtFinalAccept = true;
                        break;
                    }
                }
            }
            if (pos >= to) {
                break;
            }
            int c = Alphabet.decode(input, pos, to);
            int[] step = probeStep(state, c, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO, whole);
            flags |= step[1];
            if (step[0] < 0) {
                return flags; // dead: java's quiet mid-input death
            }
            state = step[0];
            pos += c > 0xFFFF ? 2 : 1;
        }
        // Survived to the region end live (or accepted exactly at it
        // without the stop table ending the pursuit): java's greedy
        // probe past the end. E9: not through a \X cluster's CONSUMED
        // state unless the region end cuts a pair at to-1 — java's \X is
        // one node whose scan is capped at to (the atom's tail wanting
        // input is not java's greedy probing; a* does set it, \X does
        // not — both measured). The atom's ENTRY states are unmarked and
        // keep the rule: entered at to, java's node fails with hitEnd.
        if (!stoppedAtFinalAccept && pos >= to
            && ((stateMeta[state] & CUT_INTERNAL_META) == 0 || Alphabet.cutPairAt(input, to - 1, to))) {
            flags |= PROBE_HIT_END;
        }
        return flags;
    }

    /** The failure half of {@link #probeEndFlags} for an UNANCHORED op
     *  (java's {@code find()}: the {@code Start}-node scan): a live-set
     *  scan over the region from the last search's start — held
     *  end-gates, any surviving start, and whether a start AT the region
     *  end would itself probe past it — plus java's Start-node rule (an
     *  unanchored search always scanned to the end, so hitEnd holds
     *  regardless of what the scan saw). */
    private int probeFailureEndFlags(CharSequence input, int from, int to, int bBase, int eBase, int wFrom, int wTo,
        int gBase, int gbO) {
        int flags = 0;
        boolean beginRooted = absBeginBound;
        // java's Start wrapper wraps everything except the bare root
        // begin anchor (matchRoot instanceof Begin — the parse-frozen
        // rootBeginAnchor): only there does a failed search skip the
        // Start scan rule, and only the Start node carries the
        // minLength guard.
        boolean startWrapped = !rootBeginAnchor;
        long[] live = new long[stateWords];
        // A SUPPLEMENTARY step lands two units past its position. Its
        // arrivals skip the next scan position — a lone low surrogate is
        // no position of the codepoint walk, and stepping the set there
        // reaches states the real run never enters (the lone-surrogate
        // states of a \X artifact, carrying the accept its \b{g} gates)
        // — and join the scan one iteration later: what a step at p-1
        // parked becomes due at p+1 (it belongs to the step at p-2's
        // position + 2). `parked` is refilled by this position's own
        // wide steps once the rotation has emptied it.
        long[] parked = new long[stateWords];
        long[] due = new long[stateWords];
        int seedMask = stateEntryMask[startState];
        // java's Start-node minLength guard: the scan attempts a start at
        // p only when a minimum-length match fits (p <= to - minLength,
        // codepoints — java's study counts one per codepoint); positions
        // past the guard contribute nothing beyond the Start rule below.
        // A Begin-rooted artifact has no Start node — java runs its one
        // attempt regardless of length.
        int guard = startWrapped ? to - minMatchCodepoints() : to;
        // The scan seeds at every position from the SEARCH's start (java's
        // Start loop); a Begin-rooted artifact seeds the same range — its
        // entry gate (position == begin base) admits only the base itself,
        // and a continuation search past the base seeds nothing, exactly
        // like java's root=matchRoot Begin rejecting i != fromIndex.
        for (int p = from;; p++) {
            // The arrivals of the wide step at p-2 join here; the ones of
            // the step at p-1 become due next position.
            for (int i = 0; i < stateWords; i++) {
                live[i] |= due[i];
                due[i] = parked[i];
                parked[i] = 0;
            }
            // Seed a fresh start at p when its entry gate holds (the
            // codepoint lane never starts mid-pair). A start AT the
            // region end is a hitEnd only when it would probe past it —
            // an accepting state or a consumable edge whose gate holds
            // there (java's attempt at `to` probing vs failing a
            // zero-width gate quietly).
            boolean attemptRan = p <= guard && !(scanSkipsPairs && Alphabet.pairInterior(input, p));
            boolean gateHeld =
                attemptRan && maskSatisfiedRgn(input, p, to, seedMask, bBase, eBase, wFrom, wTo, gBase, gbO);
            if (attemptRan) {
                // java's attempt at p ran the start state's zero-width
                // nodes IN SEQUENCE whatever they answered (the entry gate,
                // the accept gate, every edge's gates): a word pair read
                // past the window end sets both flags held or failed
                // (java's Bound.check), a gate holding before a later one
                // fails leaves its flags ($\A9 one before the end).
                flags |= failedGateBits(seedMask, input, p, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                flags |= failedStateBits(startState, input, p, to, bBase, eBase, wFrom, wTo, gBase, gbO, false);
            }
            if (p >= to) {
                if (attemptRan && readsPastEnd(startState, input, to, bBase, eBase, wFrom, wTo, gBase, gbO, false)) {
                    flags |= PROBE_HIT_END;
                }
                break;
            }
            if (gateHeld) {
                live[startState >>> 5] |= 1L << (startState & 31);
            }
            int c = Alphabet.decode(input, p, to);
            boolean wide = c > 0xFFFF;
            long[] next = new long[stateWords];
            for (int s = 0; s < stateCount; s++) {
                if ((live[s >>> 5] & (1L << (s & 31))) == 0) {
                    continue;
                }
                // Every alternative through s was tried in the end (the
                // match failed): its accept gate and its edges' gates ran
                // in sequence, each up to the first that failed.
                flags |= failedStateBits(s, input, p, to, bBase, eBase, wFrom, wTo, gBase, gbO, false);
                int[] step = probeStep(s, c, input, p, to, bBase, eBase, wFrom, wTo, gBase, gbO, false);
                flags |= step[1];
                if (step[0] >= 0) {
                    long[] into = wide ? parked : next; // a wide step lands at p+2
                    into[step[0] >>> 5] |= 1L << (step[0] & 31);
                }
            }
            live = next;
        }
        for (long w : live) {
            if (w != 0) {
                // A live state's gates at the region end were EVALUATED
                // by java's attempt — in sequence, like everywhere else
                // (a word pair read past the end sets both flags held or
                // failed: the failed a\B probe on "xa" is the pinned shape)
                // — and it reads past the end only through an accept or an
                // edge whose gates hold there (readsPastEnd).
                for (int s = 0; s < stateCount; s++) {
                    if ((live[s >>> 5] & (1L << (s & 31))) != 0) {
                        flags |= failedStateBits(s, input, to, to, bBase, eBase, wFrom, wTo, gBase, gbO, false);
                        if (readsPastEnd(s, input, to, bBase, eBase, wFrom, wTo, gBase, gbO, false)) {
                            flags |= PROBE_HIT_END;
                        }
                    }
                }
                break;
            }
        }
        // java's Start/StartS/BnM roots: "always searches to the end if it
        // doesn't find what it's looking for, so hitEnd is true" — the
        // one exception is the BARE root begin anchor (rootBeginAnchor:
        // java compiles it with root=matchRoot, no Start node at all);
        // a group-wrapped or alternated \A keeps the Start wrapper
        // however semantically pinned the artifact is.
        if (startWrapped) {
            flags |= PROBE_HIT_END;
        }
        return flags;
    }

    /** The failure half of {@link #probeEndFlags} for an ANCHORED op
     *  (java's {@code matches()}/{@code lookingAt()} — the
     *  {@code match(from, anchor)} entry: the anchored walk from the
     *  region head, no {@code Start} node, no position scan): ONE walk
     *  seeded at {@code from}; hitEnd fires only when that walk
     *  survived to the region end wanting input (java's node needing a
     *  char at {@code to}), and gates that held along it set their
     *  flags. A quiet mid-input death sets nothing — the failed-search
     *  scan rule never runs here. */
    private int probeAnchoredFailureEndFlags(CharSequence input, int from, int to, int bBase, int eBase, int wFrom,
        int wTo, int gBase, int gbO, boolean whole) {
        int flags = 0;
        long[] live = new long[stateWords];
        int seedMask = stateEntryMask[startState];
        // java's one attempt ran the start state's zero-width nodes IN
        // SEQUENCE whatever they answered (the entry gate, the accept
        // gate, every edge's gates) — a word pair reading past the read
        // window's end (from == wTo) sets both flags exactly like java's
        // Bound.check, held or failed.
        flags |= failedGateBits(seedMask, input, from, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        flags |= failedStateBits(startState, input, from, to, bBase, eBase, wFrom, wTo, gBase, gbO, whole);
        // No pair-interior skip on the anchored seed: java's matchRoot
        // attempt runs AT `from` whatever it is (the interior skip is the
        // StartS scan's restart discipline, not the anchored entry's).
        boolean gateHeld = maskSatisfiedRgn(input, from, to, seedMask, bBase, eBase, wFrom, wTo, gBase, gbO);
        if (from >= to) {
            // Degenerate: the one attempt sat AT the region end — it
            // reads past the end only through an accept or an edge whose
            // gates hold there.
            if (readsPastEnd(startState, input, to, bBase, eBase, wFrom, wTo, gBase, gbO, whole)) {
                flags |= PROBE_HIT_END;
            }
            return flags;
        }
        if (gateHeld) {
            live[startState >>> 5] |= 1L << (startState & 31);
        }
        for (int p = from; p < to;) {
            int c = Alphabet.decode(input, p, to);
            long[] next = new long[stateWords];
            for (int s = 0; s < stateCount; s++) {
                if ((live[s >>> 5] & (1L << (s & 31))) == 0) {
                    continue;
                }
                // Every alternative through s was tried in the end (the
                // match failed): its accept gate and its edges' gates ran
                // in sequence, each up to the first that failed.
                flags |= failedStateBits(s, input, p, to, bBase, eBase, wFrom, wTo, gBase, gbO, whole);
                int[] step = probeStep(s, c, input, p, to, bBase, eBase, wFrom, wTo, gBase, gbO, whole);
                flags |= step[1];
                if (step[0] >= 0) {
                    next[step[0] >>> 5] |= 1L << (step[0] & 31);
                }
            }
            live = next;
            p += c > 0xFFFF ? 2 : 1;
            if (!hasBits(live)) {
                break; // quiet mid-input death — java's walk ending without an end-read
            }
            if (p >= to) {
                // Reached the region end — java's nodes there were
                // evaluated by that same attempt, in sequence (the
                // word-pair rule), and the walk reads past the end only
                // through an accept or an edge whose gates hold
                // (java's node needing a char at `to`; a gate that fails
                // there ends the walk without a read).
                for (int s = 0; s < stateCount; s++) {
                    if ((live[s >>> 5] & (1L << (s & 31))) != 0) {
                        flags |= failedStateBits(s, input, to, to, bBase, eBase, wFrom, wTo, gBase, gbO, whole);
                        if (readsPastEnd(s, input, to, bBase, eBase, wFrom, wTo, gBase, gbO, whole)) {
                            flags |= PROBE_HIT_END;
                        }
                    }
                }
                break;
            }
        }
        return flags;
    }

    /** Whether any state is live in the state bit-set. */
    private static boolean hasBits(long[] words) {
        for (long w : words) {
            if (w != 0) {
                return true;
            }
        }
        return false;
    }

    /** java's Start-node {@code minLength} fact: the minimum number of
     *  consumed CODEPOINTS along any accepting path (java's study counts
     *  one per codepoint — a supplementary single is 1, not 2). A BFS
     *  over the transition graph, every consumable edge one codepoint —
     *  recomputed per probe call (the end-flag probe is cold; the
     *  runner's body stays frozen, no memo cache);
     *  {@code Integer.MAX_VALUE} when nothing accepts (a can-never-match
     *  artifact — the guard then refuses every start, exactly like
     *  java's). */
    private int minMatchCodepoints() {
        int[] dist = new int[stateCount];
        Arrays.fill(dist, Integer.MAX_VALUE);
        int[] queue = new int[stateCount];
        int head = 0, tail = 0;
        dist[startState] = 0;
        queue[tail++] = startState;
        int best = Integer.MAX_VALUE;
        while (head < tail) {
            int s = queue[head++];
            if ((stateMeta[s] & 1) != 0) {
                best = dist[s]; // BFS: the first accepting state reached is minimal
                break;
            }
            int base = stateBase[s];
            int count = (stateMeta[s] >>> 1) & 0xFFFF;
            for (int i = 0; i < count; i++) {
                int t = ranges[(base + i) * 5 + 2];
                if (t >= 0 && dist[t] == Integer.MAX_VALUE) {
                    dist[t] = dist[s] + 1;
                    queue[tail++] = t;
                }
            }
        }
        return best;
    }

    /** Whether java's walk, reaching {@code state} AT the region end,
     *  would read past it — hitEnd: an accept there, or a consumable
     *  edge whose gates hold (java's attempt at {@code to} probing vs
     *  failing a zero-width gate quietly). A state whose gates all fail
     *  there dies without a read and without a flag from this rule
     *  ({@code \X\A} over a cluster the region cuts: java's {@code \X}
     *  consumes to {@code to}, the {@code \A} fails, nothing is read).
     *  The gates' own bits come from {@link #failedStateBits}, run by the
     *  caller. */
    private boolean readsPastEnd(int state, CharSequence input, int to, int bBase, int eBase, int wFrom, int wTo,
        int gBase, int gbO, boolean whole) {
        if ((stateMeta[state] & CUT_INTERNAL_META) != 0 && !Alphabet.cutPairAt(input, to - 1, to)) {
            // E9: a \X-cluster state (consumed configs, no ungated entry —
            // see CUT_INTERNAL_META). java's \X is one node whose scan is
            // capped at to: the ATOM's own accept at `to` reads nothing
            // (skip the accept gate), and the atom's own transitions — the
            // per-entry silenced flags — never read either. The pattern's
            // continuation past the exit DOES read per its own node rules
            // (a literal entered at to sets hitEnd; a gate holding lets
            // its edge read), so those entries still count — and a GATED
            // accept (the continuation's gate: \b{g}? taking its boundary
            // branch at the region end) reads through the gate, the
            // per-cell acceptGate answer > 0. The cut exception below
            // keeps everything live: with the pair cut at to-1, every
            // \X-internal state alive at to sits on the control path
            // through the cut's lone high half, where java's node fails
            // (hitEnd).
            if (acceptGate(state, input, to, to, bBase, eBase, wFrom, wTo, gBase, gbO) > 0) {
                return true; // the continuation's gate, holding at the region end
            }
            int[] bc = new int[2];
            int[] rg = probeTableFor(state, whole, bc);
            int base = bc[0];
            int count = bc[1];
            byte[] sil = rg == wholeRanges ? wholeRangeSil : rangeSil;
            for (int i = 0; i < count; i++) {
                int o = (base + i) * 5;
                if (rg[o + 2] < 0) {
                    continue;
                }
                if (sil != null && (sil[base + i] & 1) != 0) {
                    continue; // the atom's own transition: the capped scan
                }
                int requiredMask = rg[o + 4];
                if (requiredMask == 0
                    || maskSatisfiedRgn(input, to, to, requiredMask, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                    return true;
                }
            }
            return false;
        }
        if (acceptGate(state, input, to, to, bBase, eBase, wFrom, wTo, gBase, gbO) >= 0) {
            return true;
        }
        int[] bc = new int[2];
        int[] rg = probeTableFor(state, whole, bc);
        int base = bc[0];
        int count = bc[1];
        byte[] sil = rg == wholeRanges ? wholeRangeSil : rangeSil;
        for (int i = 0; i < count; i++) {
            int o = (base + i) * 5;
            if (rg[o + 2] < 0) {
                continue;
            }
            if (sil != null && (sil[base + i] & 1) != 0) {
                continue; // E9: the \X atom's own transition — the capped scan never reads
            }
            int requiredMask = rg[o + 4];
            if (requiredMask == 0
                || maskSatisfiedRgn(input, to, to, requiredMask, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The end-flag bits of one branch's zero-width nodes at {@code pos}
     * once the match has FAILED — java's backtracker runs them IN
     * SEQUENCE and the branch dies at the first that fails:
     * <ul>
     * <li>every node reached leaves its EVALUATION bits — a word pair
     * reading past the read window's end sets both flags held or failed
     * (java's {@code Bound.check});</li>
     * <li>a node that holds leaves its HELD bits ({@link #heldEndGateBits}
     * — {@code $} holding one before the end sets both, {@code \z}
     * hitEnd);</li>
     * <li>nothing after the first failure is read: {@code $\A9} one
     * before the end leaves both flags, {@code \A$9} there leaves none.</li>
     * </ul>
     * The sequence is {@link #gateOrder} (source order) — except at an
     * ε-cycle ({@link #cyclicGates}: two alternatives through the same
     * gates in opposite directions reach the same consuming node, and
     * java's flags are the union over both). At the first cyclic gate
     * every gate of the cycle in the mask is credited unconditionally —
     * each is the first of one alternative, whatever the others answer
     * ({@code (?:\b\A|\A\b)x} over an empty region: both flags from the
     * first alternative's {@code \b} alone) — and the walk goes on past
     * the cycle only when they all held. Without an order at all — an
     * artifact with a single gate bit, or bits outside the table — the
     * reading is order-blind: the word pair counts when the mask's other
     * gates hold, every held gate leaves its bits.
     */
    private int failedGateBits(int mask, CharSequence input, int pos, int to, int bBase, int eBase, int wFrom, int wTo,
        int gBase, int gbO) {
        if (mask == 0) {
            return 0;
        }
        int bits = 0;
        int rest = mask;
        int[] order = gateOrder;
        if (order != null) {
            for (int g : order) {
                if ((rest & g) == 0) {
                    continue;
                }
                if ((g & cyclicGates) != 0) {
                    int cycle = rest & cyclicGates;
                    rest ^= cycle;
                    boolean allHeld = true;
                    for (int c = cycle; c != 0;) {
                        int b = Integer.lowestOneBit(c);
                        c ^= b;
                        bits |= evaluatedEndProbeBits(b, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                        if (maskSatisfiedRgn(input, pos, to, b, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                            bits |= heldEndGateBits(b, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                        } else {
                            allHeld = false;
                        }
                    }
                    if (!allHeld) {
                        return bits; // every alternative died inside the cycle
                    }
                    continue;
                }
                rest ^= g;
                bits |= evaluatedEndProbeBits(g, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
                if (!maskSatisfiedRgn(input, pos, to, g, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                    return bits; // java's branch died here
                }
                bits |= heldEndGateBits(g, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
            }
        }
        if (rest != 0) {
            bits |= evaluatedEndProbeBits(rest, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
            bits |= heldEndGateBits(rest & positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO),
                input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        }
        return bits;
    }

    /** The end-flag bits of java's attempts through {@code state}'s
     *  alternatives at {@code pos} once the match has FAILED: backtracking
     *  tried every one of them, so the accept's gate and every edge's
     *  gates ran in sequence, each up to the first that failed
     *  ({@link #failedGateBits}). Only valid on a failed match — a
     *  successful one stops at its first winning alternative. */
    private int failedStateBits(int state, CharSequence input, int pos, int to, int bBase, int eBase, int wFrom,
        int wTo, int gBase, int gbO, boolean whole) {
        int meta = stateMeta[state];
        int bits = 0;
        if ((meta & 1) != 0) {
            bits = failedGateBits(stateAcceptMask[state], input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        }
        int[] bc = new int[2];
        int[] rg = probeTableFor(state, whole, bc);
        for (int i = 0; i < bc[1]; i++) {
            bits |= failedGateBits(rg[(bc[0] + i) * 5 + 4], input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        }
        return bits;
    }

    /** The transition table a cold probe reads for {@code state}: under
     *  the whole discipline a state with an uncut whole relation
     *  dispatches on it (as the walk does — see {@code runGeneric}; the
     *  pruned relation's dead markers are find/lookingAt cuts, which
     *  java's ENDANCHOR backtracker explores through), otherwise the
     *  pruned relation. {@code bc[0]}/{@code bc[1]} take the entry
     *  base/count; the table's hi-prefix array is the same relation's
     *  ({@code rhp} or {@code wholeRhp}). */
    private int[] probeTableFor(int state, boolean whole, int[] bc) {
        if (whole && wholeRanges != null && wholeBase[state] >= 0) {
            bc[0] = wholeBase[state];
            bc[1] = wholeCount[state];
            return wholeRanges;
        }
        bc[0] = stateBase[state];
        bc[1] = (stateMeta[state] >>> 1) & 0xFFFF;
        return ranges;
    }

    /** One tagless transition of {@code state} over {@code c} under the
     *  region bases: {@code [target, endBits]} with {@code target >= 0},
     *  or {@code [-1, endBits]} when the walk dies (no entry, a failed
     *  gate, or a dead marker) — the bits still carry whatever the
     *  evaluated gates contribute (a word pair probed past the region
     *  end sets its flags whether or not it held). */
    private int[] probeStep(int state, int c, CharSequence input, int pos, int to, int bBase, int eBase, int wFrom,
        int wTo, int gBase, int gbO, boolean whole) {
        int[] bc = new int[2];
        int[] rg = probeTableFor(state, whole, bc);
        int base = bc[0];
        int count = bc[1];
        if (c <= 0xFFFF && Alphabet.cutPairAt(input, pos, to)) {
            // A pair CUT by the region end: java's codepoint nodes read
            // the FULL codepoint (across `to`) and their
            // consumption-fits check fires hitEnd BEFORE the predicate
            // runs — a rejecting class reads the pair all the same
            // (`x\p{M}x` needs no \X at all; `\X\p{M}x` after a
            // completed cluster). A codepoint node is any edge whose
            // class reaches the supplementary planes (java compiles
            // never-supplementary classes as BmpCharProperty — a
            // unit-wise read that dies quietly at the cut, like a slice
            // literal). The \X atom's own (silenced) entries keep the
            // covering test alone: java's XGrapheme scan is capped, not
            // a CharProperty crossing — it reads the pair only as the
            // continuation class it would join (E7's shapes, measured).
            char h = input.charAt(pos);
            int pair = ((h - 0xD800) << 10) + (input.charAt(to) - 0xDC00) + 0x10000;
            byte[] sil = rg == wholeRanges ? wholeRangeSil : rangeSil;
            for (int i = 0; i < count; i++) {
                int o = (base + i) * 5;
                if (rg[o + 2] < 0) {
                    continue;
                }
                boolean covering = pair >= rg[o] && pair <= rg[o + 1];
                boolean codePointNode = rg[o + 1] > 0xFFFF;
                boolean silenced = sil != null && (sil[base + i] & 1) != 0;
                if (!(covering || (codePointNode && !silenced))) {
                    continue;
                }
                int reqMask = rg[o + 4];
                if (reqMask == 0 || maskSatisfiedRgn(input, pos, to, reqMask, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                    return new int[]{-1, PROBE_HIT_END};
                }
            }
            return new int[]{-1, 0};
        }
        int best = -1, bestMask = 0, bestSpec = -1;
        for (int i = 0; i < count; i++) {
            int o = (base + i) * 5;
            if (c < rg[o] || c > rg[o + 1]) {
                continue;
            }
            int requiredMask = rg[o + 4];
            if (requiredMask != 0
                && !maskSatisfiedRgn(input, pos, to, requiredMask, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                continue;
            }
            int spec = Integer.bitCount(requiredMask);
            if (spec >= bestSpec) {
                best = o;
                bestMask = requiredMask;
                bestSpec = spec;
            }
        }
        if (best < 0) {
            return new int[]{-1, evaluatedEndProbeBits(0, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO)};
        }
        if (rg[best + 2] < 0) {
            // the owning context's dead marker — before any target lookup
            return new int[]{-1, evaluatedEndProbeBits(bestMask, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO)
                | heldEndGateBits(bestMask, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO)};
        }
        int target = rg[best + 2];
        int width = c > 0xFFFF ? 2 : 1;
        int entryReqNext = stateEntryMask[target];
        int heldBits = evaluatedEndProbeBits(bestMask, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO)
            | heldEndGateBits(bestMask, input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        if (entryReqNext != 0) {
            heldBits |=
                evaluatedEndProbeBits(entryReqNext, input, pos + width, to, bBase, eBase, wFrom, wTo, gBase, gbO);
            if (!maskSatisfiedRgn(input, pos + width, to, entryReqNext, bBase, eBase, wFrom, wTo, gBase, gbO)) {
                return new int[]{-1, heldBits};
            }
            heldBits |= heldEndGateBits(entryReqNext, input, pos + width, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        }
        return new int[]{target, heldBits};
    }

    /** The accepting state's gate at {@code pos}: the mask the accept is
     *  gated on (0 = ungated), or -1 when this state does not accept
     *  under the position's flags. On position-aware φ artifacts
     *  ({@code finalOpsByMask}) the cell decides acceptance and the sam
     *  mask is the approximation (see {@link #buildMaskedAcceptStates}). */
    private int acceptGate(int state, CharSequence input, int pos, int to, int bBase, int eBase, int wFrom, int wTo,
        int gBase, int gbO) {
        if ((stateMeta[state] & 1) == 0) {
            return -1; // not an accepting state at all
        }
        int pf = positionFlagsRgn(input, pos, to, bBase, eBase, wFrom, wTo, gBase, gbO);
        if (finalGateByMask != null) {
            // E3/E9: the per-cell WINNER's gate — a state whose accept
            // configs MIX a gated and an ungated variant (\b{g}?: the
            // boundary branch and the skip) has no state-level mask, and
            // the intersection (0) read as "ungated" lost the gated
            // winner's held-gate end flags at the cell where it wins.
            // Allocated iff finalOpsByMask is, and row-faithful to it:
            // -1 ⇔ no accept config alive in this cell.
            return finalGateByMask[state * posCells + pf];
        }
        final int[] fm = this.finalOpsByMask;
        int acceptMask = stateAcceptMask[state];
        if (fm != null) {
            if (fm[state * posCells + pf] < 0) {
                return -1;
            }
            return acceptMask != 0 && (pf & acceptMask) == acceptMask ? acceptMask : 0;
        }
        if (acceptMask == 0) {
            return 0;
        }
        return (pf & acceptMask) == acceptMask ? acceptMask : -1;
    }

    /** The hitEnd/requireEnd contributions of a gate that HELD at
     *  {@code pos}: FINAL_END (plain {@code $}/{@code \Z}) anywhere sets
     *  both; ABS_END ({@code \z}) sets hitEnd only; END_TEXT ({@code (?m)$})
     *  and the word pair set both exactly at the region end (their
     *  past-end probe — java's {@code Dollar}/{@code Bound} tails). The
     *  grapheme boundary sets both at or after ITS end index, which java's
     *  {@code GraphemeBound} keys on transparency like its start index —
     *  except at that start index itself, where the node skips its whole
     *  branch chain (an empty input or region sets nothing). The gate's
     *  TRUTH still reads the anchor bases ({@link #graphBoundaryHolds});
     *  the flags are the node's own bookkeeping and follow java's. */
    private int heldEndGateBits(int mask, CharSequence input, int pos, int to, int bBase, int eBase, int wFrom, int wTo,
        int gBase, int gbO) {
        if (mask == 0) {
            return 0;
        }
        int bits = 0;
        if ((mask & Tnfa.FINAL_END) != 0) {
            bits |= PROBE_HIT_END | PROBE_REQUIRE_END;
        }
        if ((mask & Tnfa.ABS_END) != 0) {
            bits |= PROBE_HIT_END;
        }
        if (pos == eBase && (mask & Tnfa.END_TEXT) != 0) {
            bits |= PROBE_HIT_END | PROBE_REQUIRE_END;
        }
        if (pos == wTo && (mask & (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY)) != 0) {
            bits |= PROBE_HIT_END | PROBE_REQUIRE_END;
        }
        if (pos != wFrom && pos >= wTo && (mask & Tnfa.GRAPH_BOUNDARY) != 0) {
            bits |= PROBE_HIT_END | PROBE_REQUIRE_END;
        }
        return bits;
    }

    /**
     * The contributions of a gate merely EVALUATED at an end index —
     * java's backtracker flags a read past it whether or not the node
     * then holds:
     * <ul>
     * <li>a word gate: {@code Bound.check} sets both flags when its
     * right side reads past {@code endIndex} (the region end under
     * opaque bounds, the true text end under transparent) whether or
     * not the boundary holds (the failed {@code a\B} probe on
     * {@code "xa"} is the pinned shape);</li>
     * <li>{@code (?m)^}: java's {@code Caret}/{@code UnixCaret} refuse
     * the end index outright ("Perl does not match ^ at end of input
     * even after newline" — the region end under anchoring bounds, the
     * text end otherwise) and set hitEnd saying so ({@code (?m)^$9} over
     * an empty region at the text end: hitEnd, and its {@code $} never
     * runs).</li>
     * </ul>
     * With several gates in {@code mask} (no order to walk — see
     * {@link #failedGateBits}) the word gate counts only when the mask's
     * OTHER predicates passed: java evaluates the word pair only after
     * them (a {@code \A}-and-\b accept at the wrong position never runs
     * its {@code \b} — java's backtracker pruned the branch at the
     * {@code \A}).
     */
    private int evaluatedEndProbeBits(int mask, CharSequence input, int pos, int to, int bBase, int eBase, int wFrom,
        int wTo, int gBase, int gbO) {
        int bits = 0;
        if (pos == eBase && (mask & (Tnfa.BEGIN_TEXT | Tnfa.BEGIN_TEXT_UNIX)) != 0) {
            bits |= PROBE_HIT_END;
        }
        int wordPart = mask & (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY);
        if (wordPart == 0 || pos != wTo) {
            return bits;
        }
        int other = mask & ~(Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY);
        if (other != 0 && !maskSatisfiedRgn(input, pos, to, other, bBase, eBase, wFrom, wTo, gBase, gbO)) {
            return bits; // the branch was pruned before its word gate — java never read the pair
        }
        return bits | PROBE_HIT_END | PROBE_REQUIRE_END;
    }

    /**
     * Line-begin predicate for BEGIN_TEXT ({@code ^} under (?m)), the pos &gt; 0
     * half — {@code pos == 0} is handled by the callers. Axis-selected:
     * <ul>
     * <li>{@code \n}-only (UNIX_LINES set, the RE2 side): after any
     * {@code \n}, including the trailing one (subject to EMPTY_LAST_LINE).
     * <li>full java.util.regex set: after any terminator of the set, never
     * inside a {@code \r\n} pair, and — unless EMPTY_LAST_LINE is set —
     * never after the trailing terminator (JDK: {@code (?m)^} on
     * {@code "a\n"} matches at 0 only; on {@code "a\r\nb"} at 0 and 3).
     * </ul>
     */
    private boolean lineBegin(String s, int pos, int len) {
        char prev = s.charAt(pos - 1);
        if (!terminators.isUnit(prev)) {
            return false;
        }
        if (terminators.hasPair() && prev == terminators.pairLo() && pos < len
            && s.charAt(pos) == terminators.pairHi()) {
            return false; // interior of the two-unit terminator
        }
        return emptyLastLine || pos < len;
    }

    /** CharSequence twin of {@link #lineBegin(String, int, int)}. */
    private boolean lineBegin(CharSequence s, int pos, int len) {
        char prev = s.charAt(pos - 1);
        if (!terminators.isUnit(prev)) {
            return false;
        }
        if (terminators.hasPair() && prev == terminators.pairLo() && pos < len
            && s.charAt(pos) == terminators.pairHi()) {
            return false; // interior of the two-unit terminator
        }
        return emptyLastLine || pos < len;
    }

    /**
     * Line-end predicate for END_TEXT ({@code $} under (?m)), the pos &lt; len
     * half — {@code pos == len} is handled by the callers. Axis-selected:
     * before any {@code \n} (UNIX_LINES) or any terminator of the full set
     * minus {@code \r\n} interiors (JDK: {@code (?m)$} on {@code "a\r\nb"}
     * matches at 1 and 4, never at 2).
     */
    private boolean lineEnd(String s, int pos, int len) {
        char c = s.charAt(pos);
        if (!terminators.isUnit(c)) {
            return false;
        }
        return !(terminators.hasPair() && c == terminators.pairHi() && pos > 0
            && s.charAt(pos - 1) == terminators.pairLo());
    }

    /** CharSequence twin of {@link #lineEnd(String, int, int)}. */
    private boolean lineEnd(CharSequence s, int pos, int len) {
        char c = s.charAt(pos);
        if (!terminators.isUnit(c)) {
            return false;
        }
        return !(terminators.hasPair() && c == terminators.pairHi() && pos > 0
            && s.charAt(pos - 1) == terminators.pairLo());
    }

    /** The scoped (?d) unix family (docs/scoped-unix-lines.md): the
     *  line predicates over the \n-only set — no pair interior, no
     *  other units. */
    private boolean unixLineBegin(CharSequence s, int pos, int len) {
        return pos > 0 && s.charAt(pos - 1) == '\n' && (emptyLastLine || pos < len);
    }

    private boolean otherLineBegin(CharSequence s, int pos, int len) {
        char prev = s.charAt(pos - 1);
        if (!otherTerminators.isUnit(prev)) {
            return false;
        }
        if (otherTerminators.hasPair() && prev == otherTerminators.pairLo() && pos < len
            && s.charAt(pos) == otherTerminators.pairHi()) {
            return false;
        }
        return emptyLastLine || pos < len;
    }

    private boolean otherLineEnd(CharSequence s, int pos, int len) {
        char c = s.charAt(pos);
        if (!otherTerminators.isUnit(c)) {
            return false;
        }
        return !(otherTerminators.hasPair() && c == otherTerminators.pairHi() && pos > 0
            && s.charAt(pos - 1) == otherTerminators.pairLo());
    }

    private boolean otherFinalEnd(CharSequence s, int pos, int len) {
        if (pos == len) {
            return true;
        }
        if (!otherTerminators.isUnit(s.charAt(pos))) {
            return false;
        }
        for (int i = pos + 1; i < len; i++) {
            if (!otherTerminators.isUnit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean unixLineEnd(CharSequence s, int pos, int len) {
        return pos < len && s.charAt(pos) == '\n';
    }

    /** FINAL_END_UNIX: end of input, or immediately before the final
     *  \n run (probe: (?d)b$ rejects before \r and \r\n). */
    private boolean unixFinalEnd(CharSequence s, int pos, int len) {
        if (pos == len) {
            return true;
        }
        if (s.charAt(pos) != '\n') {
            return false;
        }
        for (int i = pos + 1; i < len; i++) {
            if (s.charAt(i) != '\n') {
                return false;
            }
        }
        return true;
    }

    /**
     * FINAL_END predicate (plain {@code $}, END_OF_TEXT_ONLY unset):
     * end of input, or immediately before the FINAL terminator run —
     * where a run is a lone terminator or one {@code \r\n} (JDK-exact:
     * {@code $} on {@code "a\n\n"} matches at 2 and 3; on
     * {@code "a\r\n"} at 1 and 3; under UNIX_LINES on {@code "a\r\n"}
     * at 2 and 3 — {@code \r} is then a plain char, so the interior
     * exclusion is off).
     */
    private boolean finalEnd(String s, int pos, int len) {
        if (pos == len) {
            return true;
        }
        if (pos > len) {
            return false;
        }
        char c = s.charAt(pos);
        if (!terminators.isUnit(c)) {
            return false;
        }
        if (terminators.hasPair() && c == terminators.pairHi() && pos > 0
            && s.charAt(pos - 1) == terminators.pairLo()) {
            return false; // interior of the final pair — the pairLo position owns it
        }
        if (terminators.hasPair() && c == terminators.pairLo()) {
            if (pos + 1 == len) {
                return true;
            }
            return s.charAt(pos + 1) == terminators.pairHi() && pos + 2 == len;
        }
        return pos + 1 == len; // every other unit
    }

    /** CharSequence twin of {@link #finalEnd(String, int, int)}. */
    private boolean finalEnd(CharSequence s, int pos, int len) {
        if (pos == len) {
            return true;
        }
        if (pos > len) {
            return false;
        }
        char c = s.charAt(pos);
        if (!terminators.isUnit(c)) {
            return false;
        }
        if (terminators.hasPair() && c == terminators.pairHi() && pos > 0
            && s.charAt(pos - 1) == terminators.pairLo()) {
            return false; // interior of the final pair — the pairLo position owns it
        }
        if (terminators.hasPair() && c == terminators.pairLo()) {
            if (pos + 1 == len) {
                return true;
            }
            return s.charAt(pos + 1) == terminators.pairHi() && pos + 2 == len;
        }
        return pos + 1 == len; // every other unit
    }

    /**
     * Fast-path eligibility of an artifact — the ONE predicate both engine
     * tiers consult so their fast paths cannot drift: not multiline,
     * pairwise-disjoint ranges, and no entry / accept / required mask
     * anywhere. The VM's instance {@link #fastPath} additionally requires
     * the eager ASCII dispatch tables; the ASM tier additionally applies
     * its inline-size budget (pickMode).
     *
     * <p>NOTE: per-mask final variants (stateFinalOpsByMask != null) do NOT
     * disqualify — the fast walks' fm branches handle them and match the
     * mask-aware walks exactly (suppressed-accept fall-through + posFlags
     * reset). A belt-and-braces exclusion here costs ~10x on anchored
     * matches() for φ-variant patterns (quick-bench info.anchored.asm).
     */
    public static boolean fastPathEligible(Tdfa tdfa) {
        if (tdfa.multiline || !RunnerTables.checkRangesDisjoint(tdfa)) {
            return false;
        }
        for (int mask : tdfa.stateEntryMask) {
            if (mask != 0) {
                return false;
            }
        }
        for (int mask : tdfa.stateAcceptMask) {
            if (mask != 0) {
                return false;
            }
        }
        for (int i = 4; i < tdfa.ranges.length; i += 5) {
            if (tdfa.ranges[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * True if the DFA qualifies for the no-masks fast path: eligible (see
     * {@link #fastPathEligible}) AND small enough for the eager ASCII
     * dispatch tables, which the fastPath methods dereference
     * unconditionally.
     */
    private boolean computeFastPath(Tdfa tdfa) {
        // Multi-valued walks carry a TagTree for their append ops; the fast
        // path's flat-table loop has no tree plumbing — the generic walks
        // serve multi-valued artifacts.
        return asciiTables && fastPathEligible(tdfa) && !tdfa.multiValued();
    }

    /**
     * RE2's isWordRune: ASCII word chars [_0-9A-Za-z].
     * When {@link #unicodeWordBoundary} is true, checks the Unicode {@code \w}
     * ranges (matching {@code java.util.regex} with {@code UNICODE_CHARACTER_CLASS}).
     * Both via the {@link #wordBits} BMP bitset — one array load.
     */
    private boolean isWordChar(char c) {
        return (wordBits[c >>> 6] >>> (c & 63) & 1L) != 0L;
    }

    /**
     * Binary-search the Unicode {@code \w} ranges by CODEPOINT. The ranges include
     * supplementary codepoints, so decoding a surrogate pair before calling this
     * recognises supplementary word characters (e.g. U+1D504 MATHEMATICAL FRAKTUR A).
     */
    private boolean isUnicodeWordCodepoint(int cp) {
        int[] wr = wordRanges;
        if (wr == null) {
            return false;
        }
        int lo = 0, hi = wr.length / 2 - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int rLo = wr[2 * mid], rHi = wr[2 * mid + 1];
            if (cp < rLo) {
                hi = mid - 1;
            } else if (cp > rHi) {
                lo = mid + 1;
            } else {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the character immediately BEFORE {@code pos} is a word character.
     * Under {@code (?u)} a supplementary letter's UTF-16 low surrogate at
     * {@code pos-1} is decoded with its high surrogate at {@code pos-2} first,
     * so boundaries adjacent to supplementary word chars are computed on the
     * full codepoint. In ASCII mode surrogate halves are simply non-word.
     */
    private boolean isWordBefore(CharSequence s, int pos, int wFrom) {
        if (pos <= wFrom) {
            return false;
        }
        char c = s.charAt(pos - 1);
        if (unicodeWordBoundary && c >= Character.MIN_LOW_SURROGATE && c <= Character.MAX_LOW_SURROGATE && pos >= 2) {
            char h = s.charAt(pos - 2);
            if (h >= Character.MIN_HIGH_SURROGATE && h <= Character.MAX_HIGH_SURROGATE) {
                return isUnicodeWordCodepoint(((h - 0xD800) << 10) + (c - 0xDC00) + 0x10000);
            }
        }
        // Order: the CONSTANT range test before the markBaseRule field
        // load — every ASCII non-word char (the common \b gate case) then
        // pays one register compare, not a heap load. Same answer: c below
        // 0x300 can never be a mark, lane or no lane.
        return isWordChar(c)
            || (c >= 0x300 && markBaseRule && isNonSpacingMark(c) && hasBaseCharacter(s, pos - 1, wFrom));
    }

    /**
     * Whether the character AT {@code pos} is a word character; a high surrogate
     * at {@code pos} paired with a low surrogate at {@code pos+1} is decoded to
     * the full codepoint under {@code (?u)}.
     */
    private boolean isWordAt(CharSequence s, int pos, int len, int wFrom) {
        if (pos >= len) {
            return false;
        }
        char c = s.charAt(pos);
        if (unicodeWordBoundary && c >= Character.MIN_HIGH_SURROGATE && c <= Character.MAX_HIGH_SURROGATE
            && pos + 1 < len) {
            char l = s.charAt(pos + 1);
            if (l >= Character.MIN_LOW_SURROGATE && l <= Character.MAX_LOW_SURROGATE) {
                return isUnicodeWordCodepoint(((c - 0xD800) << 10) + (l - 0xDC00) + 0x10000);
            }
        }
        // Same ordering rule as isWordBefore: constant range test first.
        return isWordChar(c) || (c >= 0x300 && markBaseRule && isNonSpacingMark(c) && hasBaseCharacter(s, pos, wFrom));
    }

    /**
     * Whether {@code c} is a NON-SPACING MARK — the one category java's
     * {@code Bound.check} counts as a word character when it has a base
     * character (the default word class; under {@code (?u)} java's WORD
     * predicate already includes every mark). Static, like the rule: no
     * artifact state.
     */
    private static boolean isNonSpacingMark(char c) {
        return Character.getType(c) == Character.NON_SPACING_MARK;
    }

    /**
     * The emitted ASCII word checks' mark fallback: whether the unit at
     * {@code from} is a NON-SPACING MARK with a base character (java's
     * {@code Bound} rule — see {@link #hasBaseCharacter}). The inlined
     * fast paths call it with the window start 0 they run under.
     */
    @EmittedSurface // emitted ASCII word checks call it by name
    public static boolean markWithBase(CharSequence s, int from, int wFrom) {
        char c = s.charAt(from);
        return c >= 0x300 && Character.getType(c) == Character.NON_SPACING_MARK && hasBaseCharacter(s, from, wFrom);
    }

    /**
     * java's {@code Bound} base-character scan, mirrored: a mark at
     * {@code from} is word-like when a letter-or-digit stands at or before
     * it over marks — reading codepoints INDEX-WISE from {@code from} down
     * to the read window's start {@code wFrom} (the region head under
     * opaque bounds, 0 under transparent — java's own choice of index),
     * exactly as the JDK's {@code hasBaseCharacter} walks it. A
     * supplementary mark reads its low half at the second step and dies
     * there — the JDK's quirk, kept: a mark past the BMP never has a
     * base.
     */
    private static boolean hasBaseCharacter(CharSequence s, int from, int wFrom) {
        for (int x = from; x >= wFrom; x--) {
            int ch = Character.codePointAt(s, x);
            if (Character.isLetterOrDigit(ch)) {
                return true;
            }
            if (Character.getType(ch) != Character.NON_SPACING_MARK) {
                return false;
            }
        }
        return false;
    }

    /**
     * Which branch of the search ladder served one public entry call.
     */
    public enum Strategy {
        LITERAL, // literalNeedle -> String.indexOf
        PREFIX, // required literal chain -> indexOf candidate walks
        CAND_SCAN, // first-char-set bit scan + exact walks (short input)
        EXACT_FROM, // one exact walk from the requested start
        ORIGIN_SIM, // budgeted origin-tracking multi-state simulation
        RAW_SCAN, // unmemoized live-set simulation (the former TRIGGER rung's kill-point scan; its memo is deleted)
        WALK_RESTART, // defensive per-start restart loop
        ANCHORED_FAST, // flat-table anchored loop (fastPath)
        ANCHORED, // generic anchored walk
        GENERIC // CharSequence (non-String) fallback
    }

    // ===== streaming input (docs/streaming-input.md) =====
    //
    // The streaming driver: leftmost-first search over a chunk-fed
    // window, carried across pulls, without materializing the input.
    // The protocol is the String ladder's definitive semantics made
    // resumable — the walk (extractFrom's machine) runs until it
    // confirms, dies, or pends at the open frontier; all mutable state
    // rides the StreamMatcher carrier (the per-call carrier of
    // docs/runner-immutability.md — the runner stays frozen). The
    // pending rule is the whole soundness argument: every position
    // predicate this engine evaluates reads at most the units around
    // `pos` and compares `pos` with the end (see positionFlags /
    // maskSatisfied), so at pos < frontier the window-local answers are
    // provably identical to the true-EOF answers, and only
    // frontier-touching evaluations pend (streamMaskSatisfied /
    // streamPositionFlags encode exactly that; a lone high surrogate at
    // the frontier pends because its pair-completing unit decides both
    // the decode and the word flags). The literal-needle rung and the
    // first-char-set candidate gate serve their shapes; the kill-point
    // simulation runs once per epoch at EOF — mid-stream the leftmost
    // pending walk blocks candidate enumeration, so no bound is needed
    // before then. Answers are identical to the String surface over the
    // growing prefix; the chunk-split differential battery pins it.

    /**
     * A streaming matcher over {@code source} (see
     * {@code docs/streaming-input.md}): leftmost-first search over
     * chunked input, absolute stream offsets, one matcher per stream.
     * Linked by name from the generated classes' {@code StreamEngine}
     * implementation — both tiers serve streaming through this one
     * driver, so their answers are identical by construction.
     */
    @EmittedSurface
    @Override
    public StreamMatcher streamingMatcher(ChunkSource source) {
        return new StreamMatcher(this, source);
    }

    /** Advance the stream's search to the next confirmed match (the driver). */
    boolean streamAdvance(StreamMatcher m) {
        if (m.done) {
            return false;
        }
        if (literalNeedle != null) {
            return streamLiteralAdvance(m);
        }
        for (;;) {
            if (m.walkActive) {
                int st = streamWalkRun(m);
                if (st == SW_PENDING) {
                    m.fill();
                    continue;
                }
                MatchResult r = st == SW_CONFIRMED ? streamResult(m) : null;
                if (r != null) {
                    m.report(r);
                    return true;
                }
                m.walkActive = false;
                m.from = Math.max(m.from, m.walkStart + 1);
                continue;
            }
            int f = m.length();
            if (m.atEof()) {
                if (m.from > f) {
                    m.done = true;
                    return false;
                }
                if (!m.eofScanned) {
                    // EOF endgame: the kill-point simulation bounds the
                    // restart enumeration (its String-ladder role) and
                    // answers the no-match verdict in one linear pass.
                    m.eofScanned = true;
                    int w = streamEofScan(m);
                    if (w < 0) {
                        m.done = true;
                        return false;
                    }
                    if (w > m.from) {
                        m.from = w;
                    }
                }
            } else if (m.from > f) {
                m.fill(); // zero-width advance past the frontier: wait for the next position
                continue;
            }
            if (absBeginBound && m.from > 0) {
                // Every walk past 0 crosses an \A gate and dies —
                // restartExtract's bound, one check instead of n walks.
                m.done = true;
                return false;
            }
            int cand = streamCandidate(m);
            if (cand < 0) {
                if (m.atEof()) {
                    m.done = true;
                    return false;
                }
                m.fill();
                continue;
            }
            int entryReq = stateEntryMask[startState];
            if (entryReq != 0) {
                int r = streamMaskSatisfied(m, cand, entryReq);
                if (r == SME_PEND) {
                    m.fill();
                    continue;
                }
                if (r == SME_NO) {
                    m.from = cand + 1;
                    continue;
                }
            }
            m.startWalk(cand, regSize, multi);
        }
    }

    /**
     * Next candidate start: the epoch's origin is tried as-is (the find()
     * from-position discipline); enumeration past it takes the
     * first-char-set gate (when the start state cannot accept) and the
     * surrogate-pair interior skip. The frontier itself is always a
     * candidate — the empty-match potential at end of input.
     */
    private int streamCandidate(StreamMatcher m) {
        final int f = m.length();
        int p = m.from;
        if (p > f) {
            return -1;
        }
        if (p == m.epochFrom) {
            return p;
        }
        final long[] sb = this.startBits;
        while (p < f) {
            char c = m.charAt(p);
            if (sb != null && (sb[c >>> 6] >>> (c & 63) & 1L) == 0L) {
                p++;
                continue;
            }
            if (scanSkipsPairs && Alphabet.pairInterior(m, p)) {
                p++;
                continue;
            }
            break;
        }
        return p;
    }

    /**
     * Run the active walk to an outcome — extractFrom's transition
     * machinery (flat dispatch / wide index / binary search with
     * most-specific-mask ownership, eager final ops, the stop table)
     * over the window, resumable: every suspension point is a pending
     * rule violation, and {@code walkAcceptDone} carries the one record
     * that can complete before a pending stop decision, so a resumed
     * walk skips the record and re-decides the stop. Transition phases
     * suspend only before any mutation (ops, state, position), so
     * re-entry recomputes them deterministically.
     */
    private int streamWalkRun(StreamMatcher m) {
        final int[] sm = this.stateMeta;
        final int[] rg = this.ranges;
        final int[] op = this.ops;
        for (;;) {
            final int f = m.length();
            final boolean eof = m.atEof();
            final int pos = m.walkPos;
            final int state = m.walkState;
            final int[] regs = m.walkRegs; // null iff regSize == 0
            final TagTree tree = m.walkTree; // non-null iff multi

            if (!m.walkAcceptDone) {
                m.walkAcceptDone = true;
                if ((sm[state] & 1) != 0) {
                    final int[] fm = this.finalOpsByMask;
                    if (fm != null) {
                        if (m.walkPosFlags < 0) {
                            int pf = streamPositionFlags(m, pos);
                            if (pf == SPF_PEND) {
                                m.walkAcceptDone = false;
                                return SW_PENDING;
                            }
                            m.walkPosFlags = pf;
                        }
                        int cell = fm[state * posCells + m.walkPosFlags];
                        if (cell >= 0) {
                            m.walkLastAccept = pos;
                            m.walkHaveAccept = true;
                            if (regs != null && cell != 0) {
                                applyOps(op, cell, regs, pos, tree);
                            }
                        }
                    } else if (stateAcceptMask[state] == 0) {
                        m.walkLastAccept = pos;
                        m.walkHaveAccept = true;
                        if (regs != null) {
                            applyFinalOps(state, regs, pos, tree);
                        }
                    } else {
                        int acceptMask = stateAcceptMask[state];
                        if (m.walkPosFlags < 0) {
                            int pf = streamPositionFlags(m, pos);
                            if (pf == SPF_PEND) {
                                m.walkAcceptDone = false;
                                return SW_PENDING;
                            }
                            m.walkPosFlags = pf;
                        }
                        if ((m.walkPosFlags & acceptMask) == acceptMask) {
                            m.walkLastAccept = pos;
                            m.walkHaveAccept = true;
                            if (regs != null) {
                                applyFinalOps(state, regs, pos, tree);
                            }
                        }
                    }
                }
            }
            // Stop-on-accept for a record at THIS position: uniform tables
            // need no flags; the lazy flags here may pend (resume skips the
            // record above — walkAcceptDone — and re-decides the stop).
            if (m.walkHaveAccept && m.walkLastAccept == pos && !longestMatch) {
                if (stopMaskUniform == null && m.walkPosFlags < 0) {
                    int pf = streamPositionFlags(m, pos);
                    if (pf == SPF_PEND) {
                        return SW_PENDING;
                    }
                    m.walkPosFlags = pf;
                }
                if (stopNow(state, m.walkPosFlags)) {
                    return SW_CONFIRMED;
                }
            }
            if (pos >= f) {
                if (eof) {
                    return m.walkHaveAccept ? SW_CONFIRMED : SW_DIED;
                }
                return SW_PENDING;
            }
            char cu = m.charAt(pos);
            if (!eof && cu >= Character.MIN_HIGH_SURROGATE && cu <= Character.MAX_HIGH_SURROGATE && pos + 1 >= f) {
                return SW_PENDING; // pair-completing unit at the frontier
            }
            int c = Alphabet.decode(m, pos, f);
            int base = stateBase[state];
            int count = (sm[state] >>> 1) & 0xFFFF;
            int chosen = -1, chosenTarget = 0;
            int ri;
            if (asciiRangeFlat != null && c < latinLimit) {
                // Disjoint ranges: the flat table is exact (see extractFrom).
                ri = asciiRangeFlat[state * latinLimit + c];
            } else if (wide != null) {
                ri = wideRangeIndex(state, c);
            } else {
                ri = Integer.MIN_VALUE;
            }
            if (ri == Integer.MIN_VALUE) {
                // Binary search rightmost entry with lo <= c, walk back over
                // containing entries; the MOST SPECIFIC satisfied mask owns
                // the step (see extractFrom).
                int rlo = 0, rhi = count - 1, anchor = -1;
                while (rlo <= rhi) {
                    int mid = (rlo + rhi) >>> 1;
                    if (rg[(base + mid) * 5] <= c) {
                        anchor = mid;
                        rlo = mid + 1;
                    } else {
                        rhi = mid - 1;
                    }
                }
                int best = -1, bestSpec = -1;
                for (int i = anchor; i >= 0 && rhp[base + i] >= c; i--) {
                    int o = (base + i) * 5;
                    if (c <= rg[o + 1]) {
                        int requiredMask = rg[o + 4];
                        if (requiredMask != 0) {
                            if (m.walkPosFlags < 0) {
                                int pf = streamPositionFlags(m, pos);
                                if (pf == SPF_PEND) {
                                    return SW_PENDING;
                                }
                                m.walkPosFlags = pf;
                            }
                            if ((m.walkPosFlags & requiredMask) != requiredMask) {
                                continue;
                            }
                        }
                        int spec = Integer.bitCount(requiredMask);
                        if (spec >= bestSpec) {
                            best = i;
                            bestSpec = spec;
                        } // >= : lower index wins ties
                    }
                }
                if (best >= 0) {
                    int o = (base + best) * 5;
                    int target = rg[o + 2];
                    if (target < 0) {
                        // Dead marker of the owning context: no continuation
                        // under this posFlags — a recorded accept still reports.
                        return m.walkHaveAccept ? SW_CONFIRMED : SW_DIED;
                    }
                    chosen = o;
                    chosenTarget = target;
                }
            } else if (ri >= 0) {
                int o = (base + ri) * 5;
                int target = rg[o + 2];
                if (target >= 0) {
                    int requiredMask = rg[o + 4];
                    boolean ok = requiredMask == 0;
                    if (!ok) {
                        if (m.walkPosFlags < 0) {
                            int pf = streamPositionFlags(m, pos);
                            if (pf == SPF_PEND) {
                                return SW_PENDING;
                            }
                            m.walkPosFlags = pf;
                        }
                        ok = (m.walkPosFlags & requiredMask) == requiredMask;
                    }
                    if (ok) {
                        chosen = o;
                        chosenTarget = target;
                    }
                }
            }
            if (chosen < 0) {
                return m.walkHaveAccept ? SW_CONFIRMED : SW_DIED;
            }
            // Target entry mask is evaluated before the transition's ops run
            // (a mask-failing transition is never taken — see extractFrom).
            int width = c > 0xFFFF ? 2 : 1;
            int entryReqNext = stateEntryMask[chosenTarget];
            if (entryReqNext != 0) {
                int r = streamMaskSatisfied(m, pos + width, entryReqNext);
                if (r == SME_PEND) {
                    return SW_PENDING;
                }
                if (r == SME_NO) {
                    return m.walkHaveAccept ? SW_CONFIRMED : SW_DIED;
                }
            }
            if (regs != null) {
                int opsOff = rg[chosen + 3];
                if (opsOff != 0) {
                    applyOps(op, opsOff, regs, pos, tree);
                }
            }
            m.walkState = chosenTarget;
            m.walkPos = pos + width;
            m.walkAcceptDone = false;
            m.walkPosFlags = -1;
        }
    }

    /** Build the confirmed match's result snapshot (the match() shape). */
    private MatchResult streamResult(StreamMatcher m) {
        int[] r = m.walkRegs == null ? new int[0] : m.walkRegs.clone();
        if (tdfa.fixedBase != null) {
            MatchResult.reconstructFixed(r, tdfa.finalRegBase, tdfa.fixedBase, tdfa.fixedOffset);
        }
        return new MatchResult(r, tdfa.finalRegBase, tdfa.groupCount, m.walkStart, m.walkLastAccept,
            multi ? m.walkTree.snapshot() : null);
    }

    /**
     * The literal-needle rung: every match is one whole-needle occurrence
     * (no captures, no masks — see RunnerTables.detectLiteralNeedle), so
     * the scan keeps only the needle-length tail at the frontier. Guards
     * mirror {@link RunnerTables#literalIndexOf}: a hit whose last unit is
     * a high surrogate ending exactly at the frontier is HELD (the
     * completing unit decides it), a hit ending on a pair's high half is
     * rejected, and codepoint-boundary lanes skip pair-interior starts
     * past the epoch origin.
     */
    private boolean streamLiteralAdvance(StreamMatcher m) {
        final String needle = this.literalNeedle;
        final int nlen = needle.length();
        for (;;) {
            final int f = m.length();
            while (m.scanPos + nlen <= f) {
                int p = m.scanPos;
                if (windowMatches(m, p, needle)) {
                    char last = m.charAt(p + nlen - 1);
                    if (last >= Character.MIN_HIGH_SURROGATE && last <= Character.MAX_HIGH_SURROGATE && p + nlen == f
                        && !m.atEof()) {
                        break; // held: the completing unit is at the frontier
                    }
                    boolean pairHalf = false;
                    if (p + nlen < f) {
                        char after = m.charAt(p + nlen);
                        pairHalf = last >= Character.MIN_HIGH_SURROGATE && last <= Character.MAX_HIGH_SURROGATE
                            && after >= Character.MIN_LOW_SURROGATE && after <= Character.MAX_LOW_SURROGATE;
                    }
                    if (!pairHalf && !(scanSkipsPairs && p > m.epochFrom && Alphabet.pairInterior(m, p))) {
                        int end = p + nlen;
                        m.scanPos = end;
                        m.report(new MatchResult(new int[0], tdfa.finalRegBase, tdfa.groupCount, p, end));
                        return true;
                    }
                }
                m.scanPos = p + 1;
            }
            if (m.atEof()) {
                m.done = true;
                return false;
            }
            m.compactTo(Math.max(m.scanPos - 1, 0)); // the scan's tail: bounded window, needle-length at most
            m.fill();
        }
    }

    private static boolean windowMatches(StreamMatcher m, int p, String needle) {
        for (int i = 0; i < needle.length(); i++) {
            if (m.charAt(p + i) != needle.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * The EOF endgame bound: rawScan's kill-point simulation over the
     * final window (unit-semantics seeds when the lane steps units).
     * At EOF every position predicate is exact, so this is the String
     * ladder's trigger rung verbatim: window start W — every
     * configuration alive before W is dead — or -1 = no match at all.
     */
    private int streamEofScan(StreamMatcher m) {
        final int nwords = stateWords;
        final MatchScratch sc = m.scratch;
        int[] live = sc.takeLive(nwords);
        int[] next = sc.takeNext(nwords);
        Arrays.fill(live, 0, nwords, 0);
        live[startState >>> 5] |= 1 << (startState & 31);
        final int ss = startState;
        final int ssMask = 1 << (ss & 31);
        final boolean unitSeeds = !scanSkipsPairs;
        final int from = m.from;
        final int to = m.length();
        int w = from;
        int[] pf = {-1};
        for (int pos = from; pos <= to; pos++) {
            pf[0] = -1;
            if (streamAcceptLive(m, pos, to, live, pf)) {
                return w;
            }
            if (pos == to) {
                break;
            }
            int c = Alphabet.decode(m, pos, to);
            int adv = Alphabet.width(c);
            Arrays.fill(next, 0, nwords, 0);
            boolean empty = true;
            for (int wd = 0; wd < nwords; wd++) {
                int bits = live[wd];
                while (bits != 0) {
                    int bit = Integer.numberOfTrailingZeros(bits);
                    bits &= bits - 1;
                    if (streamScanStep(m, (wd << 5) + bit, c, pos, to, next)) {
                        empty = false;
                    }
                }
            }
            if (unitSeeds && adv == 2) {
                // Interior-unit seeds (see unitRawScan): the empty-match probe
                // at the pair's low unit, then its start-state targets merged.
                if ((stateMeta[startState] & 1) != 0) {
                    pf[0] = -1;
                    if (streamAcceptStateLive(m, pos + 1, to, startState, pf)) {
                        return w;
                    }
                }
                if (streamScanStep(m, startState, m.charAt(pos + 1), pos + 1, to, next)) {
                    empty = false;
                }
            }
            next[ss >>> 5] |= ssMask;
            if (empty) {
                w = pos + adv;
            }
            int[] tmp = live;
            live = next;
            next = tmp;
            if (adv == 2) {
                pos++;
            }
        }
        return -1;
    }

    /** CharSequence twin of {@link #acceptLive} over the streaming window. */
    private boolean streamAcceptLive(StreamMatcher m, int pos, int to, int[] live, int[] flags) {
        final int[] ab = acceptBits;
        if (maskedAcceptStates == null) {
            for (int wd = 0; wd < stateWords; wd++) {
                if ((live[wd] & ab[wd]) != 0) {
                    return true;
                }
            }
            return false;
        }
        for (int wd = 0; wd < stateWords; wd++) {
            int both = live[wd] & ab[wd];
            while (both != 0) {
                int bit = Integer.numberOfTrailingZeros(both);
                both &= both - 1;
                if (streamAcceptStateLive(m, pos, to, (wd << 5) + bit, flags)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** CharSequence twin of {@link #acceptStateLive} (the EOF scan's gates are exact). */
    private boolean streamAcceptStateLive(StreamMatcher m, int pos, int to, int s, int[] flags) {
        final int[] sam = stateAcceptMask;
        final int[] fm = this.finalOpsByMask;
        int gate = fm != null ? -1 : (sam == null ? 0 : sam[s]);
        if (gate == 0) {
            return true;
        }
        if (gate < 0) {
            if (flags[0] < 0) {
                flags[0] = positionFlagsCS(m, pos, to);
            }
            return fm[s * posCells + flags[0]] >= 0;
        }
        return maskSatisfiedCS(m, pos, to, gate);
    }

    /** CharSequence twin of {@link #scanStep} over the streaming window. */
    private boolean streamScanStep(StreamMatcher m, int s, int c, int pos, int to, int[] next) {
        final int[] rg = this.ranges;
        final WideDispatch wd = this.wide;
        int ri = wd != null ? wd.rangeIndex(s, c) : WideDispatch.NONE;
        if (ri != WideDispatch.NONE) {
            if (ri < 0) {
                return false;
            }
            int mo = (stateBase[s] + ri) * 5;
            int t = rg[mo + 2];
            if (t >= 0 && (!rangeMaskGates || maskSatisfiedCS(m, pos, to, rg[mo + 4]))) {
                next[t >>> 5] |= 1 << (t & 31);
                return true;
            }
            return false;
        }
        boolean fired = false;
        int base = stateBase[s];
        int count = (stateMeta[s] >>> 1) & 0xFFFF;
        int rlo = 0, rhi = count - 1, anchor = -1;
        while (rlo <= rhi) {
            int mid = (rlo + rhi) >>> 1;
            if (rg[(base + mid) * 5] <= c) {
                anchor = mid;
                rlo = mid + 1;
            } else {
                rhi = mid - 1;
            }
        }
        for (int i = anchor; i >= 0 && rhp[base + i] >= c; i--) {
            int mo = (base + i) * 5;
            if (c <= rg[mo + 1]) {
                int t = rg[mo + 2];
                if (t >= 0 && (!rangeMaskGates || maskSatisfiedCS(m, pos, to, rg[mo + 4]))) {
                    next[t >>> 5] |= 1 << (t & 31);
                    fired = true;
                }
            }
        }
        return fired;
    }

    /**
     * {@link #maskSatisfiedCS} for an open frontier: {@link #SME_PEND}
     * when the answer could change with the next chunk — an evaluation at
     * the frontier itself, a final-terminator run touching the frontier
     * (locally true, really maybe-false), or a word probe at a high
     * surrogate whose completing unit is unknown. Everything else is
     * decided: the predicates read at most the units around {@code pos},
     * all inside the window.
     */
    private int streamMaskSatisfied(StreamMatcher m, int pos, int mask) {
        if (!m.atEof()) {
            int f = m.length();
            if (pos >= f) {
                return SME_PEND;
            }
            if ((mask & Tnfa.FINAL_END) != 0 && finalEnd(m, pos, f)) {
                return SME_PEND;
            }
            if (unicodeWordBoundary && (mask & (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY)) != 0 && pos == f - 1) {
                char c = m.charAt(pos);
                if (c >= Character.MIN_HIGH_SURROGATE && c <= Character.MAX_HIGH_SURROGATE) {
                    return SME_PEND;
                }
            }
        }
        return maskSatisfiedCS(m, pos, m.length(), mask) ? SME_YES : SME_NO;
    }

    /**
     * {@link #positionFlagsCS} for an open frontier: {@link #SPF_PEND}
     * when any axis the artifact's tables consult is undecidable — the
     * same three cases as {@link #streamMaskSatisfied}, restricted to
     * {@link #needsFinalEnd} / {@link #needsWordFlags}.
     */
    private int streamPositionFlags(StreamMatcher m, int pos) {
        if (!m.atEof()) {
            int f = m.length();
            if (pos >= f) {
                return SPF_PEND;
            }
            if (needsFinalEnd && finalEnd(m, pos, f)) {
                return SPF_PEND;
            }
            if (needsWordFlags && unicodeWordBoundary && pos == f - 1) {
                char c = m.charAt(pos);
                if (c >= Character.MIN_HIGH_SURROGATE && c <= Character.MAX_HIGH_SURROGATE) {
                    return SPF_PEND;
                }
            }
        }
        return positionFlagsCS(m, pos, m.length());
    }

    /**
     * A required literal chain's search needle (see {@link
     * RunnerTables#detectPrefixChain}): every match of the compiled DFA
     * contains {@link #needle} at exactly {@link #offset} UTF-16 units
     * from the match start, so {@code String.indexOf(needle)} enumerates
     * exactly the possible match starts — each hit walks at {@code hit -
     * offset} under the exact walk. {@code offset} is non-zero only on
     * fold-aware chains, where case-fold or class steps (one unit wide
     * each) precede the case-stable needle run.
     */
    public static final class PrefixChain {

        /** Needle text, exactly as it must occur in every match; never empty. */
        public final String needle;

        /** Units between the match start and the needle's first unit. */
        public final int offset;

        PrefixChain(String needle, int offset) {
            this.needle = needle;
            this.offset = offset;
        }
    }

    // ===== per-call scratch (hot-path allocation removal) =====
    //
    // Scratch buffers live on the caller's MatchScratch carrier — the re2j /
    // java.util.regex shape: the stateful Matcher owns its buffers for its
    // lifetime and passes them down the ladder, so a runner stays immutable
    // and shareable across threads (re2j semantics: Pattern thread-safe,
    // Matcher not) with no match-path ThreadLocal: nothing is retained past
    // the last live Matcher, and virtual threads don't pay a Scratch +
    // ThreadLocal entry each. Callers without a Matcher (direct engine use)
    // get a fresh carrier per top-level call — within-call pooling is
    // preserved either way. Sizes are re-validated on every take; one
    // carrier grows to the largest need seen and is collected with its
    // matcher. This eliminates the 4 sim allocations per find()/match()
    // (O(stateWords + stateCount) each — significant for dictionary-scale
    // DFAs) and the regs[] allocation on failed single-start walks;
    // successful walks still clone regs into the returned MatchHolder (it
    // escapes the runner). regs is also the pool behind the ASM tier's walk
    // leaves ({@link #takeRegs}) — removing the pool measured ~43 % slower
    // on the dense extract-restart scan (asmFindAllDense), so it stays.
    //
    // No nested aliasing: a holder of pooled regs never calls another taker
    // while reading its own [0, regSize) window — the one re-entry
    // (tryStartFast → extractFrom on a non-ASCII char) returns the callee's
    // result immediately, and every taker refills [0, n) before use.
    //
    // The one remaining static, TRACE_BUF (strategy tracing), is only
    // populated when -Dtdfa.trace.strategy is enabled (a test instrument):
    // its ThreadLocal entry allocates on the first traced call, never on
    // normal matching paths.
}
