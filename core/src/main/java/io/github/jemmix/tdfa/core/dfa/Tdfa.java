package io.github.jemmix.tdfa.core.dfa;

import io.github.jemmix.tdfa.core.ast.GraphemeTables;
import io.github.jemmix.tdfa.core.determinize.Determinizer;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

/**
 * Borsotti-Trofimovich 2022 TDFA(1): lookahead-TDFA with register indirection.
 * <p>
 * Faithful implementation of paper Algorithm 3 (determinization):
 * - epsilon_closure(B): DFS over ε-paths in priority order, recording tag sequences in l.
 * - step_on_symbol(s, a): follows symbol transitions; old l becomes new h.
 * - transition_regops: allocates one register per (tag, RHS) and emits SET_POS / SET_NIL.
 * - add_state: dedupe by (NFA states, lookahead tags, register vectors). {@code map}+topo_sort
 * is the paper's optimization for further state reduction; deferred.
 * - final_regops: emits final-register SET/COPY ops for the accepting quasi-transition.
 * <p>
 * Single-valued tags by default (sufficient for j.u.r-style capturing
 * groups); multi-valued compiles (BT22 &sect;3.1, every tag carries its full
 * offset sequence under repetition) additionally emit
 * {@link #OP_APPEND_POS} ops and are flagged
 * {@link #multiValued()}.
 * <p>
 * Alphabet: equivalence-class partitioned. Each DFA state stores sorted (lo, hi, target, ops)
 * ranges; runtime does binary search. Collapses 65K chars to a handful of ranges per state
 * (RE2-style byte-class partitioning).
 */
public final class Tdfa {
    /**
     * Sentinel for "don't stop on accept" — distinct from 0 (= stop).
     */
    public static final int NEVER_STOP = 0x40; // sentinel bit above all real assertion bits (1|2|4|8|16|32)

    public static final int OP_SET_POS = 1;
    public static final int OP_SET_NIL = 2;
    public static final int OP_COPY = 3;
    /**
     * Multi-valued append (BT22 §3.1): {@code regs[dst] = tree.append(regs[src], pos)}
     * — the current position joins the offset sequence held in the per-match
     * {@link io.github.jemmix.tdfa.core.engine.TagTree}. Only positive
     * assignments append (the engine's re2j capture contract keeps a value
     * once set; there is no nil append). The first append of a chain copies
     * from its source register, so re-running a block recomputes (never
     * double-appends to) the destination sequence — φ idempotence.
     */
    public static final int OP_APPEND_POS = 4;
    public static final int OP_END = 0; // terminator for op blocks
    final int tagCount;
    final int groupCount;
    /**
     * Unmodifiable name&rarr;index map for named capturing groups (from the source pattern).
     */
    final Map<String, Integer> namedGroups;

    final int registerCount;
    /**
     * Offset of the final-register block within the runtime register file. Working
     * registers occupy {@code [0..finalRegBase-1]}; final registers (one per tag,
     * holding the match-end tag offsets read by {@link io.github.jemmix.tdfa.core.engine.MatchResult})
     * occupy {@code [finalRegBase..finalRegBase+tagCount-1]}. Defaults to
     * {@code tagCount} (the pre-optimization layout); may be smaller after BT22 §6.3
     * register optimizations consolidate the working space.
     */
    final int finalRegBase;

    final int startState;
    final int stateCount;
    /**
     * Bit mask of zero-width assertions required to ENTER this state. Checked at the
     * position where the state is entered — per-state and precise, not a
     * pattern-level summary.
     * bit 1 = BEGIN_TEXT, bit 2 = END_TEXT, bit 4 = WORD_BOUNDARY, bit 8 = NO_WORD_BOUNDARY,
     * bit 16 = ABS_BEGIN (\A), bit 32 = ABS_END (\z), bit 64 = FINAL_END (JUR plain-$;
     * only compiles whose posFlagCells is 128 can carry it)
     */
    final int[] stateEntryMask;
    /**
     * Cells per state in the posFlags-indexed tables ({@link #stopOnAcceptMask},
     * {@link #stateFinalOpsByMask}): 64, or 128 when the compile's NFA gates
     * any edge on {@link Tnfa#FINAL_END} (the plain-{@code $} bit, the
     * END_OF_TEXT_ONLY-unset reading). Artifacts of the set side are
     * always 64 — the bit never appears there.
     */
    final int posFlagCells;
    /**
     * Bit mask required to declare a match in this (accepting) state. Subset of
     * {@link #stateEntryMask} — per-state and precise, not a pattern-level summary.
     */
    final int[] stateAcceptMask;
    /**
     * Mask required to take the start state at all — used to limit find() start positions.
     */
    final int startStateEntryMask;
    /**
     * True iff this TDFA was compiled for leftmost-longest semantics
     * (re2j {@code LONGEST_MATCH}): the runner keeps stepping past accepts to
     * find the longest match. False means Perl leftmost-first — the runner
     * stops at the first accept on the highest-priority path.
     */
    final boolean longestMatch;
    /**
     * Pike-cut hazard flag, meaningful only for pruned Perl-mode compiles
     * ({@link Determinizer#compile(Tnfa, boolean)}): true iff the compile-time pike
     * cut deleted a steppable continuation below an alive accept under
     * some position-flags — the exact condition under which a whole-input
     * walk on this artifact could miss accepts ((a|ab) on {@code "ab"}:
     * the {@code b}-continuation sits below the accept and is cut). When
     * false, every cut removed only non-steppable configs and this
     * artifact is identical to the cut-free build, so whole walks on it
     * are exact. Always false for POSIX and cut-free
     * ({@linkplain Determinizer#compileUnpruned unpruned}) compiles.
     */
    final boolean pikeCutMatters;

    /**
     * The partial-whole side table (the "one artifact for find() AND
     * matches()" form): null when the compile's pike cut never fired on
     * any state (or the side was abandoned over budget). When non-null,
     * states listed in {@link #wholeBase} carry their UNCUT
     * whole-walk relation here (5-int entries like {@link #ranges}: the
     * cut contexts' uncut targets; uncut contexts mirror {@link #ranges}
     * — the whole relation of a state without a list IS {@code ranges}),
     * so whole-input walks on the PRUNED artifact are exact without a
     * second determinization. The bounded side exploration that records
     * it runs inside the pruned compile; on exhaustion it is abandoned
     * and the facade rejects the compile ({@link #wholeWalkExact()}
     * reports false).
     */
    final int[] wholeRanges;
    /**
     * [state] → base index into {@link #wholeRanges}, or -1 (whole walks
     * dispatch on {@link #ranges} for that state). Null iff no side table.
     */
    final int[] wholeBase;
    /**
     * [state] → entry count in {@link #wholeRanges}. Null iff no side table.
     */
    final int[] wholeCount;
    /**
     * Per-entry running max of hi within each whole-side state, exactly
     * {@link #entryHiPrefix}'s layout over {@link #wholeRanges}. Null iff
     * no side table.
     */
    final int[] wholeHiPrefix;
    /**
     * True iff the side table completed (its bounded exploration never
     * exhausted): with {@link #wholeRanges} present, whole-input walks on
     * this artifact are exact even though {@link #pikeCutMatters} may be
     * true. See {@link #wholeWalkExact()}.
     */
    final boolean wholeSideComplete;

    /**
     * E9 (docs/fuzz-jur-2026-11-25.md): per-entry silencing flags, parallel
     * to {@link #ranges} (one byte per 5-int entry; bit 0 set = the atom's
     * own transition — every config that steps there is mid-cluster for a
     * {@code \X}, so java's capped scan never reads past the region end on
     * it — the flag probes skip it). Null when the pattern has no
     * {@code \X}. Probe-only: the matching walks never consult it.
     */
    final byte[] rangeSil;
    /**
     * E9: the same flags over {@link #wholeRanges}. Null when no
     * {@code \X} or no side table. For states without a whole list, the
     * whole walk dispatches on {@link #ranges} and reads {@link #rangeSil}.
     */
    final byte[] wholeRangeSil;

    final boolean multiline;
    /**
     * The compile's {@link Semantics}, forwarded from the
     * {@link Tnfa} like the mode booleans above — the artifact's
     * frozen interpretation policy, read by the ASM backend at emit
     * time and by the runner. See {@link Semantics} for the axis
     * set, polarity, and membership rule.
     */
    final Semantics semantics;
    /**
     * java.util.regex's {@code hasSupplementary(pattern)} — the
     * StartS/Start selection (see {@code Parser#hasSupplementaryStarts}
     * for the exact flip rules), frozen from the {@link Tnfa}. The
     * runner ORs it into its candidate-scan pivot beside the
     * CODEPOINT_BOUNDARIES axis: an axis-unset compile whose pattern flipped
     * the fact scans codepoint-aligned starts exactly like java's
     * StartS (pair interiors are never candidates after the first try);
     * an unflipped JUR pattern keeps unit-wise candidate enumeration
     * (java's plain Start).
     */
    final boolean hasSupplementaryStarts;

    /** java's {@code matchRoot instanceof Begin} shape (see
     * {@code ParseResult#rootBeginAnchor()}) — the runner's end-flag
     * probe consults it for the Start-rule suppression. */
    final boolean rootBeginAnchor;

    /** The source order of this artifact's position-predicate gates,
     *  earliest first (see {@code GateOrder}); null when it carries fewer
     *  than two gate bits. The runner's end-flag probe walks a failed
     *  branch's gates in it — java's zero-width nodes run in sequence. */
    final int[] gateOrder;

    /** The gates of {@link #gateOrder} that lie on an ε-cycle with
     *  another gate — two paths through them in opposite directions
     *  ({@code (?:$\A|\A$)9}): java's flags for such a mask are the union
     *  over both alternatives, so the probe credits each of them. */
    final int cyclicGates;
    /**
     * True iff every tag of this artifact is multi-valued (BT22 §3.1):
     * transition/final ops may then be {@link #OP_APPEND_POS} and final
     * registers hold {@link io.github.jemmix.tdfa.core.engine.TagTree}
     * heads. Single-valued compiles contain no append ops and their final
     * registers hold plain offsets.
     */
    final boolean multiValued;
    /**
     * True iff the DFA was compiled with Unicode-aware shorthand ({@code (?u)}),
     * so {@code \b}/{@code \B} word-boundary checks must use the Unicode
     * word-character ranges in {@link #wordRanges} instead of ASCII-only.
     */
    final boolean unicodeWordBoundary;
    /**
     * Unicode {@code \w} ranges for runtime {@code \b} when {@link #unicodeWordBoundary} is true; null otherwise.
     */
    final int[] wordRanges;
    /** The grapheme-break inputs for {@code \b{g}} (null when unused). */
    final GraphemeTables graphemeTables;
    /**
     * Fixed-tag annotations (BT22 §6.4), forwarded from {@link Tnfa}. Null if no
     * tags were fixed. Otherwise 1-indexed: {@code fixedBase[t] != 0} means tag
     * {@code t} was omitted from the NFA and should be reconstructed at match time.
     */
    final int[] fixedBase;

    final int[] fixedOffset;
    /**
     * Position-aware Perl-mode stop-on-accept decision table.
     * Indexed as {@code stopOnAcceptMask[state * posFlagCells + posFlags]} where {@code posFlags}
     * <p>
     * is the runtime position-flags bitmask ({@code BEGIN_TEXT|END_TEXT|WORD_BOUNDARY|NO_WORD_BOUNDARY|ABS_BEGIN|ABS_END},
     * plus {@code FINAL_END} on 128+-cell artifacts and {@code PREV_MATCH_END}
     * (the {@code \G} base, bit 128) on 256-cell ones; {@link #posFlagCells} possible values). Each cell encodes:
     * <ul>
     *   <li>{@code 0} — stop the match loop on accept (accept is the highest-priority
     *       live outcome under this posFlags);</li>
     *   <li>{@link #NEVER_STOP} — don't stop (a sym-bearing config outranks accept
     *       under this posFlags, or accept is unreachable).</li>
     * </ul>
     * Position-awareness is required because re2j's densePcs priority depends on
     * which assertion edges are live at the current cursor — e.g. for
     * {@code ^((?:$)|.)*} at pos 0 of "a", {@code $} fails so the {@code .}-branch
     * outranks the skip-exit MATCH (extend); at pos 1 (EOF), {@code $} holds and
     * the {@code $}-loop-back MATCH outranks {@code .} (stop).
     * Unused in POSIX mode (all cells stay {@link #NEVER_STOP}).
     *
     * <p><b>Storage tiers</b>: patterns without zero-width
     * assertions — the overwhelming majority, incl. every count-model giant —
     * have all 64 cells of every state IDENTICAL, so the 2D table (256 B/state;
     * 60 MB on the 234 K-state bounded-repeat DFA) is stored instead as the
     * 1 B/state {@link #stopMaskUniform}. POSIX mode stores neither (readers
     * gate on Perl mode). {@link #stopOnAcceptMask()} materializes the full 2D
     * form on demand for external consumers (the ASM backend's STOP_MASK).
     */
    final int[] stopOnAcceptMask;
    /**
     * Uniform tier of the stop table: {@code stopMaskUniform[state] != 0} means
     * don't-stop (same encoding as {@link #NEVER_STOP} cells); 0 means stop.
     * Non-null iff Perl mode and every state's 64 posFlags cells are identical;
     * mutually exclusive with {@link #stopOnAcceptMask}.
     */
    final byte[] stopMaskUniform;
    /**
     * [state] -> packed (rangeCount << 1) | acceptBit.
     * One load per char gives accept + rangeCount; the range base is in
     * {@link #stateBase} (split out so it isn't bit-width-limited — see below).
     */
    final int[] stateMeta;
    /**
     * [state] -> range base index into {@link #ranges}. Stored separately from
     * {@link #stateMeta} so it can use the full 32-bit range — packing the
     * base into stateMeta's spare bits (15) would overflow at ~25 states of
     * wide Unicode classes like {@code \p{L}} (~1369 ranges per state).
     */
    final int[] stateBase;

    // === Flat packed arrays (4 arrays total; per-match regs adds a 5th at runtime) ===
    /**
     * [state] -> finalOpsOff (offset into `ops`), 0 if none. Read only once per match.
     */
    final int[] stateFinalOpsOff;
    /**
     * Position-aware final-ops selection: {@code [state * posFlagCells + posFlags]} →
     * φ ops offset into {@link #ops}, or {@code -1} when NO accept config is
     * alive under that posFlags (accept suppressed). Null when every
     * accepting state is mask-uniform ({@link #stateFinalOpsOff} alone is
     * then authoritative — the overwhelmingly common case).
     *
     * <p>Why: a DFA state may merge several accept configs of different
     * priority whose zero-width assertions differ. The highest-priority
     * accept config is the tag-value winner only while its assertions hold;
     * when the runtime position-flags kill it, priority falls to the next
     * alive accept config, whose tag outcome may differ (e.g. the skipped
     * branch of {@code (…)?} reports the group unset). A compile-time-static
     * φ picks the wrong winner for some positions; this table selects per
     * position, exactly as {@link #stopOnAcceptMask} does for the
     * stop-or-extend decision.
     */
    final int[] stateFinalOpsByMask;
    /**
     * E3/E9: [state * posFlagCells + posFlags] → the accept WINNER's
     * gate mask (-1 no accept in this cell, 0 accepts ungated, else the
     * required gates) — {@link io.github.jemmix.tdfa.core.dfa.TdfaRunner}'s
     * acceptGate per-cell answer. Null unless stateFinalOpsByMask is: a
     * state whose accept configs MIX a gated and an ungated variant
     * (the {@code \b{g}?} shapes) has no state-level mask, and the
     * intersection (0) read as "ungated" loses the gated winner's
     * held-gate end flags. Uniform states keep exact state-level
     * answers (their one winner's mask IS the intersection).
     */
    final int[] stateFinalGateByMask;
    /**
     * The possessive-exit completion gate (the fork-grammar boundary's
     * fixed-width possessive face, 2026-12-22): the lookahead nodes'
     * transition rows, {@code (lo, hi, next)} codepoint triples with
     * {@code next == -1} = the body died (the gated accept commits).
     * Null when the compile built no gates. The per-state seed rides
     * {@link #stateMeta} bits 20-31 (bit 20 = gated, 21-31 = the node
     * id), so the minimizer's remap carries it. The runner consults
     * this table at a gated accept: walk it over the actual input from
     * the accept position; entering a {@link #gateDone} node = the
     * pending iteration completes = the accept is suppressed (java's
     * possessive kill fires exactly at the iteration's completion, the
     * one timing the flat artifact could not know).
     */
    final int[] gateRows;
    /** Per gate node: the offset of its rows in {@link #gateRows}. */
    final int[] gateRowOff;
    /** Per gate node: its row count (0 = terminal). */
    final int[] gateRowCount;
    /** Per gate node: 1 = the pending iteration COMPLETES here. */
    final byte[] gateDone;
    /**
     * Flat ranges: [lo0, hi0, target0, opsOff0, requiredMask0,
     * lo1, hi1, target1, opsOff1, requiredMask1, ...].
     * {@code requiredMask} is the assertion mask that must hold at the source position
     * for this transition to be live (intersection of source configs' masks).
     */
    final int[] ranges;
    /**
     * Per-entry running max of hi within each state, index-aligned with ranges
     * entries (entry i of state s at stateBase[s]+i). Enables lo-binary-search +
     * prefix-max-terminated backward walk — O(log cnt + overlap) range lookup.
     */
    final int[] entryHiPrefix;
    /**
     * Flat ops: [op, dst, src, ...] blocks terminated by OP_END=0. Transition ops + final ops share this array.
     */
    final int[] ops;
    /**
     * Materialized-at-construction 2D expansion of {@link #stopMaskUniform}
     * (null when the artifact carries the full stop table already, or is in
     * POSIX mode with no uniform tier). Runner-immutability W4: this, the
     * posFlag deps, and the \A bound are pure functions of the final
     * tables, computed once in the constructor — no lazy fields, no benign
     * races, no publication reasoning.
     */
    private final int[] stopMaskTable;
    /**
     * The position-flag bits the compiled DFA actually DISTINGUISHES —
     * computed at construction (see {@link #posFlagDeps()}).
     */
    private final int posFlagDeps;
    /**
     * Whether every accepting path of this FIND artifact crosses an
     * {@code \A} gate — computed at construction (see {@link #absBeginBound()}).
     */
    private final boolean absBeginBound;

    /** Fullest entry: the StartS-selection fact (see
     *  {@link #hasSupplementaryStarts}) rides beside the policy. The one
     *  public constructor — the telescoping shortcuts it used to have (with
     *  their fabricated all-axes lane default) are deleted; the two real
     *  callers (the materializer, the hardening test) spell their
     *  constants. */
    public Tdfa(int tagCount, int groupCount, Map<String, Integer> namedGroups, int registerCount, int finalRegBase,
        int startState, int stateCount, int[] stateMeta, int[] stateBase, int[] stateFinalOpsOff,
        int[] stateFinalOpsByMask, int[] stateFinalGateByMask, int[] ranges, int[] ops, int[] entryHiPrefix,
        int[] stateEntryMask, int[] stateAcceptMask, boolean longestMatch, int[] stopOnAcceptMask,
        byte[] stopMaskUniform, boolean multiline, boolean unicodeWordBoundary, int[] wordRanges,
        GraphemeTables graphemeTables, int[] fixedBase, int[] fixedOffset, boolean pikeCutMatters, int[] wholeRanges,
        int[] wholeBase, int[] wholeCount, int[] wholeHiPrefix, boolean wholeSideComplete, boolean multiValued,
        Semantics semantics, int posFlagCells, boolean hasSupplementaryStarts, boolean rootBeginAnchor, int[] gateOrder,
        int cyclicGates, byte[] rangeSil, byte[] wholeRangeSil, int[] gateRows, int[] gateRowOff, int[] gateRowCount,
        byte[] gateDone) {
        this.tagCount = tagCount;
        this.groupCount = groupCount;
        this.namedGroups = namedGroups != null ? Collections.unmodifiableMap(namedGroups) : Collections.emptyMap();
        this.registerCount = registerCount;
        this.finalRegBase = finalRegBase;
        this.startState = startState;
        this.stateCount = stateCount;
        this.stateMeta = stateMeta;
        this.stateBase = stateBase;
        this.stateFinalOpsOff = stateFinalOpsOff;
        this.stateFinalOpsByMask = stateFinalOpsByMask;
        this.stateFinalGateByMask = stateFinalGateByMask;
        this.ranges = ranges;
        this.entryHiPrefix = entryHiPrefix;
        this.ops = ops;
        this.stateEntryMask = stateEntryMask;
        this.stateAcceptMask = stateAcceptMask;
        this.longestMatch = longestMatch;
        this.pikeCutMatters = pikeCutMatters;
        this.wholeRanges = wholeRanges;
        this.wholeBase = wholeBase;
        this.wholeCount = wholeCount;
        this.wholeHiPrefix = wholeHiPrefix;
        this.wholeSideComplete = wholeSideComplete;
        this.stopOnAcceptMask = stopOnAcceptMask;
        this.stopMaskUniform = stopMaskUniform;
        this.multiline = multiline;
        this.semantics = semantics;
        this.hasSupplementaryStarts = hasSupplementaryStarts;
        this.rootBeginAnchor = rootBeginAnchor;
        this.gateOrder = gateOrder;
        this.cyclicGates = cyclicGates;
        this.rangeSil = rangeSil;
        this.wholeRangeSil = wholeRangeSil;
        this.gateRows = gateRows;
        this.gateRowOff = gateRowOff;
        this.gateRowCount = gateRowCount;
        this.gateDone = gateDone;
        this.multiValued = multiValued;
        this.unicodeWordBoundary = unicodeWordBoundary;
        this.wordRanges = wordRanges;
        this.graphemeTables = graphemeTables;
        this.fixedBase = fixedBase;
        this.fixedOffset = fixedOffset;
        this.posFlagCells = posFlagCells;
        // Well-formedness gate: every consumer (VM runner,
        // ASM emitter, minimizer) trusts these arrays. Violations must surface
        // here, at construction — not as a wrong match 2,000 lines away. Runs
        // BEFORE any array-indexing field read so every corruption (short
        // arrays, bad startState) reports as this gate's ISE, never a raw
        // AIOOBE out of the constructor.
        validate(startState, stateCount, stateMeta, stateBase, stateFinalOpsOff, stateFinalOpsByMask, ranges,
            entryHiPrefix, ops, stateEntryMask, stateAcceptMask, registerCount, finalRegBase, tagCount, multiValued,
            posFlagCells);
        validateGateOrder(gateOrder, cyclicGates, posFlagCells);
        if (wholeRanges != null) {
            validateWhole(stateCount, wholeRanges, wholeBase, wholeCount, wholeHiPrefix, ops, finalRegBase, tagCount,
                multiValued, posFlagCells);
        }
        this.startStateEntryMask = stateEntryMask[startState];
        // Derived-at-construction (runner-immutability W4): pure functions of
        // the final tables, computed once — the stop table first (posFlagDeps
        // consumes it), then the deps mask, then the \A-bound reachability.
        this.stopMaskTable = stopOnAcceptMask != null || stopMaskUniform == null ? null : materializeStopTable();
        this.posFlagDeps = computePosFlagDeps(stopMaskTable);
        this.absBeginBound = computeAbsBeginBound();
    }

    /**
     * Bits whose flip changes any cell of {@code t} ([state*cells + posFlags]); null-safe.
     */
    private static int tableDeps(int[] t, int cells) {
        if (t == null) {
            return 0;
        }
        int deps = 0;
        int n = t.length / cells;
        for (int b = 1; b < cells; b <<= 1) {
            if ((deps & b) != 0) {
                continue;
            }
            for (int s = 0; s < n; s++) {
                int row = s * cells;
                for (int m = 0; m < cells; m++) {
                    if ((m & b) != 0) {
                        continue;
                    }
                    if (t[row + m] != t[row + (m | b)]) {
                        deps |= b;
                        break;
                    }
                }
                if ((deps & b) != 0) {
                    break;
                }
            }
        }
        return deps;
    }

    /**
     * The assertion-mask bits an artifact with {@code posFlagCells} cells
     * may carry: the six universal bits on every artifact; FINAL_END (bit
     * 64) on 128-cell ones; PREV_MATCH_END (bit 128, {@code \G}) on 256-cell
     * ones (which also cover FINAL_END — the cell index is the posFlags
     * value); and the dialect-specific end anchors on the wider ones.
     */
    private static int allowedMaskBits(int posFlagCells) {
        return 0x3F | (posFlagCells >= 128 ? Tnfa.FINAL_END : 0) | (posFlagCells >= 256 ? Tnfa.PREV_MATCH_END : 0)
            | (posFlagCells >= 512 ? Tnfa.GRAPH_BOUNDARY : 0)
            | (posFlagCells >= 1024 ? (Tnfa.BEGIN_TEXT_UNIX | Tnfa.END_TEXT_UNIX | Tnfa.FINAL_END_UNIX) : 0)
            | (posFlagCells >= 8192 ? (Tnfa.BEGIN_TEXT_OTHER | Tnfa.END_TEXT_OTHER | Tnfa.FINAL_END_OTHER) : 0);
    }

    /** {@link #gateOrder} invariants: null (nothing to order, and then
     *  no cyclic gate either) or distinct single known gate bits; the
     *  cyclic gates are among them. */
    private static void validateGateOrder(int[] gateOrder, int cyclicGates, int posFlagCells) {
        if (gateOrder == null) {
            if (cyclicGates != 0) {
                throw new IllegalStateException("tdfa: cyclic gates " + cyclicGates + " without a gate order");
            }
            return;
        }
        int allowedMaskBits = allowedMaskBits(posFlagCells);
        int placed = 0;
        for (int bit : gateOrder) {
            if (bit == 0 || (bit & (bit - 1)) != 0) {
                throw new IllegalStateException("tdfa: gate order entry " + bit + " is not a single gate bit");
            }
            if ((bit & allowedMaskBits) == 0) {
                throw new IllegalStateException(
                    "tdfa: gate order entry " + bit + " is not an assertion-mask bit (cells=" + posFlagCells + ")");
            }
            if ((placed & bit) != 0) {
                throw new IllegalStateException("tdfa: gate order repeats gate bit " + bit);
            }
            placed |= bit;
        }
        if ((cyclicGates & ~placed) != 0) {
            throw new IllegalStateException("tdfa: cyclic gates " + cyclicGates + " outside the gate order " + placed);
        }
    }

    /**
     * Construction-time invariants of the packed flat arrays. O(states +
     * entries + ops) once per compile; never on the match path.
     *
     * <ul>
     *   <li>startState inside the state space; per-state arrays exactly
     *       {@code stateCount} long; hi-prefix table exactly one cell per
     *       range entry</li>
     *   <li>per-state range entries: in bounds, codepoint domain, lo ascending
     *       (the runners' binary search depends on it), prefix-max consistent</li>
     *   <li>transition targets within the state space (dead marker is exactly
     *       {@code -1}); ops offsets within ops and blocks OP_END-terminated</li>
     *   <li>assertion masks limited to the defined bits (the six universal
     *       ones, plus FINAL_END on 128+-cell artifacts and PREV_MATCH_END
     *       on 256-cell ones); accept ⊆ entry</li>
     *   <li>final-register block {@code [finalRegBase, finalRegBase+tagCount)}
     *       fits the register file (dedicated final slots — coalescing finals
     *       with working registers corrupts the MatchResult readout)</li>
     * </ul>
     */
    private static void validate(int startState, int stateCount, int[] stateMeta, int[] stateBase,
        int[] stateFinalOpsOff, int[] stateFinalOpsByMask, int[] ranges, int[] entryHiPrefix, int[] ops,
        int[] stateEntryMask, int[] stateAcceptMask, int registerCount, int finalRegBase, int tagCount,
        boolean multiValued, int posFlagCells) {
        if (posFlagCells < 64 || posFlagCells > 32768 || Integer.bitCount(posFlagCells) != 1) {
            throw new IllegalStateException(
                "tdfa: posFlagCells must be a power of two in [64, 32768], got " + posFlagCells);
        }
        int allowedMaskBits = allowedMaskBits(posFlagCells);
        int entries = ranges.length / 5;
        if (startState < 0 || startState >= stateCount) {
            throw new IllegalStateException(
                "tdfa: startState " + startState + " outside state space [0," + stateCount + ")");
        }
        if (stateAcceptMask.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateAcceptMask length " + stateAcceptMask.length + " != stateCount " + stateCount);
        }
        if (stateMeta.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateMeta length " + stateMeta.length + " != stateCount " + stateCount);
        }
        if (stateBase.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateBase length " + stateBase.length + " != stateCount " + stateCount);
        }
        if (stateFinalOpsOff.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateFinalOpsOff length " + stateFinalOpsOff.length + " != stateCount " + stateCount);
        }
        if (stateEntryMask.length != stateCount) {
            throw new IllegalStateException(
                "tdfa: stateEntryMask length " + stateEntryMask.length + " != stateCount " + stateCount);
        }
        if (entryHiPrefix.length != entries) {
            throw new IllegalStateException(
                "tdfa: entryHiPrefix length " + entryHiPrefix.length + " != range entries " + entries);
        }
        for (int s = 0; s < stateCount; s++) {
            int meta = stateMeta[s];
            int cnt = rangeCount(meta);
            int base = stateBase[s];
            if (base < 0 || base + cnt > entries) {
                throw new IllegalStateException("tdfa: state " + s + " range base/count out of bounds" + " (base="
                    + base + ", cnt=" + cnt + ", entries=" + entries + ")");
            }
            int prevLo = -1;
            int prefixHi = -1;
            for (int i = 0; i < cnt; i++) {
                int o = (base + i) * 5;
                int lo = ranges[o], hi = ranges[o + 1], target = ranges[o + 2], opsOff = ranges[o + 3],
                    mask = ranges[o + 4];
                if (lo < 0 || hi > 0x10FFFF || lo > hi) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " outside codepoint domain [" + lo + "," + hi + "]");
                }
                if (lo < prevLo) {
                    throw new IllegalStateException("tdfa: state " + s + " entries not lo-ascending at " + i);
                }
                prevLo = lo;
                if (target >= stateCount) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " target " + target + " beyond state count " + stateCount);
                }
                if (target < -1) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " target " + target + " < -1 (dead marker is exactly -1)");
                }
                if (opsOff != 0) {
                    checkOpsBlock(s, i, opsOff, ops, false, finalRegBase, tagCount, multiValued);
                }
                if ((mask & ~allowedMaskBits) != 0) {
                    throw new IllegalStateException("tdfa: state " + s + " entry " + i
                        + " unknown assertion-mask bits (mask=" + mask + " cells=" + posFlagCells + ")");
                }
                prefixHi = Math.max(prefixHi, hi);
                if (entryHiPrefix[base + i] != prefixHi) {
                    throw new IllegalStateException(
                        "tdfa: state " + s + " entry " + i + " prefix-max invariant broken");
                }
            }
            if ((stateEntryMask[s] & ~allowedMaskBits) != 0) {
                throw new IllegalStateException("tdfa: state " + s + " entry mask has unknown bits");
            }
            int fops = stateFinalOpsOff[s];
            if (fops != 0 && (fops < 0 || fops >= ops.length)) {
                throw new IllegalStateException("tdfa: state " + s + " final-ops offset out of bounds");
            }
            if (fops != 0) {
                checkOpsBlock(s, -1, fops, ops, true, finalRegBase, tagCount, multiValued);
            }
        }
        if (stateFinalOpsByMask != null) {
            if (stateFinalOpsByMask.length != stateCount * posFlagCells) {
                throw new IllegalStateException("tdfa: final-ops-by-mask table must be stateCount*" + posFlagCells);
            }
            for (int i = 0; i < stateFinalOpsByMask.length; i++) {
                int cell = stateFinalOpsByMask[i];
                // -1 = no accept under that posFlags; otherwise an ops offset
                // (0 = the reserved empty block: accept fires, no ops).
                if (cell < -1 || cell >= ops.length) {
                    throw new IllegalStateException("tdfa: final-ops-by-mask cell out of bounds: " + cell);
                }
            }
        }
        if (tagCount > 0 && (finalRegBase < 0 || finalRegBase + tagCount > registerCount)) {
            throw new IllegalStateException("tdfa: final-register block [" + finalRegBase + ","
                + (finalRegBase + tagCount) + ") exceeds register file of " + registerCount);
        }
    }

    /**
     * Structural check of one ops block at {@code opsOff}: in bounds and
     * OP_END-terminated on its stride-3 grid (an unterminated block would
     * otherwise run off {@code ops} as a bare AIOOBE far from the corruption),
     * every op code from the defined set, and append ops only on
     * multi-valued artifacts (a stray append on a single-valued artifact
     * would hit a null runtime tree).
     * For transition blocks ({@code isFinal == false}) with tags: finals are
     * final-ops-only — transition ops writing the final block would let dead
     * paths clobber accept-time values (runners apply φ eagerly at
     * accept-record).
     */
    private static void checkOpsBlock(int s, int i, int opsOff, int[] ops, boolean isFinal, int finalRegBase,
        int tagCount, boolean multiValued) {
        if (opsOff < 0 || opsOff >= ops.length) {
            throw new IllegalStateException(
                "tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i) + " ops offset out of bounds");
        }
        int j = opsOff;
        while (true) {
            if (j >= ops.length) {
                throw new IllegalStateException("tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i)
                    + " ops block at " + opsOff + " not OP_END-terminated within ops");
            }
            if (ops[j] == OP_END) {
                break;
            }
            if (j + 2 >= ops.length) {
                throw new IllegalStateException("tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i)
                    + " ops block at " + opsOff + " not OP_END-terminated within ops");
            }
            int opc = ops[j];
            if (opc != OP_SET_POS && opc != OP_SET_NIL && opc != OP_COPY && (opc != OP_APPEND_POS || !multiValued)) {
                throw new IllegalStateException(
                    "tdfa: state " + s + (isFinal ? " final-ops" : " entry " + i) + " unknown register op code " + opc);
            }
            int dst = ops[j + 1];
            if (!isFinal && tagCount > 0 && dst >= finalRegBase && dst < finalRegBase + tagCount) {
                throw new IllegalStateException("tdfa: state " + s + " entry " + i
                    + " transition op writes final register " + dst + " — final block is final-ops-only");
            }
            j += 3;
        }
    }

    /**
     * Construction-time invariants of the partial-whole side table (the
     * same shape of checks {@link #validate} runs over the pruned ranges;
     * the whole walk's dispatch reads these arrays exactly like the find
     * walk reads {@code ranges}).
     */
    private static void validateWhole(int stateCount, int[] wholeRanges, int[] wholeBase, int[] wholeCount,
        int[] wholeHiPrefix, int[] ops, int finalRegBase, int tagCount, boolean multiValued, int posFlagCells) {
        int allowedMaskBits = 0x3F;
        for (int bit : new int[]{Tnfa.FINAL_END, Tnfa.PREV_MATCH_END, Tnfa.GRAPH_BOUNDARY, Tnfa.BEGIN_TEXT_UNIX,
            Tnfa.END_TEXT_UNIX, Tnfa.FINAL_END_UNIX, Tnfa.BEGIN_TEXT_OTHER, Tnfa.END_TEXT_OTHER,
            Tnfa.FINAL_END_OTHER}) {
            allowedMaskBits |= bit < posFlagCells ? bit : 0;
        }
        if (wholeBase == null || wholeCount == null || wholeHiPrefix == null) {
            throw new IllegalStateException("tdfa: partial-whole side table present but incomplete");
        }
        if (wholeBase.length != stateCount || wholeCount.length != stateCount) {
            throw new IllegalStateException("tdfa: wholeBase/wholeCount length != stateCount");
        }
        int entries = wholeRanges.length / 5;
        if (wholeHiPrefix.length != entries) {
            throw new IllegalStateException(
                "tdfa: wholeHiPrefix length " + wholeHiPrefix.length + " != whole entries " + entries);
        }
        for (int s = 0; s < stateCount; s++) {
            int base = wholeBase[s];
            if (base < 0) {
                if (wholeCount[s] != 0) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " has no base but count " + wholeCount[s]);
                }
                continue;
            }
            int cnt = wholeCount[s];
            if (base + cnt > entries) {
                throw new IllegalStateException("tdfa: whole state " + s + " base/count out of bounds (base=" + base
                    + ", cnt=" + cnt + ", entries=" + entries + ")");
            }
            int prevLo = -1;
            int prefixHi = -1;
            for (int i = 0; i < cnt; i++) {
                int o = (base + i) * 5;
                int lo = wholeRanges[o], hi = wholeRanges[o + 1], target = wholeRanges[o + 2],
                    opsOff = wholeRanges[o + 3], mask = wholeRanges[o + 4];
                if (lo < 0 || hi > 0x10FFFF || lo > hi) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " entry " + i + " outside codepoint domain [" + lo + "," + hi + "]");
                }
                if (lo < prevLo) {
                    throw new IllegalStateException("tdfa: whole state " + s + " entries not lo-ascending at " + i);
                }
                prevLo = lo;
                if (target >= stateCount) {
                    throw new IllegalStateException("tdfa: whole state " + s + " entry " + i + " target " + target
                        + " beyond state count " + stateCount);
                }
                if (target < -1) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " entry " + i + " target " + target + " < -1 (dead marker)");
                }
                if (opsOff != 0) {
                    checkOpsBlock(s, i, opsOff, ops, false, finalRegBase, tagCount, multiValued);
                }
                if ((mask & ~allowedMaskBits) != 0) {
                    throw new IllegalStateException("tdfa: whole state " + s + " entry " + i
                        + " unknown assertion-mask bits (mask=" + mask + " cells=" + posFlagCells + ")");
                }
                prefixHi = Math.max(prefixHi, hi);
                if (wholeHiPrefix[base + i] != prefixHi) {
                    throw new IllegalStateException(
                        "tdfa: whole state " + s + " entry " + i + " prefix-max invariant broken");
                }
            }
        }
    }

    /**
     * Unpack range count from packed stateMeta.
     */
    public static int rangeCount(int meta) {
        return (meta >>> 1) & 0xFFFF;
    }

    // and external consumers read through these) =====
    //
    // Defensive-copy policy (immutability): every array accessor
    // returns a CLONE. The artifact is shared across threads and its flat
    // arrays are its entire semantics; a caller mutating a returned array
    // would corrupt every engine built on this Tdfa. All in-package
    // consumers (TdfaRunner, DfaMinimizer, the compiler) read the fields
    // directly and are unaffected; external consumers pay one copy per
    // accessor call — engine emission and construction are the only callers
    // and each runs once per compile. The accessors marked
    // {@code @EmittedSurface} are additionally invoked by name from
    // generated engine <init>s (see EmittedSurfaceConformanceTest).

    /**
     * Full 2D stop table for external consumers. Materializes (once) from the
     * uniform tier if needed; returns null in POSIX mode (no reader may call).
     * Defensive copy: the materialized table is cached internally; callers
     * get their own array (the cache stays pristine for the next caller).
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] stopOnAcceptMask() {
        if (stopOnAcceptMask != null) {
            return stopOnAcceptMask.clone();
        }
        return stopMaskTable == null ? null : stopMaskTable.clone();
    }

    /**
     * The 2D expansion of {@link #stopMaskUniform}, built once at
     * construction ({@code NEVER_STOP} cells per masked state, 0 elsewhere).
     * Null when the artifact carries the full table or is in POSIX mode.
     */
    private int[] materializeStopTable() {
        byte[] u = stopMaskUniform;
        int cells = posFlagCells;
        int[] out = new int[u.length * cells];
        for (int s = 0; s < u.length; s++) {
            Arrays.fill(out, s * cells, s * cells + cells, u[s] != 0 ? NEVER_STOP : 0);
        }
        return out;
    }

    /**
     * The position-flag bits the compiled DFA actually DISTINGUISHES — the
     * single derived source of truth for what a tier's positionFlags() must
     * compute. A bit is a dependency iff (a) it appears in some consumed mask
     * (entry, accept, range-required), or (b) flipping it changes any cell of
     * an M-indexed table (stop-on-accept, final-ops-by-mask). Uniform tiers
     * contribute nothing by construction.
     *
     * <p>Deriving this per tier (a hand-written "needs word flags" scan
     * per backend) would answer the same semantic question with
     * divergent models: a model that misses one table or one bit
     * combination silently selects wrong table cells. The trim question
     * "does anything depend on bit b" is answered here GENERICALLY from the
     * tables themselves, so a new M-indexed consumer is covered the moment it
     * reads a table that distinguishes b — no model to keep in sync.
     */
    public int posFlagDeps() {
        return posFlagDeps;
    }

    /**
     * The construction-time computation behind {@link #posFlagDeps()} —
     * a pure function of the final tables; {@code stopTable} is the
     * already-materialized stop table (null in POSIX mode).
     */
    private int computePosFlagDeps(int[] stopTable) {
        int deps = 0;
        for (int m : stateEntryMask) {
            deps |= m;
        }
        for (int m : stateAcceptMask) {
            deps |= m;
        }
        for (int i = 4; i < ranges.length; i += 5) {
            deps |= ranges[i];
        }
        if (wholeRanges != null) {
            // A cut context with a dead/empty PRUNED step may contribute
            // mask bits ONLY through its whole-side entries (e.g. a
            // residue that continues past an accept gate) — the whole
            // walk's entry gating depends on them.
            for (int i = 4; i < wholeRanges.length; i += 5) {
                deps |= wholeRanges[i];
            }
        }
        deps |= tableDeps(stopTable, posFlagCells);
        deps |= tableDeps(stateFinalOpsByMask, posFlagCells);
        return deps;
    }

    /**
     * Whether every accepting path of this FIND artifact crosses an
     * {@code \A} gate — a range whose {@code requiredMask} (or a target
     * state's entry mask, or an accepting state's accept mask) includes
     * {@link Tnfa#ABS_BEGIN}, the one position predicate that can only
     * hold at absolute position 0. When true, a walk started anywhere
     * past 0 can never accept (the gate sits at {@code pos > 0} on every
     * accepting path), so the search ladder's restart enumeration — the
     * unit-semantics per-position loop with no trigger bound under
     * java.util.regex semantics — is provably fruitless and collapses to
     * the exact walk at the search origin. This is the root fix for the
     * campaign 2026-10-16 finding-3 restart quadratic on
     * {@code .*}-before-anchor shapes ({@code .*(?:\A\W )h},
     * {@code .+^\W} — a non-multiline {@code ^} compiles to ABS_BEGIN);
     * the shapes whose anchors are avoidable ({@code (\A|.)x}) or
     * multiline ({@code (?m)^}, BEGIN_TEXT) keep the ladder.
     *
     * <p>SOUNDNESS (never claim bound when a restart could match): the
     * reachability walks only edges that are live at some position
     * {@code > 0} — range entries without ABS_BEGIN in their
     * requiredMask whose target's entry mask also lacks it — and counts
     * an accepting state as restart-usable only when its accept itself
     * can hold past 0: accept mask without ABS_BEGIN, or (for the
     * position-aware φ table) a non-suppressed cell at a flag index
     * without ABS_BEGIN. Conservatism is one-directional: a shadowed
     * range or an unreachable-in-practice cell can only keep the ladder
     * alive, never kill it. Dead markers ({@code target < 0}) kill walks
     * and never enable accepts. The whole/partial-whole side tables are
     * the matches()-surface's own graph and are deliberately excluded —
     * the restart ladder reads {@link #ranges} only.
     */
    public boolean absBeginBound() {
        return absBeginBound;
    }

    private boolean computeAbsBeginBound() {
        // The start state itself gated (\A at the pattern head): every walk
        // past the origin dies at entry — the classic collapse, folded in.
        if (stateEntryMask != null && (stateEntryMask[startState] & Tnfa.ABS_BEGIN) != 0) {
            return true;
        }
        // BFS over restart-live edges from the start state.
        boolean[] seen = new boolean[stateCount];
        int[] queue = new int[stateCount];
        int head = 0, tail = 0;
        seen[startState] = true;
        queue[tail++] = startState;
        while (head < tail) {
            int s = queue[head++];
            if ((stateMeta[s] & 1) != 0 && acceptUsablePastZero(s)) {
                return false;
            }
            int base = stateBase[s];
            int count = rangeCount(stateMeta[s]);
            for (int i = 0; i < count; i++) {
                int o = (base + i) * 5;
                int t = ranges[o + 2];
                if (t < 0 || seen[t]) {
                    continue; // dead marker, or already queued via live edges
                }
                if ((ranges[o + 4] & Tnfa.ABS_BEGIN) != 0) {
                    continue; // \A-gated transition: crossable only at pos 0
                }
                if (stateEntryMask != null && (stateEntryMask[t] & Tnfa.ABS_BEGIN) != 0) {
                    continue; // gated target entry: enterable only at pos 0
                }
                seen[t] = true;
                queue[tail++] = t;
            }
        }
        return true;
    }

    /**
     * Whether accepting state {@code s} can record an accept at some
     * position {@code > 0} (see {@link #absBeginBound()}): the position
     * table is authoritative when present (a cell {@code >= 0} at a flag
     * index without ABS_BEGIN is an alive accept config there); a plain
     * accept mask must lack ABS_BEGIN; no mask at all accepts
     * unconditionally.
     */
    private boolean acceptUsablePastZero(int s) {
        if (stateFinalOpsByMask != null) {
            int cells = posFlagCells();
            for (int i = 0; i < cells; i++) {
                if ((i & Tnfa.ABS_BEGIN) == 0 && stateFinalOpsByMask[s * cells + i] >= 0) {
                    return true;
                }
            }
            return false;
        }
        int am = stateAcceptMask == null ? 0 : stateAcceptMask[s];
        return (am & Tnfa.ABS_BEGIN) == 0;
    }

    /**
     * Cells per state in the posFlags-indexed tables: 64, or 128 when the
     * compile gates any edge on FINAL_END (the axis-unset plain-{@code $}
     * predicate). Runners and emitters size their cell indexing with this;
     * runtime posFlags values are always below it.
     */
    public int posFlagCells() {
        return posFlagCells;
    }

    /**
     * Position-aware final-ops table ({@code [state*posFlagCells+posFlags]} → offset, -1 =
     * accept suppressed), or null when every accepting state is mask-uniform. Defensive copy.
     */
    public int[] stateFinalOpsByMask() {
        return stateFinalOpsByMask == null ? null : stateFinalOpsByMask.clone();
    }

    /**
     * Position-aware accept-winner gate table ({@code [state*posFlagCells+posFlags]} → the
     * winner's gate mask, -1 = no accept in this cell, 0 = accepts ungated), or null when
     * every accepting state is mask-uniform. Defensive copy.
     */
    public int[] stateFinalGateByMask() {
        return stateFinalGateByMask == null ? null : stateFinalGateByMask.clone();
    }

    /**
     * Number of capture tags (2 per group, 1-indexed).
     */
    public int tagCount() {
        return tagCount;
    }

    /**
     * Number of capturing groups (excluding group 0).
     */
    public int groupCount() {
        return groupCount;
    }

    /**
     * Unmodifiable name&rarr;index map for named capturing groups.
     */
    public Map<String, Integer> namedGroups() {
        return namedGroups;
    }

    /**
     * Total register count (working + final blocks).
     */
    public int registerCount() {
        return registerCount;
    }

    /**
     * Offset of the final-register block within the runtime register file.
     */
    public int finalRegBase() {
        return finalRegBase;
    }

    /**
     * Number of DFA states.
     */
    public int stateCount() {
        return stateCount;
    }

    /**
     * Per-state packed metadata: accept bit (0), range count (bits 1-16, see
     * {@link #rangeCount}), and E7's cut-reject-accept mark (bit 17 —
     * {@code TdfaRunner.CUT_REJECT_META}: an accept through a `\X` cluster's
     * exit, which the region walk may reject at a region-end cut). Defensive
     * copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] stateMeta() {
        return stateMeta.clone();
    }

    /**
     * The possessive-exit completion gate's node tables, or null when the
     * compile built no gates (see the field's doc). Defensive copies of
     * the shared arrays; the boolean probe {@link #hasExitGates()} is the
     * cheap eligibility test (the ASM backend routes gated artifacts to
     * DELEGATE mode — the consult lives in the VM walks).
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] gateRows() {
        return gateRows == null ? null : gateRows.clone();
    }

    /** True when any accepting state carries the exit-gate mark (the
     *  ASM tier's delegate routing; does not copy anything). */
    public boolean hasExitGates() {
        if (gateRows == null) {
            return false;
        }
        for (int meta : stateMeta) {
            if ((meta & (1 << 20)) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Per gate node: its row offset into {@link #gateRows()}. Defensive copy. */
    public int[] gateRowOff() {
        return gateRowOff == null ? null : gateRowOff.clone();
    }

    /** Per gate node: its row count. Defensive copy. */
    public int[] gateRowCount() {
        return gateRowCount == null ? null : gateRowCount.clone();
    }

    /** Per gate node: 1 = the pending iteration completes here. Defensive copy. */
    public byte[] gateDone() {
        return gateDone == null ? null : gateDone.clone();
    }

    /**
     * Per-state base index into {@link #ranges()}. Defensive copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] stateBase() {
        return stateBase.clone();
    }

    /**
     * Per-state final-ops offset into {@link #ops()}, 0 if none. Defensive copy.
     */
    public int[] stateFinalOpsOff() {
        return stateFinalOpsOff.clone();
    }

    /**
     * Flat transition ranges: [lo, hi, target, opsOff, requiredMask] quintets. Defensive copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] ranges() {
        return ranges.clone();
    }

    /**
     * Flat register ops: [op, dst, src] triplets, blocks terminated by {@link #OP_END}. Defensive copy.
     */
    public int[] ops() {
        return ops.clone();
    }

    /**
     * Per-state entry assertion masks (BEGIN_TEXT/END_TEXT/WORD_BOUNDARY/...), or null. Defensive copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] stateEntryMask() {
        return stateEntryMask == null ? null : stateEntryMask.clone();
    }

    /**
     * Per-state accept assertion masks (subset of {@link #stateEntryMask()}), or null. Defensive copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] stateAcceptMask() {
        return stateAcceptMask == null ? null : stateAcceptMask.clone();
    }

    /**
     * True iff compiled for leftmost-longest (LONGEST_MATCH) semantics.
     */
    public boolean longestMatch() {
        return longestMatch;
    }

    /**
     * True iff every tag is multi-valued (BT22 §3.1): registers hold offset
     * sequences (append ops; {@link io.github.jemmix.tdfa.core.engine.MatchResult#groupSpans(int)}
     * readout) rather than single offsets.
     */
    public boolean multiValued() {
        return multiValued;
    }

    /**
     * {@code (?m)} — {@code ^}/{@code $} at line boundaries.
     */
    public boolean multiline() {
        return multiline;
    }

    /**
     * The compile's {@link Semantics} — the interpretation policy
     * frozen on this artifact (see {@link #semantics}).
     */
    public Semantics semantics() {
        return semantics;
    }

    /**
     * java.util.regex's {@code hasSupplementary(pattern)} — the
     * StartS/Start selection frozen on this artifact (see
     * {@link #hasSupplementaryStarts}).
     */
    public boolean hasSupplementaryStarts() {
        return hasSupplementaryStarts;
    }

    /** java's {@code matchRoot instanceof Begin} shape (see
     * {@code ParseResult#rootBeginAnchor()}). */
    public boolean rootBeginAnchor() {
        return rootBeginAnchor;
    }

    /** The source order of this artifact's gates, earliest first (see
     *  {@link #gateOrder}); null when it carries fewer than two gate
     *  bits. */
    public int[] gateOrder() {
        return gateOrder == null ? null : gateOrder.clone();
    }

    /** The gates of {@link #gateOrder()} lying on an ε-cycle with another
     *  gate (see {@link #cyclicGates}). */
    public int cyclicGates() {
        return cyclicGates;
    }

    /**
     * Unicode-aware word boundary ({@code (?u)}).
     */
    public boolean unicodeWordBoundary() {
        return unicodeWordBoundary;
    }

    /**
     * Word-character ranges for Unicode-aware {@code \b}, or {@code null}. Defensive copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] wordRanges() {
        return wordRanges == null ? null : wordRanges.clone();
    }

    /** The grapheme-break inputs ({@code \b{g}} artifacts only). */
    public GraphemeTables graphemeTables() {
        return graphemeTables;
    }

    /**
     * Fixed-tag base annotations (BT22 §6.4), or {@code null} when none fixed. Defensive copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] fixedBase() {
        return fixedBase == null ? null : fixedBase.clone();
    }

    /**
     * Fixed-tag offset annotations (BT22 §6.4), or null. Defensive copy.
     */
    @io.github.jemmix.tdfa.core.emit.EmittedSurface
    public int[] fixedOffset() {
        return fixedOffset == null ? null : fixedOffset.clone();
    }

    /**
     * For pruned Perl-mode compiles: whether the pike cut deleted a
     * steppable continuation (see {@link Tdfa#pikeCutMatters}); false
     * means whole-input walks on this artifact are exact. Constant false
     * otherwise.
     */
    public boolean pikeCutMatters() {
        return pikeCutMatters;
    }

    /**
     * Weighted flat bytes this artifact retains at execution time: every
     * packed array field (per-state tables, flat ranges, prefix-max,
     * ops, position-aware mask tables, word/fixed-tag annotations, the
     * partial-whole side table) at its flat JVM cost (16 B array header
     * + 4 B per int cell, 1 B per byte cell). The end-of-compile
     * execution-RAM check charges this against {@code
     * tdfa.budget.runtime.memory} (retained tables alone must fit — the
     * lazy memos that once drew from the residual are deleted);
     * engine-tier tables built FROM these
     * arrays (dispatch tiers, generated-class statics, the materialized
     * 2D stop-mask copies) are disclosed construction-time constants
     * outside the budget — the r11 scope line, see {@link io.github.jemmix.tdfa.core.budget.Budgets}.
     */
    public long retainedTableBytes() {
        long b = intBytes(stateMeta.length) + intBytes(stateBase.length) + intBytes(stateFinalOpsOff.length)
            + intBytes(stateEntryMask.length) + intBytes(stateAcceptMask.length) + intBytes(ranges.length)
            + intBytes(entryHiPrefix.length) + intBytes(ops.length);
        if (stateFinalOpsByMask != null) {
            b += intBytes(stateFinalOpsByMask.length);
        }
        if (stopOnAcceptMask != null) {
            b += intBytes(stopOnAcceptMask.length);
        }
        if (stopMaskUniform != null) {
            b += 16 + stopMaskUniform.length;
        }
        if (wordRanges != null) {
            b += intBytes(wordRanges.length);
        }
        if (fixedBase != null) {
            b += intBytes(fixedBase.length);
        }
        if (fixedOffset != null) {
            b += intBytes(fixedOffset.length);
        }
        if (wholeRanges != null) {
            b += intBytes(wholeRanges.length) + intBytes(wholeBase.length) + intBytes(wholeCount.length)
                + intBytes(wholeHiPrefix.length);
        }
        return b;
    }

    private static long intBytes(int cells) {
        return 16L + 4L * cells;
    }

    /**
     * Whether whole-input walks ({@code matchWhole}) are EXACT on this
     * artifact: either the pike cut never deleted a continuation, or the
     * partial-whole side table recorded every cut context's uncut
     * transitions (complete exploration). The facade relies on this:
     * after {@link Determinizer#compileWithWholeSide} (which always requests the
     * side), false means the side was abandoned and the compile REJECTS
     * — no second cut-free determinization is attempted.
     */
    public boolean wholeWalkExact() {
        return !pikeCutMatters || (wholeRanges != null && wholeSideComplete);
    }

    /**
     * The partial-whole side table's flat entries ([lo, hi, target,
     * opsOff, requiredMask] quintets), or null when absent. Defensive copy.
     */
    public int[] wholeRanges() {
        return wholeRanges == null ? null : wholeRanges.clone();
    }

    /**
     * [state] → base index into {@link #wholeRanges()}, or -1. Null when
     * no side table. Defensive copy.
     */
    public int[] wholeBase() {
        return wholeBase == null ? null : wholeBase.clone();
    }

    /**
     * [state] → whole-side entry count. Null when no side table. Defensive copy.
     */
    public int[] wholeCount() {
        return wholeCount == null ? null : wholeCount.clone();
    }

    // ===== compile-knob policy =====
    //
    // Every tdfa.* knob that steers COMPILATION is read once per
    // compilation (at the pipeline stage that consumes it), never frozen in
    // a static initializer: setting a property takes effect on the next
    // compile in the same JVM, and tests can vary knobs without forking.
    // Knobs and their sites:
    //   tdfa.budget.compile.memory / .compute               (budgets, Budgets —
    //   tdfa.budget.runtime.memory                            all caps derive)
    //   tdfa.nominimize, tdfa.minimize.max, tdfa.noregopt, tdfa.regopt.max,
    //   tdfa.debug, tdfa.debug.closure,
    //   tdfa.debug.finals                          (compile)
    //   tdfa.engine                                                 (facade, per compile)
    // The derived determinization caps (states/kernels/closure/cfg-edges)
    // are
    // all linear functions of the two compile budgets / the runtime budget
    // through the weight model (BudgetWeights) — one knob per resource, so
    // the caps can never drift out of sync with the budgets that derive
    // them. The only frozen reads are RUNTIME diagnostics on hot loops
    // (TdfaRunner.WTRACE) and the tdfa.asm.dump emission switch — see
    // those sites. tdfa.debug has three readers (Tdfa, TdfaCompiler.Builder,
    // Tnfa) and all read fresh, once per compile — a frozen read anywhere
    // would produce partial debug output whenever the property is set
    // after class init.

}
