package io.github.jemmix.tdfa.core.determinize;

import io.github.jemmix.tdfa.core.ast.CharClass;
import io.github.jemmix.tdfa.core.budget.BudgetWeights;
import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.PatternTooLargeException;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.dfa.DfaStateBuilder;
import io.github.jemmix.tdfa.core.dfa.Range;
import io.github.jemmix.tdfa.core.report.CompileObserver;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;

import static io.github.jemmix.tdfa.core.dfa.Tdfa.NEVER_STOP;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_APPEND_POS;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_COPY;

/**
 * Determinization half of the TDFA compile (paper §3): subset construction
 * from the TNFA plus the per-state tables derived from the kernels —
 * entry/accept masks, the position-aware Perl stop-on-accept table, and the
 * final-φ variants of accepting states. Produces a {@link DeterminizedDfa};
 * register optimization, flat-array materialization and minimization run in
 * {@link TdfaMaterializer} on that value.
 *
 * <p>Lifetime: every field here is determinization-phase state (work list,
 * interning index, ε-closure scratch, kernels). The instance becomes
 * unreachable the moment {@link #compile} returns, so the memory-heavy
 * phase data is collectable before the flat-array phase begins — no
 * explicit release of anything, the phase boundary IS the lifetime
 * boundary.
 */
final class TdfaCompiler {
    static final int[] EMPTY = new int[0];
    /** Regions larger than this are conservatively not gateable (see
     *  regionSymbolAcyclic — the dense cycle analysis is O(n³/64)). */
    private static final int MAX_GATE_REGION = 1024;

    /** The exit-gate lookahead's node cap: the seed field the materializer
     *  packs into stateMeta is 11 bits (bits 21-31). */
    static final int MAX_GATE_NODES = 1 << 11;
    static final int TAG_POS = 1;
    /**
     * Hash-consed tag-history table backing Config.h/.l ids.
     */
    final HistTable hist = new HistTable();

    final Tnfa nfa;
    final int tags;
    /**
     * Compile work budget: every unbounded loop ticks it (nested-
     * quantifier bombs churn fixpoints without growing output —
     * the state/kernel caps never trip). The same meter also covers the
     * post-determinization stages (handed on by the compile entry points).
     * Non-final: the secondary partial-whole phase swaps in its child
     * meter for its duration (see {@link #wholeSidePass}) so the side
     * exploration is bounded independently and can be abandoned on
     * exhaustion without draining the stages that follow.
     */
    WorkMeter meter;

    final int[] initialRegisters;
    final int[] finalRegisters;
    /**
     * Equivalence-class breakpoints across the BMP.
     */
    final int[] breakpoints;
    /**
     * If true, leftmost-longest semantics (keep stepping past accepts); if false, Perl leftmost-first (suppress lower-priority paths past an accept).
     */
    final boolean longest;
    /**
     * Multi-valued compile (BT22 §3.1, from {@link Tnfa#multiValuedTags}):
     * {@code transition_regops} emits an APPEND op per POSITIVE history
     * occurrence (negative tags never enter histories — the engine's re2j
     * contract keeps a capture once set, so multi-valued lists record only
     * real participations), and tryMap rewrites append chains like any
     * other op (mapped chains become the self-append trivial cycles the
     * paper's topological sort ignores).
     */
    final boolean multi;
    /**
     * Pike-cut-free determinization (see {@link Determinizer#compileUnpruned}):
     * stepping follows every alive config, never cutting below an accept.
     * Used for the whole-match artifact; find() may share it iff the
     * {@link DeterminizedDfa#pikeCutMatters} predicate comes out false.
     */
    final boolean unpruned;
    /**
     * The partial-whole side table is recorded for this compile: a
     * {@link CompileMode#PERL_WHOLE} build (the facade's one-artifact
     * build, {@link Determinizer#compileWithWholeSide}; find-only consumers never
     * do — the side has no reader there). Every cut context then also
     * contributes its UNCUT transitions to the source state's whole list
     * (see {@link DfaStateBuilder#wholeRanges}), so one artifact serves
     * find() AND whole-input walks. When the bounded exploration is
     * abandoned over budget ({@link #wholeAbandoned}), the facade
     * rejects the compile — the whole surface did not build.
     */
    final boolean wholeSide;
    /**
     * True once the whole side was abandoned (its bounded exploration
     * exceeded the side meter or the RAM charge): every recorded whole
     * list is stripped and later cut contexts record nothing — the
     * artifact is a plain pruned one and whole walks on it are NOT exact.
     */
    boolean wholeAbandoned;
    /**
     * The rejection that caused {@link #wholeAbandoned} (null when the
     * RAM pre-check tripped); reported through the observer.
     */
    Exception abandonCause;
    /**
     * The secondary phase's meter (half the compile's remaining ticks at
     * pass start; see {@link #wholeSidePass}).
     */
    WorkMeter wholeMeter;
    /**
     * Multimap from DFA-state shape key to the list of DFA-state IDs that
     * share that shape. The paper's {@code map}+{@code topological_sort}
     * dedup collapses states with identical (NFA-state-set, lookahead-tag,
     * emptyMask, pri) signature; register-renaming via
     * {@link TdfaStateIndex#tryMap}
     * handles the case where the same shape is reached with different
     * register assignments.
     *
     * <p>Storing ALL same-shape state IDs (not just the first one) keeps
     * {@link TdfaStateIndex#addState} expected-O(1) per call. A single-entry map
     * would degrade addState to an O(n²) scan over all known states
     * whenever the hash-bucket primary candidate fails tryMap — or, worse,
     * whenever the shape is brand-new (hash-miss), because the fallback
     * can't tell there is nothing to find. On wide alternations (e.g. a
     * 2 663-branch dictionary) that scan fires on every call without
     * matching and dominates compile wall time (measured ~13 s of ~14 s).
     */
    final TdfaStateIndex index = new TdfaStateIndex(this);

    final TdfaFinalVariants variants = new TdfaFinalVariants(this);
    /**
     * Determinization budget — re2c's design verbatim (its src/dfa/determinization.cc:
     * "Abort if TDFA grows too fast (either in the number of states, or in the total
     * size of all state kernels which may have many TNFA substates)"; constants.h:
     * {@code MAX_DFA_STATES = 100*1000}, {@code MAX_DFA_SIZE = 50*1000*1000}). A
     * pattern whose DFA exceeds the budget fails compilation with a clean
     * "pattern too large" error instead of burning unbounded time/heap (the
     * reference implementation rejects e.g. two-site {@code [^]{0,16}x[^]{0,16}}
     * outright; ours determinizes that family compactly but still caps the
     * intrinsically-huge cross-products like rebar's
     * {@code [\s\S]{0,100}Result[\s\S]{0,100}} — a 200 K+-state minimal DFA).
     * All caps are DERIVED per compile from the RAM budget
     * ({@link Budgets#compileMemoryBytes()}) through {@link BudgetWeights}
     * — raise {@code -Dtdfa.budget.compile.memory} for heavier legitimate
     * use (with heap); defaults leave the largest legit in-corpus pattern
     * (dictionary, 19.6 K pre-min states) ample headroom. Perl-mode
     * compiles add the stop-table per-state weight (see {@link
     * Budgets#maxDfaStates(int)}); assigned in the constructor.
     */
    final int maxStates;
    /**
     * Memory-bound: each kernel config is a live Config (~80 B boxed all-
     * in: lists, intern table, builders — the measured weight behind
     * {@link BudgetWeights#KERNEL_CONFIG_BYTES}) PLUS its int[tags]
     * register slice (4 B/tag): a many-group pattern's configs scale
     * with the capture count. The cap keeps every measured legit shape
     * (e.g. (a{1,50}){1,50}'s family far below it) and clean-rejects
     * nested-counted bombs on the RAM budget instead of OOM-ing. The
     * check itself compares the WEIGHTED total against the compile RAM
     * budget (see kernelsWeighted).
     */
    final long maxKernelsTotal = Budgets.maxKernelConfigs();
    /**
     * Per-config weight this compile charges (see maxKernelsTotal).
     * Assigned in the constructor (needs the final tags count).
     */
    final int kernelConfigBytes;
    /**
     * Per-kernel spike bound in WEIGHTED bytes (see
     * {@link Budgets#maxClosureSpikeBytes()}):
     * the totals cap only counts AFTER addState, so one closure of a
     * nested-counted bomb could exhaust the heap on its own. Checked
     * while the closure is built.
     */
    final long maxClosureBytes;
    /**
     * Number of breakpoint cells (cells = equivalence classes between adjacent breakpoints).
     */
    final int cellCount;
    /**
     * Cells per state in the posFlags-indexed tables (stop rows, final-φ
     * variants): 64, or 128 when the NFA gates any ε-edge on
     * {@link Tnfa#FINAL_END} (the plain-{@code $} bit — never present
     * when END_OF_TEXT_ONLY is set, whose artifacts keep the 64-cell
     * stride bit-for-bit). Derived from the NFA's actual masks, not from
     * the semantics axis alone, so an axis-unset pattern without plain
     * {@code $} stays 64-wide.
     */
    final int posFlagCells;
    /** Possessive forks of the compiled TNFA — 0 for the overwhelming
     *  majority of patterns, and every fork-mechanism site fast-paths on
     *  it (docs/possessive-quantifiers.md). */
    final int possessiveForks;
    /** Forks whose construct is a REPEATED loop (a possessive +/* / {n,}
     *  tail: they own an ITERATE-stamped back edge). Their give-back fires
     *  at the CLOSURE's iterate-edge crossing (an iteration completing),
     *  not at the step — a body member merely stepping is not completion
     *  (the iteration may still fail mid-way, and the exit must live:
     *  {@code (?:(?>[ab])a)++b} on "aab"). Non-loop forks (atomic groups,
     *  QUEST bodies, the bounded wrap) keep the step-time fire. */
    int loopForks;
    /** E9: per cutReject fork, the ε-closure of its rank-0 entry edge —
     *  the {@code \X} alternation head (see the constructor). A config
     *  carrying the fork's body bit INSIDE the zone is the atom's ENTRY
     *  (unconsumed); OUTSIDE it the config is mid-cluster (consumed). Null
     *  when the pattern has no {@code \X}. */
    private final boolean[][] cutEntryZone;
    /** Every fork's entry zone: the ε-closure of its rank-0 entry edge
     *  (see the constructor); row null for a fork with no rank-0 edge. */
    private final boolean[][] forkEntryZone;

    /** Per fork, its FRESH-entry states (see the constructor): the entry
     *  zone's states no path inside the body leads back to. */
    private final boolean[][] forkFreshEntry;

    /** Bit f = fork f's body can match empty (see the constructor). */
    private final int forkNullableBodies;
    /**
     * The possessive-exit completion gate's fork set: bit f = fork f's
     * body region (the sub-automaton between its BODY edge and its
     * boundary edges) contains no cycle through a symbol edge — the
     * "just exponential" growth class (a fixed bound W on one
     * iteration's width). For such forks, an accept through the fork's
     * pure-exit while the fork's body is live in the kernel can be
     * gated exactly: the lookahead "does the pending iteration
     * complete over the actual input" is a bounded forward simulation
     * (see buildExitGates). Variable-width forks (an inner loop in the
     * body) are NOT gateable — measured, their races do not manifest
     * (the 576-cell possessive neighborhood: every variable-width
     * shape passes), so they neither gate nor refuse.
     */
    final int gateableForks;
    /**
     * Sub-simulation mode for the exit-gate lookahead (see
     * {@link #buildExitGates}): the fork whose boundary edges the
     * closure must NOT cross — leaving the construct drops the config
     * from the simulation — and whose ITERATE edge records completion
     * instead of traversing. {@code -1} = off (the main
     * determinization; every edge crossable).
     */
    int simFork = -1;
    /**
     * Set by {@link #epsilonClosure} when the {@link #simFork}'s ITERATE
     * edge is crossed — one pending iteration COMPLETES over the
     * simulated input. Only counted when {@link #simCountCompletion} (the
     * seed closure's boundary crossings are the next iteration's ENTRY,
     * not completions — see epsilonOf). Reset by the sub-simulation
     * driver before each closure call; read after.
     */
    boolean simCompleted;
    /** Whether the current sub-simulation closure counts ITERATE
     *  crossings as completions (see epsilonOf). */
    boolean simCountCompletion;
    /**
     * The possessive-exit gates built by this compile: [state] → the
     * seed node of the state's completion lookahead, or -1 when the
     * state's accepts are ungated. Packed into stateMeta bits 20-31 by
     * the materializer (bit 20 = gated, bits 21-31 = the seed node id,
     * so the minimizer's attribute signature carries it for free).
     */
    int[] gateSeeds;
    /**
     * The gate lookahead nodes' transition rows, as {@code (lo, hi,
     * next)} triples in codepoint space (the runner consults one row
     * per codepoint, linear over the node's few rows). {@code next ==
     * -1} = the body died (the gated accept commits).
     */
    int[] gateRows;
    /** Per gate node: the offset of its rows in {@link #gateRows}. */
    int[] gateRowOff;
    /** Per gate node: its row count (0 = a terminal node). */
    int[] gateRowCount;
    /** Per gate node: 1 = the pending iteration COMPLETES here (the
     *  gated accept is suppressed — java's possessive kill). */
    byte[] gateDone;
    /**
     * Number of distinct active edge sets.
     */
    final int activeSetCount;
    /**
     * Per-compile read (knob policy: Tdfa javadoc).
     */
    final boolean debug = Boolean.getBoolean("tdfa.debug");
    int[][] epsOut;
    int[][] symOut;
    /**
     * Per-state popped-mask bitsets for the closure's subsumption cut (see epsilonClosure).
     */
    long[] maskBitset;
    /** Words per state in {@link #maskBitset} — sized from the compile's
     *  highest mask bit (3 for stock families, more for scoped-{@code (?d)}
     *  compiles; see the constructor). */
    int maskWords;

    int[] maskEpoch;
    int epochCtr;
    /**
     * Family 6 cut attribution: the lookahead-history id of the FIRST
     * config popped at each NFA state in the current closure (epoch-
     * guarded like {@link #maskEpoch}). The writes a dying re-entry path
     * added SINCE that first pop are the dying cycle's own — mentions
     * inherited from the seed's l (writes of EARLIER positions, e.g.
     * {@code ((a)*)*}'s inner iteration that closed last position) are
     * not, and crediting them would surface groups whose iteration never
     * re-entered (the JDK keeps the inner {@code (a)} at its last
     * consuming span there).
     */
    int[] firstPopL;
    int[] firstPopLEpoch;
    /**
     * Family 6 sub-family B (EMPTY_ITERATION_SPANS, unset side): the
     * surfaced-final tags ({@link Tnfa#surfaceFinalTags}), or null on
     * the axis-set / B-mark-free compiles — gates every cut-recording
     * branch below to a single null test.
     */
    final boolean[] surfaceTags;
    /**
     * Per-closure scratch for the cut recording: flattened
     * {@code (tag, assertionMask)} pairs of surfaced-final CLOSE tags
     * whose zero-width re-entry died at the closure's subsumption cut
     * (or exact (state,mask) revisit). Reset at every epsilonClosure
     * entry; bound by the number of distinct B-groups × masks — tiny in
     * practice, grown geometrically when not.
     */
    int[] cutScratch;
    int cutScratchN;
    /**
     * Per-ACCEPTING-state merged cut records (state id → flattened
     * {@code (tag, mask)} pairs, deduped) — the sub-family B surfacing
     * overrides in {@link TdfaFinalVariants}. Null array entry = no cut.
     * Identical kernels produce identical closures (the DFS is a pure
     * function of the config sequence), so dedup-hit bindings re-write
     * the same pairs — binding after every addState is idempotent.
     */
    int[][] cutOverrideByState;
    /**
     * One {@link Kernel} per DFA state: the subset-construction closure in
     * boxed form, or its (state, emptyMask) projection once a tagless
     * compile has finished the state.
     */
    final List<Kernel> kernels = new ArrayList<>();
    /**
     * Seed configs (pre-closure) for each DFA state, used to compute per-state
     * DFS order (stopOnAccept). Stored ONLY for accepting Perl-mode states:
     * as {@code int[]} of states (arrival order) on tagless compiles, as
     * {@code List<Config>} otherwise. Null for the rest — retaining seeds
     * for all states costs ~22 M extra Config objects on a 234 K-state
     * bounded-repeat determinization and nothing reads them.
     */
    final List<Object> stateSeeds = new ArrayList<>();

    final BitSet accept = new BitSet();
    /** E7: accepting states whose accept configs carry a cutReject fork's
     *  exit bit (the \X cluster's exits) — see computeStateTables. Flows to
     *  the materializer's stateMeta bit 17. */
    final BitSet cutRejectAccept = new BitSet();
    /** E9: states with CONSUMED configs of a cutReject fork (the \X
     *  cluster's body bits, outside the fork's entry zone) — the atom's
     *  post-entry states. Flows to stateMeta bit 18; the flag probes
     *  silence their end reads (java's \X is one node whose scan is capped
     *  at the region end — it does not probe past it the way a real loop
     *  does). */
    final BitSet cutRejectInternal = new BitSet();
    /** E7: states with CONSUMED cut-fork code points, no entry exemption
     *  (a loop's next-iteration entry does not suppress it — the \X+
     *  give-back states stay checked). Flows to stateMeta bit 19; the E7
     *  boundary check pins itself to the atom's exit by requiring it
     *  beside the accept mark (bit 17). */
    final BitSet cutRejectConsumed = new BitSet();
    final BitSet processed = new BitSet();
    /**
     * Primary-phase states where some live context's pike cut deleted
     * continuations — the seeds of the secondary whole-side sweep. Their
     * boxed kernels are retained on tagless compiles (packed kernels
     * cannot re-derive the live contexts the sweep needs).
     */
    final BitSet cutStates = new BitSet();
    /**
     * True while the secondary (partial-whole side) phase runs: cut
     * states' processState interleaves the whole-list emission, and the
     * cut recording is off (only primary-phase cuts seed the sweep).
     */
    boolean secondaryPhase;
    final List<DfaStateBuilder> builders = new ArrayList<>();
    final Deque<Integer> work = new ArrayDeque<>();
    /**
     * Global register allocator counter; bumped monotonically across all states.
     */
    int nextReg;

    /**
     * Running sum of closure (kernel) sizes — re2c's kernels_total.
     */
    long kernelsTotal = 0;
    /**
     * Running sum of closure sizes in weighted bytes (per-config weight
     * is tag-aware; see kernelConfigBytes), against the compile RAM
     * budget. Tagless compiles: identical accounting to kernelsTotal.
     */
    long kernelsWeighted = 0;
    /**
     * Live boxed Range entries across all builders, in weighted bytes
     * (addRange coalesces inline, so this tracks the post-coalesce
     * live set), against the compile RAM budget.
     */
    long boxedRangeBytes = 0;
    /**
     * Per breakpoint cell: bitset of active symbol-edge ids (edges whose class matches the cell's representative).
     */
    long[][] rangeActiveEdges;
    /**
     * Interned id of cell bi's active edge set (equal sets share the id).
     */
    int[] activeSetId;
    /**
     * Scratch for computePerStateOrder: reused across the 64-mask loop and states.
     */
    private int[] psoOrder;

    private boolean[] psoVisited;
    private int[] psoStack;

    /**
     * Scratch for topologicalSort: {@code topoReads[r]} is the Algorithm-6
     * reader count (zeroed back via {@code topoTouched} after each call —
     * the register universe is global and grows with the DFA, so clearing
     * the whole array per attempt would be a cliff); {@code topoRemoved}/
     * {@code topoOut} stage the peel. Single-threaded, single-caller
     * (tryMap) — plain reuse is safe.
     */
    private int[] topoReads;

    private int[] topoTouched;

    private boolean[] topoRemoved;

    private int[][] topoOut;

    /**
     * @param sharedMeter the compile's work-budget ledger. One meter spans
     *        the whole compile: this class ticks it during determinization
     *        and hands the same instance on to the post-determinization
     *        stages, so a single CPU budget covers the entire pipeline.
     * @param mode the determinization mode (see {@link CompileMode}) — the
     *        whole side is recorded only for {@link CompileMode#PERL_WHOLE};
     *        find-only consumers pass {@link CompileMode#PERL_PRUNED} — the
     *        side has no reader there.
     */
    TdfaCompiler(Tnfa nfa, CompileMode mode, WorkMeter sharedMeter) {
        boolean longestMatch = mode == CompileMode.POSIX;
        this.nfa = nfa;
        this.tags = nfa.tagCount;
        this.meter = sharedMeter;
        this.kernelConfigBytes = BudgetWeights.KERNEL_CONFIG_BYTES + BudgetWeights.KERNEL_REG_TAG_BYTES * this.tags;
        this.maxStates = Budgets.maxDfaStates(longestMatch ? 0 : BudgetWeights.STOP_TABLE_STATE_BYTES);
        this.epsOut = sortedOutgoing(nfa.epsFrom, nfa.epsPri);
        this.symOut = plainOutgoing(nfa.symFrom);
        // The popped-mask bitset indexes masks BY VALUE (bit m = value m):
        // the word count must cover the highest bit any ε-edge carries —
        // 3 words for the stock families, 33 when a scoped-(?d) compile
        // consults the unix family (bit 2048). Paid only by those compiles.
        int maxMaskBit = 63;
        for (int mask : nfa.epsEmptyMask) {
            if ((mask & ~0x7FFF) != 0) {
                // visitKey packs the mask in 15 bits (through
                // FINAL_END_OTHER, bit 14): a higher assertion bit means a
                // new Tnfa constant landed without widening the key — fail
                // loudly rather than silently merging closure configs.
                throw new IllegalStateException("assertion mask exceeds visitKey's 15-bit field: " + mask);
            }
            while (mask > maxMaskBit) {
                maxMaskBit = (maxMaskBit << 1) | 1; // round to 2^k-1
            }
        }
        if (nfa.stateCount >= (1 << 25)) {
            // visitKey's state field is 25 bits. The compile RAM budget
            // trips orders of magnitude below 2^25 kernels (each kernel's
            // boxed configs alone cost tens of bytes), so this is an
            // invariant guard, not a reachable budget check.
            throw new PatternTooLargeException("pattern too large: NFA exceeds the closure visit key's state field");
        }
        this.maskWords = maxMaskBit / 64 + 1;
        this.maskBitset = new long[nfa.stateCount * maskWords];
        this.firstPopL = new int[nfa.stateCount];
        this.firstPopLEpoch = new int[nfa.stateCount];
        this.surfaceTags = nfa.surfaceFinalTags;
        this.maskEpoch = new int[nfa.stateCount];
        this.initialRegisters = new int[tags];
        this.finalRegisters = new int[tags];
        for (int t = 0; t < tags; t++) {
            initialRegisters[t] = t;
        }
        for (int t = 0; t < tags; t++) {
            finalRegisters[t] = tags + t;
        }
        this.breakpoints = computeBreakpoints();
        this.longest = longestMatch;
        this.multi = nfa.multiValuedTags;
        this.unpruned = mode == CompileMode.UNPRUNED;
        // The side is recorded only for the PERL_WHOLE mode (the facade
        // always requests it, find-only tiers never do).
        this.wholeSide = mode == CompileMode.PERL_WHOLE;
        this.maxClosureBytes = Budgets.maxClosureSpikeBytes();
        this.cellCount = breakpoints.length - 1;
        this.activeSetCount = precomputeActiveSets(cellCount);
        // 2^(position bits): 6 shared bits, +FINAL_END (bit 64) on plain-$
        // compiles, +PREV_MATCH_END (bit 128) on \G compiles — the cell
        // index is the posFlags VALUE, so the dimension's bit must be
        // addressable: \G always means 256 cells (with or without
        // FINAL_END — 2^8 covers both).
        this.posFlagCells = posFlagCellsOf(nfa);
        this.possessiveForks = nfa.possessiveForks;
        // LOOP forks: those with an ITERATE-stamped (rank 2) back edge. The
        // scan is over ε-edges once per compile; the give-back's firing site
        // differs per fork kind (see loopForks' javadoc).
        for (int e = 0; e < nfa.epsForkRole.length; e++) {
            int role = nfa.epsForkRole[e] - 1;
            if (role >= 0 && (role & 3) == 2) {
                this.loopForks |= 1 << (role >>> 2);
            }
        }
        // E9 + the cross-invocation rule: the per-fork ENTRY zones — the
        // ε-closure (symbol-free) of each fork's rank-0 entry edge —
        // computed once here for every fork. A config carrying the fork's
        // body bit INSIDE the zone is at one of the construct's entry
        // states. E9's consumers (computeStateTables' state mark, bit 18:
        // the atom's post-entry configs; allStepInternal's per-TRANSITION
        // silencing flag) read it for the \X wraps as before.
        //
        // forkFreshEntry / forkNullableBodies — the cross-invocation rule.
        // A fork's two commit rules (the closure's alternation commit, the
        // step's give-back) kill a body member or an exit of the SAME
        // invocation: java's atomic/possessive construct commits to its
        // own first completing alternative and never gives its own exit
        // back. Two threads can enter the SAME construct at one position
        // by different routes — a?(?>a|..)b on "abb": the greedy thread
        // takes the a and enters the group at 1, the skip thread entered
        // at 0 and has completed — and the rules, reading only the fork's
        // bits, killed the other invocation's exit (java matches [0,2);
        // both engine tiers found nothing). A body member that has
        // consumed NOTHING of its own cannot be the same invocation as any
        // exit beside it when the body cannot match empty: such a member
        // fires neither rule. "Consumed nothing" is read off the NFA — the
        // FRESH-entry states, the zone's states no path inside the body
        // leads back to. A body with an inner loop re-visits its entry
        // zone after consuming ((?>a+) is back at its first-symbol state):
        // those states are not fresh and keep firing ((?>a+)a on "aa" must
        // not match).
        // forkNullableBodies: bit f = the exit edge is ε-reachable from the
        // body entry (a?+, a*+, the {0,n}+ wrap, (?>a*|b)) — an unconsumed
        // member and an exit of ONE invocation can share a kernel there,
        // so the rule stays off; so it does for a fork with no rank-0 edge.
        this.forkEntryZone = new boolean[possessiveForks][];
        this.forkFreshEntry = new boolean[possessiveForks][];
        int nullableBodies = 0;
        for (int f = 0; f < possessiveForks; f++) {
            int want = (f << 2) + 1; // rank 0 (the construct's entry edge) stored +1
            ArrayDeque<Integer> q = new ArrayDeque<>();
            boolean[] z = new boolean[nfa.stateCount];
            for (int e = 0; e < nfa.epsForkRole.length; e++) {
                if (nfa.epsForkRole[e] == want) {
                    int t = nfa.epsTo[e];
                    if (!z[t]) {
                        z[t] = true;
                        q.push(t);
                    }
                }
            }
            if (q.isEmpty()) {
                nullableBodies |= 1 << f;
                continue;
            }
            boolean nullable = false;
            int exitRole = (f << 2) + 2; // rank 1 (EXIT) stored +1
            while (!q.isEmpty()) {
                int st = q.pop();
                for (int idx : epsOut[st]) {
                    if (!nullable && nfa.epsForkRole[idx] == exitRole) {
                        nullable = true; // the exit's source is ε-reachable: an empty body
                    }
                    int t = nfa.epsTo[idx];
                    if (!z[t]) {
                        z[t] = true;
                        q.push(t);
                    }
                }
            }
            this.forkEntryZone[f] = z;
            if (nullable) {
                nullableBodies |= 1 << f;
                continue;
            }
            // The re-enterable zone states: every state a path from the
            // zone reaches through a symbol edge (then ε) inside the body
            // region — never crossing the fork's own role edges.
            boolean[] seen = new boolean[nfa.stateCount];
            boolean[] again = new boolean[nfa.stateCount];
            for (int st = 0; st < nfa.stateCount; st++) {
                if (z[st]) {
                    seen[st] = true;
                    q.push(st);
                }
            }
            while (!q.isEmpty()) {
                int st = q.pop();
                meter.tick();
                for (int idx : symOut[st]) {
                    int t = nfa.symTo[idx];
                    if (!seen[t]) {
                        seen[t] = true;
                        q.push(t);
                    }
                    again[t] = true;
                }
                for (int idx : epsOut[st]) {
                    int role = nfa.epsForkRole[idx] - 1;
                    if (role >= 0 && (role >>> 2) == f) {
                        continue; // the construct's boundary
                    }
                    int t = nfa.epsTo[idx];
                    if (again[st]) {
                        again[t] = true;
                    }
                    if (!seen[t]) {
                        seen[t] = true;
                        q.push(t);
                    }
                }
            }
            boolean[] fresh = new boolean[nfa.stateCount];
            for (int st = 0; st < nfa.stateCount; st++) {
                fresh[st] = z[st] && !again[st];
            }
            this.forkFreshEntry[f] = fresh;
        }
        this.forkNullableBodies = nullableBodies;
        this.cutEntryZone = nfa.cutRejectForks != 0 ? this.forkEntryZone : null;
        // The exit-gate's gateable forks (see gateableForks): non-cutReject
        // forks whose body region is symbol-acyclic. The region = the
        // states reachable from the fork's BODY (rank-0) edge targets
        // without crossing any of the fork's own role edges (BODY re-entry
        // included) — one iteration of the construct. A cycle through a
        // symbol edge inside means the iteration's width is unbounded: no
        // bounded lookahead exists, and (measured, the 576-cell possessive
        // neighborhood) the race does not manifest for those shapes — no
        // gate, no refusal.
        int gateable = 0;
        if (possessiveForks > 0) {
            for (int f = 0; f < possessiveForks; f++) {
                if ((nfa.cutRejectForks & (1 << f)) != 0) {
                    continue; // the \X wraps: owned by the guard + E7/E9
                }
                if (regionSymbolAcyclic(f)) {
                    gateable |= 1 << f;
                }
            }
        }
        this.gateableForks = gateable;
    }

    /** Whether an unconsumed pure-body member of fork {@code f} at NFA
     *  state {@code st} may fire the fork's commit kills (the closure's
     *  alternation commit, the step's give-back): only outside its
     *  FRESH-entry states, or when the body is nullable (a same-invocation
     *  exit can share the kernel — see forkNullableBodies). */
    private boolean zoneBodyFires(int f, int st) {
        if ((forkNullableBodies & (1 << f)) != 0) {
            return true;
        }
        boolean[] fresh = forkFreshEntry[f];
        return fresh == null || !fresh[st];
    }

    /**
     * One fork's body region is free of cycles through symbol edges (the
     * "just exponential" growth class — see gateableForks). The region:
     * BFS from the fork's rank-0 (BODY) edge targets over ε and symbol
     * edges, never crossing an ε-edge whose role names THIS fork (its
     * EXIT/ITERATE/ENTER edges are the construct's boundaries; a nested
     * fork's role edges are internal and crossed freely). Cycle test:
     * full reachability over the region's edges (bitset per state, the
     * region is bounded by the pattern's own size; regions beyond
     * MAX_GATE_REGION states are conservatively NOT gateable), then a
     * symbol edge (u→v) is cyclic iff v reaches u.
     */
    private boolean regionSymbolAcyclic(int fork) {
        // Roots: the targets of this fork's rank-0 edges.
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        BitSet region = new BitSet();
        for (int e = 0; e < nfa.epsForkRole.length; e++) {
            int role = nfa.epsForkRole[e] - 1;
            if (role >= 0 && (role >>> 2) == fork && (role & 3) == 0) {
                int t = nfa.epsTo[e];
                if (!region.get(t)) {
                    region.set(t);
                    queue.push(t);
                }
            }
        }
        if (region.isEmpty()) {
            return false; // no body edge found (a shape we do not model): no gate
        }
        // BFS the region, never crossing this fork's own role edges.
        while (!queue.isEmpty()) {
            int st = queue.pop();
            meter.tick();
            for (int idx : epsOut[st]) {
                int role = nfa.epsForkRole[idx] - 1;
                if (role >= 0 && (role >>> 2) == fork) {
                    continue; // the construct's boundary edge
                }
                if (nfa.epsEmptyMask[idx] != 0) {
                    // An assertion gate inside the body: the lookahead
                    // simulation steps without position flags, so a gated
                    // body's completion is not decidable from the lookahead
                    // alone — no gate (conservative; today's behavior).
                    return false;
                }
                int t = nfa.epsTo[idx];
                if (!region.get(t)) {
                    region.set(t);
                    queue.push(t);
                }
            }
            for (int idx : symOut[st]) {
                int t = nfa.symTo[idx];
                if (!region.get(t)) {
                    region.set(t);
                    queue.push(t);
                }
            }
        }
        int n = region.length();
        if (n > MAX_GATE_REGION) {
            return false; // too large to analyze densely: no gate (conservative)
        }
        // Dense reachability over the region's edges: reach[s] = the set of
        // states s can reach (excluding itself unless on a cycle).
        long[][] reach = new long[n][(n + 63) >> 6];
        int[] id = new int[nfa.stateCount];
        int next = 0;
        for (int s = region.nextSetBit(0); s >= 0; s = region.nextSetBit(s + 1)) {
            id[s] = next++;
        }
        // Direct edges.
        for (int s = region.nextSetBit(0); s >= 0; s = region.nextSetBit(s + 1)) {
            int si = id[s];
            for (int idx : epsOut[s]) {
                int role = nfa.epsForkRole[idx] - 1;
                if (role >= 0 && (role >>> 2) == fork) {
                    continue;
                }
                int t = nfa.epsTo[idx];
                if (region.get(t)) {
                    reach[si][id[t] >> 6] |= 1L << (id[t] & 63);
                }
            }
            for (int idx : symOut[s]) {
                int t = nfa.symTo[idx];
                if (region.get(t)) {
                    reach[si][id[t] >> 6] |= 1L << (id[t] & 63);
                }
            }
        }
        // Transitive closure by iteration (the region is small; a work-list
        // would be faster but this is compile-once code).
        boolean changed = true;
        while (changed) {
            changed = false;
            meter.tick(n);
            for (int a = 0; a < n; a++) {
                for (int b = 0; b < n; b++) {
                    if ((reach[a][b >> 6] & (1L << (b & 63))) != 0) {
                        for (int w = 0; w < reach[a].length; w++) {
                            long before = reach[a][w];
                            reach[a][w] |= reach[b][w];
                            if (reach[a][w] != before) {
                                changed = true;
                            }
                        }
                    }
                }
            }
        }
        // A symbol edge (u→v) inside the region is on a cycle iff v reaches u.
        for (int s = region.nextSetBit(0); s >= 0; s = region.nextSetBit(s + 1)) {
            int si = id[s];
            for (int idx : symOut[s]) {
                int t = nfa.symTo[idx];
                if (region.get(t) && (reach[id[t]][si >> 6] & (1L << (si & 63))) != 0) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Whether any ε-edge of {@code nfa} is gated on {@link Tnfa#FINAL_END}
     *  (see {@link #posFlagCells}). */
    private static boolean usesFinalEnd(Tnfa nfa) {
        for (int mask : nfa.epsEmptyMask) {
            if ((mask & Tnfa.FINAL_END) != 0) {
                return true;
            }
        }
        return false;
    }

    /** The posFlagCells for a compile: the cell index is the posFlags VALUE,
     *  so the highest CONSULTED bit must be addressable — the bits are
     *  assigned in order (FINAL_END 64, PREV_MATCH_END 128, GRAPH_BOUNDARY
     *  256), and every bit below a consulted one is allocatable whether or
     *  not it is used (a \G artifact without plain-$ still needs 256). */
    private static int posFlagCellsOf(Tnfa nfa) {
        // The cell index IS the posFlags value — the highest bit any
        // ε-edge gate carries must be addressable. Bits are sparse across
        // the families (the OTHER family sits at 4096+), so round the
        // max bit up, not the family count.
        int maxBit = 63; // the six universal bits
        for (int mask : nfa.epsEmptyMask) {
            while (mask > maxBit) {
                maxBit = (maxBit << 1) | 1;
            }
        }
        return Math.max(64, Integer.highestOneBit(maxBit) << 1);
    }

    /** Whether any ε-edge is gated on the OTHER family — an explicit
     *  {@code (?-d)} under a unix-default compile. */
    private static boolean usesOtherFamily(Tnfa nfa) {
        int family = Tnfa.BEGIN_TEXT_OTHER | Tnfa.END_TEXT_OTHER | Tnfa.FINAL_END_OTHER;
        for (int mask : nfa.epsEmptyMask) {
            if ((mask & family) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Whether any ε-edge is gated on the scoped {@code (?d)} unix bit
     *  family (BEGIN/END/FINAL_END_UNIX). */
    private static boolean usesUnixFamily(Tnfa nfa) {
        int family = Tnfa.BEGIN_TEXT_UNIX | Tnfa.END_TEXT_UNIX | Tnfa.FINAL_END_UNIX;
        for (int mask : nfa.epsEmptyMask) {
            if ((mask & family) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Whether any ε-edge of {@code nfa} is gated on {@link Tnfa#GRAPH_BOUNDARY}
     *  ({@code \b{g}} — the boundary's next-cluster scan is op-constant, so
     *  the bit rides the cells like \G's base). */
    private static boolean usesGraphBoundary(Tnfa nfa) {
        for (int mask : nfa.epsEmptyMask) {
            if ((mask & Tnfa.GRAPH_BOUNDARY) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Whether any ε-edge of {@code nfa} is gated on {@link Tnfa#PREV_MATCH_END}
     *  ({@code \G} — the previous-match base; see {@link #posFlagCells}). The
     *  bit's formula is {@code pos == base}, computable wherever the walk's
     *  threaded bases are — so it rides the SAME cell machinery FINAL_END
     *  does, one more dimension. */
    private static boolean usesPrevEnd(Tnfa nfa) {
        for (int mask : nfa.epsEmptyMask) {
            if ((mask & Tnfa.PREV_MATCH_END) != 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Per-cell active symbol-edge sets (see rangeActiveEdges). Each class range
     * [lo, hi] covers a contiguous run of breakpoint cells: lo and hi+1 are
     * themselves breakpoints (they are boundaries of this very class), so the
     * run is exactly [bpIdx(lo), bpIdx(hi+1)-1] — hence one cc.matches probe
     * per cell representative suffices here. Identical sets are interned to a
     * shared id (activeSetId) so the determinize sweep can cache results per
     * distinct set instead of per adjacent cell: the sets interleave along the
     * codepoint line (letter / space / other cells), so adjacency-only reuse
     * would never fire.
     *
     * <p>This precompute is O(cells × edges) cc.matches probes plus one
     * long[words] PER CELL — on class-heavy patterns (tens of
     * thousands of disjoint single-char alternations) that is
     * gigabytes of arrays and 10^10 probes. It is fully
     * budget-visible: the arrays are charged up front against the
     * compile RAM budget (before a single one is allocated), the
     * probe scan and set interning tick the work meter, and
     * interning is hash-based, so no quadratic rescans.
     *
     * @return the number of distinct active edge sets.
     */
    private int precomputeActiveSets(int cells) {
        int edgeCount = nfa.symClass.length;
        int words = (edgeCount + 63) >> 6;
        long activeSetBytes = (long) cells * ((long) words * 8L + BudgetWeights.ACTIVE_CELL_AUX_BYTES);
        long memBudget = Budgets.compileMemoryBytes();
        if (activeSetBytes > memBudget) {
            throw new PatternTooLargeException(
                "pattern too large: breakpoint active-set precompute exceeds the compile memory budget (" + cells
                    + " cells x " + words + " words = " + activeSetBytes + " weighted bytes — raise -D"
                    + Budgets.COMPILE_MEMORY_PROP + ")");
        }
        this.rangeActiveEdges = new long[cells][];
        this.activeSetId = new int[cells];
        HashMap<ActiveSetKey, Integer> distinctSets = new HashMap<>();
        for (int bi = 0; bi < cells; bi++) {
            meter.tick(edgeCount); // one cc.matches probe per edge per cell
            meter.tick(words); // set fill + hash + intern compare share
            long[] bits = new long[words];
            for (int idx = 0; idx < edgeCount; idx++) {
                CharClass cc = nfa.symClass[idx];
                if (cc != null && cc.matches(breakpoints[bi])) {
                    bits[idx >> 6] |= 1L << (idx & 63);
                }
            }
            rangeActiveEdges[bi] = bits;
            ActiveSetKey key = new ActiveSetKey(bits);
            Integer id = distinctSets.get(key);
            if (id == null) {
                id = distinctSets.size();
                distinctSets.put(key, id);
            }
            activeSetId[bi] = id;
        }
        return distinctSets.size();
    }

    /**
     * True iff the popped-mask bitset (bit m = mask value m, three words:
     * masks reach 8 bits — FINAL_END and PREV_MATCH_END (\G) compile — so
     * word {@code sub >>> 6} holds bit {@code sub & 63}) has any submask
     * of {@code m} set.
     */
    private static boolean submaskPopped(long[] bitset, int base, int words, int m) {
        for (int sub = m; sub != 0; sub = (sub - 1) & m) {
            if ((bitset[base + (sub >>> 6)] & (1L << (sub & 63))) != 0) {
                return true;
            }
        }
        return (bitset[base] & 1L) != 0; // the empty submask (mask 0) closes the loop
    }

    /**
     * Family 6 sub-family B cut recording (see {@link #surfaceTags}): a
     * zero-width iteration of a surfaced-final group's quantifier died at
     * this re-arrival — either the dying ε-edge itself carried the
     * group's CLOSE tag (the iteration completed, the classic hub
     * re-entry) or the dying path's lookahead history already carries
     * the group's tags (the iteration was in progress — the death can
     * fire anywhere on the cycle, e.g. at an inner star's enter edge
     * before the wrapper's close-tag edge is ever reached). Each
     * mentioned group records {@code (tag, assertionMask)} in the
     * per-closure scratch; the accumulated mask gates the surfacing
     * override at runtime — where the path's assertions fail, the
     * zero-width re-entry never happened in java either. Over-recording
     * is sound for the same reason: the override only lands at runtime
     * masks that admit the cut path, and its value is the accept
     * position regardless of which death recorded it.
     */
    private void recordCut(int epsIdx, int to, int newMask, Config parent) {
        meter.tick(); // budget-visible: the death scan is O(deaths × path history)
        int tag = nfa.epsTag[epsIdx];
        if (tag > 0 && surfaceTags[tag]) {
            recordCutPair(tag, newMask); // the dying edge completed the iteration itself
        }
        if (parent.l == HistTable.EMPTY_ID) {
            return;
        }
        // Fresh-mention attribution: the writes the dying path added since
        // the FIRST pop at the re-arrival state — the dying cycle's own.
        // Mentions inherited from that first pop's l (earlier positions'
        // writes riding the seed) belong to lines that already completed.
        int[] writes = hist.content(parent.l);
        int[] baseline =
            firstPopLEpoch[to] == epochCtr && firstPopL[to] != HistTable.EMPTY_ID ? hist.content(firstPopL[to]) : null;
        for (int t : writes) {
            if (t > 0 && surfaceTags[t] && (baseline == null || !mentionsTag(baseline, t))) {
                recordCutPair(t, newMask);
            }
        }
    }

    private static boolean mentionsTag(int[] seq, int t) {
        for (int v : seq) {
            if (v == t) {
                return true;
            }
        }
        return false;
    }

    private void recordCutPair(int tag, int newMask) {
        tag = 2 * ((tag + 1) / 2); // normalize to the pair's CLOSE tag — open/close override together
        if (Boolean.getBoolean("tdfa.debug.finals")) {
            System.err.println("  [cut] record tag=" + tag + " mask=" + newMask);
        }
        for (int i = 0; i < cutScratchN; i += 2) {
            if (cutScratch[i] == tag && cutScratch[i + 1] == newMask) {
                return; // dedup within the closure
            }
        }
        if (cutScratch == null) {
            cutScratch = new int[16];
        } else if (cutScratchN + 2 > cutScratch.length) {
            cutScratch = Arrays.copyOf(cutScratch, cutScratch.length * 2);
        }
        cutScratch[cutScratchN++] = tag;
        cutScratch[cutScratchN++] = newMask;
    }

    /**
     * Bind the just-computed closure's cut scratch to its (deduped) DFA
     * state: the pairs merge into {@link #cutOverrideByState} for the
     * final-φ solving. Identical kernels re-derive identical closures,
     * so re-binding a dedup hit is an idempotent rewrite.
     */
    private void bindCuts(int stateId) {
        if (surfaceTags == null || cutScratchN == 0) {
            return;
        }
        if (cutOverrideByState == null) {
            cutOverrideByState = new int[kernels.size()][];
        } else if (cutOverrideByState.length < kernels.size()) {
            cutOverrideByState = Arrays.copyOf(cutOverrideByState, kernels.size());
        }
        int[] existing = cutOverrideByState[stateId];
        if (existing == null) {
            cutOverrideByState[stateId] = Arrays.copyOf(cutScratch, cutScratchN);
            return;
        }
        // merge (dedup) into the existing flat pair list
        int[] merged = existing;
        int n = existing.length;
        outer : for (int i = 0; i < cutScratchN; i += 2) {
            for (int j = 0; j < n; j += 2) {
                if (merged[j] == cutScratch[i] && merged[j + 1] == cutScratch[i + 1]) {
                    continue outer;
                }
            }
            if (n + 2 > merged.length) {
                merged = Arrays.copyOf(merged, Math.max(merged.length * 2, n + 2));
            }
            merged[n++] = cutScratch[i];
            merged[n++] = cutScratch[i + 1];
        }
        cutOverrideByState[stateId] = n == merged.length ? merged : Arrays.copyOf(merged, n);
    }

    /**
     * Membership test against an open-addressing primitive long set.
     */
    private static boolean containsKey(long[] table, int mask, long key) {
        int slot = (int) (mix(key) & mask);
        while (table[slot] != 0) {
            if (table[slot] == key) {
                return true;
            }
            slot = (slot + 1) & mask;
        }
        return false;
    }

    /**
     * Visited-set key for (state, mask). The +1 on the state word keeps
     * every legal key nonzero: state 0 is Tnfa's ACCEPT (the first
     * fresh() id), so the raw (state<<32)|mask encoding made the legal
     * key (accept, 0) collide with the table's 0-as-EMPTY sentinel —
     * (accept, 0) could never be marked visited, and two such configs
     * pushed in the same expansion wave both survived into the kernel.
     */
    private static long visitKey(int state, int emptyMask, int forkArr) {
        // (state, emptyMask, forkArr) packed EXACT — every bit discriminated:
        // the mask's 15 bits (through FINAL_END_OTHER, bit 14) and the fork
        // bits (≤ 24 — 12 possessive forks, enforced at minting) take the
        // low 39 bits, the state 25 (the +1 keeps state 0 off key 0, the
        // table's empty marker). The constructor rejects a compile that
        // would overflow either field. The old layout truncated the mask to
        // 8 bits, and GRAPH_BOUNDARY is bit 8: \b{g}?'s closure configs
        // (accept|gate-mask 256) and (accept|clean skip) folded into one
        // key and the clean, LOWER-priority empty branch was dropped as a
        // pop duplicate — the optional's empty match died wherever the gate
        // failed (the whole \b{g}? / \b{g}* / {0,1} family, 122 span cells).
        return ((state + 1L) << 39) | ((emptyMask & 0x7FFFL) << 24) | (forkArr & 0xFFFFFFL);
    }

    /**
     * Double an open-addressing long set, rehashing all live keys.
     */
    private static long[] growVisited(long[] table) {
        long[] grown = new long[table.length << 1];
        int gMask = grown.length - 1;
        for (long k : table) {
            if (k == 0) {
                continue;
            }
            int s2 = (int) (mix(k) & gMask);
            while (grown[s2] != 0) {
                s2 = (s2 + 1) & gMask;
            }
            grown[s2] = k;
        }
        return grown;
    }

    /**
     * 64-bit finalizer for hash-set slots (splitmix-style).
     */
    static long mix(long key) {
        key ^= key >>> 33;
        key *= 0xff51afd7ed558ccdL;
        key ^= key >>> 33;
        return key;
    }

    /**
     * Charge one newly-live boxed Range (addRange returned true) against
     * the compile RAM budget.
     */
    void chargeRange() {
        if ((boxedRangeBytes += BudgetWeights.RANGE_BOXED_BYTES) > Budgets.compileMemoryBytes()) {
            throw new PatternTooLargeException(
                "pattern too large: transition range entries exceed the compile memory budget ("
                    + (boxedRangeBytes / BudgetWeights.RANGE_BOXED_BYTES) + " live entries, " + boxedRangeBytes
                    + " weighted bytes — raise -D" + Budgets.COMPILE_MEMORY_PROP + ")");
        }
    }

    /**
     * Outgoing ε-edge indices per NFA state, sorted by edge priority
     * (ascending) — the closure explores children in that order.
     */
    int[][] sortedOutgoing(int[] fromArr, int[] pri) {
        int[][] out = plainOutgoing(fromArr);
        for (int[] arr : out) {
            for (int a = 1; a < arr.length; a++) {
                int key = arr[a];
                int kp = pri[key];
                int b = a - 1;
                // Insertion sort is O(d²) in the out-degree d — a single
                // hub with a six-figure alternation fan-in makes this the
                // front of determinization. Every shift is a tick.
                while (b >= 0 && pri[arr[b]] > kp) {
                    meter.tick();
                    arr[b + 1] = arr[b];
                    b--;
                }
                arr[b + 1] = key;
            }
        }
        return out;
    }

    /**
     * Outgoing edge indices per NFA state, in edge-array order (no sort).
     */
    int[][] plainOutgoing(int[] fromArr) {
        int n = nfa.stateCount;
        int[] counts = new int[n];
        for (int f : fromArr) {
            counts[f]++;
        }
        int[][] out = new int[n][];
        for (int s = 0; s < n; s++) {
            out[s] = new int[counts[s]];
        }
        int[] idx = new int[n];
        for (int i = 0; i < fromArr.length; i++) {
            out[fromArr[i]][idx[fromArr[i]]++] = i;
        }
        return out;
    }

    /**
     * Compute breakpoints: every codepoint where some NFA CharClass boundary occurs.
     */
    int[] computeBreakpoints() {
        // The boxed TreeSet insert is O(log) per boundary and boundaries
        // scale with total class ranges — metered like the rest of the
        // front of determinization.
        TreeSet<Integer> bps = new TreeSet<>();
        bps.add(0);
        bps.add(0x110000); // sentinel upper bound (exclusive)
        for (CharClass cc : nfa.symClass) {
            if (cc == null) {
                continue;
            }
            meter.tick();
            for (int r = 0; r < cc.ranges.length; r += 2) {
                int lo = cc.ranges[r], hi = cc.ranges[r + 1];
                bps.add(lo);
                int after = hi + 1;
                if (after <= 0x10FFFF) {
                    bps.add(after);
                }
            }
        }
        int[] arr = new int[bps.size()];
        int i = 0;
        for (int b : bps) {
            arr[i++] = b;
        }
        return arr;
    }

    // ========================= compile pipeline =========================

    /**
     * Determinization phase of the compile. Runs the subset construction
     * (with the partial-whole side table when the pike cut bites and the
     * side is enabled), derives the per-state tables and solves the
     * accepting states' final φ ops, then reports the DETERMINIZE stage
     * and returns the DFA shape. When this returns, this compiler
     * instance (and with it the kernels, the interning index and the
     * closure scratch) is unreachable.
     */
    DeterminizedDfa compile(CompileObserver observer) {
        // Non-null by contract: the Determinizer funnels resolve the
        // observer before reaching either pipeline half (a null here is a
        // wiring bug — fail loudly, never silently drop observations).
        final CompileObserver obs = Objects.requireNonNull(observer, "observer");
        long tDet = System.nanoTime();
        determinize();
        StateTables tables = computeStateTables();
        buildExitGates();
        solveFinalOps();
        if (Boolean.getBoolean("tdfa.debug.closure")) {
            System.err.println(
                "[det] states=" + kernels.size() + " kernelsTotal=" + kernelsTotal + " ticks=" + meter.spent());
        }
        boolean wholeComplete = false;
        if (wholeSide) {
            if (wholeAbandoned) {
                String why =
                    abandonCause == null ? "side-table RAM charge over budget" : abandonCause.getMessage() == null
                        ? abandonCause.getClass().getSimpleName() : abandonCause.getMessage();
                obs.note("partialWhole", "abandoned (" + why + "); compile rejects");
            } else {
                int wholeStates = 0;
                int wholeEntries = 0;
                for (DfaStateBuilder b : builders) {
                    if (b.wholeRanges != null) {
                        wholeStates++;
                        wholeEntries += b.wholeRanges.size();
                    }
                }
                if (wholeStates > 0) {
                    obs.note("partialWhole", wholeStates + " states / " + wholeEntries + " side entries");
                    wholeComplete = true;
                }
            }
        }
        int n = kernels.size();
        obs.stage(CompileObserver.Stage.DETERMINIZE, System.nanoTime() - tDet, n);
        return new DeterminizedDfa(n, builders, accept, tables.entryMask, tables.acceptMask, tables.stopOnAcceptMask,
            posFlagCells, tables.pikeCutMatters, tables.cutRejectAccept, tables.cutRejectInternal,
            tables.cutRejectConsumed, nextReg, wholeComplete, gateSeeds, gateRows, gateRowOff, gateRowCount, gateDone);
    }

    /**
     * The possessive-exit completion gates (the fork-grammar boundary's
     * possessive face, the "just exponential" class — see
     * {@link #gateableForks}): an accepting kernel whose ACCEPT configs
     * carry a gateable fork's PURE EXIT while the fork's BODY is still
     * live is a raced accept — java's possessive kill fires exactly when
     * the pending iteration COMPLETES, which the flat artifact cannot
     * know at the recording moment (the two-family trade-off: kill at
     * the iteration's start breaks the mid-failure exits, kill at the
     * completion is positionally too late for the early accept). The
     * gate: per such state, a bounded lookahead DFA answering "does the
     * pending iteration complete over the actual input from here" —
     * the fork's body configs simulated forward over the breakpoint
     * cells (each step consumes one symbol, the region is
     * symbol-acyclic so the simulation terminates within one
     * iteration's width), the ITERATE crossing = completion. The
     * runner consults it at the accept: the recording is suppressed
     * when the lookahead says the iteration completes, and the walk
     * continues exactly as java's kill demands.
     *
     * <p>Soundness of the simulation: it runs the SAME closure and step
     * machinery as the determinization, in sub-simulation mode
     * ({@link #simFork} — the fork's boundary edges are not crossed,
     * its ITERATE records completion), with the nested forks' kills
     * ACTIVE (the step's give-back is never suspended in sub-sim mode:
     * the suspension exists to protect the loop's backtrack fallbacks,
     * which are not part of a body's own completion — keeping the
     * kills can only REMOVE simulated paths, so the lookahead
     * UNDER-approximates "completes": a missed suppression falls back
     * to today's behavior, never a new wrong suppression).
     *
     * <p>Perl mode only — under leftmost-longest the accept race has a
     * different resolution (extend-to-longest) and the gates would
     * fire on stop-tables that do not exist.
     */
    private void buildExitGates() {
        if (possessiveForks == 0 || gateableForks == 0 || longest) {
            return;
        }
        int n = kernels.size();
        this.gateSeeds = new int[n];
        Arrays.fill(gateSeeds, -1);
        HashMap<SigKey, Integer> nodes = new HashMap<>();
        ArrayList<List<Config>> nodeConfigs = new ArrayList<>();
        ArrayList<Boolean> nodeDone = new ArrayList<>();
        ArrayList<Integer> nodeFork = new ArrayList<>();
        ArrayList<int[]> nodeRowBounds = new ArrayList<>(); // per node: {rowOff, rowCount}
        ArrayList<Integer> rowList = new ArrayList<>(); // (lo, hi, child) triples
        for (int s = 0; s < n; s++) {
            if (!accept.get(s)) {
                continue;
            }
            Kernel k = kernels.get(s);
            // The suspension test (stepOnSymbol's loopComposition, at
            // marking time): a kernel carrying any fork's BOTH-bits member
            // is where the step-time give-back is SUSPENDED — the loop's
            // backtrack fallbacks it protects. Only there can a raced
            // exit ride to an accept (every non-suspended kernel's exits
            // were already dropped per-range by the step-time rule:
            // `a*b*+a` on "ab" answers [0,1) through exactly that drop,
            // and `a++`'s kernels never gate). The gate restores the kill
            // the suspension removed — with java's exact timing.
            boolean composition = false;
            for (int i = 0; i < k.size() && !composition; i++) {
                int fa = k.forkAt(i);
                for (int f = 0; f < possessiveForks && fa != 0; f++, fa >>>= 2) {
                    if ((fa & 3) == 3) {
                        composition = true;
                        break;
                    }
                }
            }
            if (!composition) {
                continue;
            }
            int fork = -1;
            for (int f = 0; f < possessiveForks; f++) {
                if ((gateableForks & (1 << f)) == 0) {
                    continue;
                }
                boolean exitAccept = false;
                boolean bodyLive = false;
                for (int i = 0; i < k.size() && !(exitAccept && bodyLive); i++) {
                    int pair = (k.forkAt(i) >> (2 * f)) & 3;
                    if (k.stateAt(i) == nfa.accept && pair == 2) {
                        exitAccept = true; // the accept rode the fork's pure exit
                    }
                    if (pair == 1 || pair == 3) {
                        bodyLive = true; // the fork's body: mid-iteration or re-entry
                    }
                }
                if (exitAccept && bodyLive) {
                    fork = f;
                    break;
                }
            }
            if (fork < 0) {
                continue;
            }
            // Seeds: the kernel's configs of the fork's body side, in the
            // kernel's priority order, as stripped Configs (the lookahead
            // needs no registers or histories).
            List<Config> seeds = new ArrayList<>();
            for (int i = 0; i < k.size(); i++) {
                if ((k.forkAt(i) & (1 << (2 * fork))) != 0) {
                    seeds.add(new Config(k.stateAt(i), null, HistTable.EMPTY_ID, HistTable.EMPTY_ID, k.maskAt(i), 0,
                        k.forkAt(i)));
                }
            }
            if (seeds.isEmpty()) {
                continue; // bodyLive guarantees non-empty; belt for the packed path
            }
            ClosureOutcome closed = epsilonOf(seeds, fork, false);
            int seed = internGateNode(closed, fork, nodes, nodeConfigs, nodeDone, nodeFork, nodeRowBounds);
            gateSeeds[s] = seed;
            if (debug) {
                System.err.println("[gate] state " + s + " fork " + fork + " seed " + seed);
            }
        }
        if (nodeConfigs.isEmpty()) {
            this.gateSeeds = null;
            return;
        }
        // BFS the nodes: index 0 upward (the arrayList is the queue); every
        // node gets its rows before the loop moves on, and an interned node
        // is processed exactly once.
        for (int node = 0; node < nodeConfigs.size(); node++) {
            if (nodeDone.get(node)) {
                continue; // terminal: the completion already recorded
            }
            List<Config> cfgs = nodeConfigs.get(node);
            int simFork = nodeFork.get(node);
            int[] childByCell = new int[cellCount];
            for (int cell = 0; cell < cellCount; cell++) {
                meter.tick();
                List<Config> stepped = stepOnSymbol(cfgs, rangeActiveEdges[cell], 0, false);
                if (stepped.isEmpty()) {
                    childByCell[cell] = -1; // the body dies on this class: the accept commits
                    continue;
                }
                childByCell[cell] = internGateNode(epsilonOf(stepped, simFork, true), simFork, nodes, nodeConfigs,
                    nodeDone, nodeFork, nodeRowBounds);
            }
            // Coalesce adjacent cells with the same child into (lo, hi) rows.
            int off = rowList.size();
            int count = 0;
            int cell = 0;
            while (cell < cellCount) {
                int child = childByCell[cell];
                if (child < 0) {
                    cell++;
                    continue;
                }
                int start = cell;
                while (cell + 1 < cellCount && childByCell[cell + 1] == child) {
                    cell++;
                }
                rowList.add(breakpoints[start]);
                rowList.add(breakpoints[cell + 1] - 1);
                rowList.add(child);
                count++;
                cell++;
            }
            nodeRowBounds.get(node)[0] = off;
            nodeRowBounds.get(node)[1] = count;
        }
        this.gateRows = new int[rowList.size()];
        for (int i = 0; i < rowList.size(); i++) {
            this.gateRows[i] = rowList.get(i);
        }
        this.gateRowOff = new int[nodeConfigs.size()];
        this.gateRowCount = new int[nodeConfigs.size()];
        this.gateDone = new byte[nodeConfigs.size()];
        for (int node = 0; node < nodeConfigs.size(); node++) {
            this.gateRowOff[node] = nodeRowBounds.get(node)[0];
            this.gateRowCount[node] = nodeRowBounds.get(node)[1];
            this.gateDone[node] = nodeDone.get(node) ? (byte) 1 : (byte) 0;
            if (debug) {
                StringBuilder d = new StringBuilder("[gate] node " + node + " done=" + this.gateDone[node]);
                for (int r = 0; r < this.gateRowCount[node]; r++) {
                    d.append(" [").append(this.gateRows[this.gateRowOff[node] + r * 3]).append(',')
                        .append(this.gateRows[this.gateRowOff[node] + r * 3 + 1]).append("]->")
                        .append(this.gateRows[this.gateRowOff[node] + r * 3 + 2]);
                }
                System.err.println(d);
            }
        }
    }

    /**
     * Intern one lookahead node: ε-close the configs in sub-simulation mode
     * ({@code simFork} — the closure skips the fork's boundary edges and
     * records its ITERATE crossing as completion) and register the closure
     * output. Called with {@code simFork >= 0} from the seed path (the
     * closure runs INSIDE this method); the BFS's child path passes the
     * already-closed list with {@code simFork = -1} (the closure ran in
     * the driver, which read {@link #simCompleted} itself — passed as
     * {@code completed}).
     */
    /** An ε-closure's output plus whether it crossed the sub-simulation's
     *  completion edge (see {@link #epsilonOf}). */
    private static final class ClosureOutcome {
        final List<Config> configs;
        final boolean completed;

        ClosureOutcome(List<Config> configs, boolean completed) {
            this.configs = configs;
            this.completed = completed;
        }
    }

    /**
     * The ε-closure in sub-simulation mode: sets {@link #simFork} to
     * {@code fork} (the closure then skips the fork's boundary edges and
     * records its ITERATE crossing in {@link #simCompleted}), runs the
     * SAME {@link #epsilonClosure} the determinization uses, and restores
     * the mode before returning.
     *
     * <p>{@code countCompletion}: the SEED closure (the kernel's own
     * body configs) sits at an ITERATION BOUNDARY — the kernel's
     * construction already crossed the loop's back edge, so a rank-2
     * crossing reachable from the seed without consuming a symbol is the
     * NEXT iteration's ENTRY, not a completion ({\tt a++}'s hub-seeded
     * closure would otherwise mark every node done and suppress
     * everything). The CHILD closures (post-symbol, each one symbol
     * consumed) count their rank-2 crossings: an iteration completing
     * over ≥1 consumed symbol is exactly the lookahead's answer.
     */
    private ClosureOutcome epsilonOf(List<Config> configs, int fork, boolean countCompletion) {
        int prev = this.simFork;
        boolean prevCount = this.simCountCompletion;
        this.simFork = fork;
        this.simCountCompletion = countCompletion;
        this.simCompleted = false;
        try {
            List<Config> closed = epsilonClosure(configs);
            return new ClosureOutcome(closed, simCompleted);
        } finally {
            this.simFork = prev;
            this.simCountCompletion = prevCount;
            this.simCompleted = false;
        }
    }

    /**
     * Intern one lookahead node: the closure output (in arrival order —
     * the key includes the (state, mask, forkArr) sequence, so two
     * closures with identical behavior share a node) plus its completion
     * flag. The node cap is the 11-bit seed field the materializer packs
     * into stateMeta: a pattern whose lookahead product exceeds it is a
     * budget refusal (the exponential growth, priced).
     */
    private int internGateNode(ClosureOutcome closed, int fork, HashMap<SigKey, Integer> nodes,
        ArrayList<List<Config>> nodeConfigs, ArrayList<Boolean> nodeDone, ArrayList<Integer> nodeFork,
        ArrayList<int[]> nodeRowBounds) {
        List<Config> cfgs = closed.configs;
        int[] sig = new int[cfgs.size() * 3];
        for (int i = 0; i < cfgs.size(); i++) {
            Config c = cfgs.get(i);
            sig[i * 3] = c.state;
            sig[i * 3 + 1] = c.emptyMask;
            sig[i * 3 + 2] = c.forkArr;
        }
        SigKey key = new SigKey(sig);
        Integer existing = nodes.get(key);
        if (existing != null) {
            if (nodeDone.get(existing) != closed.completed) {
                // Same config list, different completion: impossible (the
                // closure is a pure function of the list) — a soundness
                // invariant, fail loudly rather than pick one.
                throw new IllegalStateException("gate node completion mismatch");
            }
            return existing;
        }
        if (nodeConfigs.size() >= MAX_GATE_NODES) {
            throw new PatternTooLargeException("pattern too large: the possessive-exit completion gate's lookahead"
                + " exceeds the " + MAX_GATE_NODES + "-node field (" + nodeConfigs.size() + " nodes — the bounded"
                + " window's product is itself too large; raise -D" + Budgets.COMPILE_MEMORY_PROP + " will not lift"
                + " this structural cap)");
        }
        int id = nodeConfigs.size();
        nodes.put(key, id);
        nodeConfigs.add(cfgs);
        nodeDone.add(closed.completed);
        nodeFork.add(fork);
        nodeRowBounds.add(new int[]{0, 0});
        return id;
    }

    /**
     * Subset-construction worklist (paper §3): pop an unprocessed state,
     * split its kernel into assertion live-sets and emit the transitions
     * of every live-set across all breakpoint cells; targets are interned
     * through the state index (the paper's {@code map}, extended by
     * register renaming in tryMap). LIFO order keeps target kernels
     * available in boxed form for tryMap until their turn comes.
     */
    private void determinize() {
        nextReg = 2 * tags;
        if (debug) {
            System.err.println("[tdfa] tags=" + tags + " breakpoints=" + breakpoints.length);
        }
        List<Config> initSeed = Collections.unmodifiableList(Collections
            .singletonList(new Config(nfa.start, initialRegisters, HistTable.EMPTY_ID, HistTable.EMPTY_ID, 0)));
        List<Config> initClosure = epsilonClosure(initSeed);
        int startId = index.addState(initClosure, null, initSeed).targetId;
        bindCuts(startId);
        work.push(startId);
        // PRIMARY phase: the pruned subset construction, exactly as a
        // plain compile — the partial-whole side never runs here, so the
        // find artifact's budget/caps contract is bit-identical with (and
        // never starved by) the side exploration.
        while (!work.isEmpty()) {
            meter.tick();
            int sid = work.pop();
            if (processed.get(sid)) {
                continue;
            }
            processed.set(sid);
            processState(sid);
        }
        wholeSidePass();
        if (debug) {
            System.err.println("[tdfa] total states=" + kernels.size() + " accept=" + accept.cardinality());
        }
    }

    /**
     * SECONDARY phase — the partial-whole side sweep, running only after
     * the pruned construction finished. Ordering is the safety property:
     * the pruned build has consumed exactly what a plain compile would,
     * so the caps' remaining headroom is exact and the side can only
     * abandon (never push a later pruned addState over a cap — no false
     * rejections of patterns whose find artifact fits). For every state
     * whose pike cut deleted continuations, the state's FULL uncut
     * relation is (re)derived and recorded as its whole list
     * ({@link #emitWholeEntries}); targets interned only by the uncut
     * steps join the shared space and are processed through the normal
     * {@link #processState} (whose whole-interleaved emission serves
     * them; their pruned entries are find-unreachable dead weight,
     * bounded by the caps). All of it runs on the side meter.
     */
    private void wholeSidePass() {
        if (!wholeSideActive() || cutStates.isEmpty()) {
            return;
        }
        secondaryPhase = true;
        wholeMeter = meter.fork(Math.max(1, meter.remaining() / 2));
        WorkMeter saved = this.meter;
        this.meter = wholeMeter;
        try {
            for (int sid = cutStates.nextSetBit(0); sid >= 0; sid = cutStates.nextSetBit(sid + 1)) {
                if (wholeAbandoned) {
                    break;
                }
                emitWholeEntries(sid);
            }
            while (!wholeAbandoned && !work.isEmpty()) {
                meter.tick();
                int sid = work.pop();
                if (processed.get(sid)) {
                    continue;
                }
                processed.set(sid);
                processState(sid);
            }
        } catch (PatternTooLargeException e) {
            abandonWholeSide(e);
        } finally {
            this.meter = saved;
        }
    }

    /**
     * Determinize one popped state: split the kernel into assertion
     * live-sets, emit every context's transitions (plus DEAD markers where
     * a more-specific context owns cells) — and, in the secondary phase
     * when any context's pike cut removed a continuation, the SAME
     * emission for the whole-walk side table (uncut targets; see
     * {@link #wholeSideStep}) — then, on tagless compiles, replace the
     * boxed kernel with its packed projection (see {@link Kernel#pack()};
     * cut states keep the boxed form — the side sweep re-derives their
     * contexts from it).
     */
    private void processState(int sid) {
        List<Config> cur = kernels.get(sid).boxed;
        if (debug) {
            System.err.println("[tdfa] processing state " + sid + " configs:");
            for (Config c : cur) {
                System.err.println("    state=" + c.state + " l=" + Arrays.toString(hist.content(c.l)) + " regs="
                    + Arrays.toString(c.regs) + " mask=" + c.emptyMask + " fork=" + c.forkArr);
            }
        }
        List<LiveContext> ctxs = liveContexts(cur);
        boolean anyCut = false;
        for (LiveContext ctx : ctxs) {
            if (ctx.cut) {
                anyCut = true;
                break;
            }
        }
        if (!secondaryPhase && anyCut) {
            cutStates.set(sid);
        }
        boolean whole = anyCut && secondaryPhase && wholeSideActive();
        if (whole) {
            builders.get(sid).wholeRanges = new ArrayList<>();
        }
        int[][] ctxSetResU = whole ? new int[ctxs.size()][] : null;
        int[][] ctxSetRes = emitTransitions(sid, ctxs, ctxSetResU);
        emitDeadMarkers(sid, ctxs, ctxSetRes, ctxSetResU);
        if (tags == 0 && !anyCut) {
            kernels.get(sid).pack();
        }
    }

    /**
     * Assemble one primary-phase cut state's whole list: the state's FULL
     * uncut transition relation. Every context is swept across every
     * breakpoint cell — cut contexts through the UNCUT step (new targets
     * interned, pushed for secondary processing), uncut contexts through
     * the pruned step (a deterministic re-derivation that re-interns the
     * existing target; registers allocate identically through the cached
     * per-source vmaps) — and the results land in the state's wholeRanges
     * as the whole walk's dispatch table, DEAD markers included. Runs on
     * the side meter; any budget trip abandons the whole side cleanly.
     */
    private void emitWholeEntries(int sid) {
        List<Config> cur = kernels.get(sid).boxed;
        if (cur == null) {
            throw new IllegalStateException("tdfa: cut state " + sid + " kernel packed before the whole sweep");
        }
        List<LiveContext> ctxs = liveContexts(cur);
        builders.get(sid).wholeRanges = new ArrayList<>();
        int nCtx = ctxs.size();
        int[][] setResU = new int[nCtx][];
        try {
            for (int ci = 0; ci < nCtx; ci++) {
                LiveContext ctx = ctxs.get(ci);
                int[] res = new int[activeSetCount];
                Arrays.fill(res, 0);
                setResU[ci] = res;
                TdfaStateIndex.AddResult[] perSet = new TdfaStateIndex.AddResult[activeSetCount];
                boolean[] done = new boolean[activeSetCount];
                for (int bi = 0; bi < cellCount; bi++) {
                    meter.tick();
                    if (wholeAbandoned) {
                        return;
                    }
                    int rangeLo = breakpoints[bi];
                    int rangeHi = breakpoints[bi + 1] - 1;
                    int setId = activeSetId[bi];
                    // E9: the whole-side entry's silencing flag — the source
                    // list this sweep steps (uncut for cut contexts).
                    List<Config> wsrc = ctx.cut ? ctx.uncut : ctx.configs;
                    byte wfl = (byte) (allStepInternal(wsrc, rangeActiveEdges[bi]) ? 1 : 0);
                    if (done[setId]) {
                        TdfaStateIndex.AddResult ar = perSet[setId];
                        if (ar != null) {
                            addWhole(sid, rangeLo, rangeHi, ar.targetId, ar.ops, ctx.orMask, wfl);
                        }
                        continue;
                    }
                    done[setId] = true;
                    List<Config> stepped =
                        stepOnSymbol(ctx.cut ? ctx.uncut : ctx.configs, rangeActiveEdges[bi], ctx.orMask, ctx.cut);
                    if (stepped.isEmpty()) {
                        perSet[setId] = null;
                        res[setId] = -1;
                        continue;
                    }
                    List<Config> closed = epsilonClosure(stepped);
                    long weight = (long) closed.size() * kernelConfigBytes;
                    if (kernels.size() + 1 > maxStates || kernelsWeighted + weight > Budgets.compileMemoryBytes()) {
                        abandonWholeSide(null);
                        return;
                    }
                    int[] ops = variants.transitionRegops(closed, sid);
                    TdfaStateIndex.AddResult ar = index.addState(closed, ops, stepped);
                    bindCuts(ar.targetId);
                    if (!processed.get(ar.targetId)) {
                        work.push(ar.targetId);
                    }
                    perSet[setId] = ar;
                    res[setId] = ar.targetId;
                    addWhole(sid, rangeLo, rangeHi, ar.targetId, ar.ops, ctx.orMask, wfl);
                }
            }
            emitWholeDeadMarkers(sid, ctxs, setResU);
        } catch (PatternTooLargeException e) {
            abandonWholeSide(e);
        }
    }

    /**
     * DEAD markers for the whole list — the whole twin of
     * {@link #emitDeadMarkers}' rule, keyed on the uncut liveness matrix
     * (a cut context whose residue still steps is LIVE in the whole
     * relation; an uncut-empty context owns its cells with a DEAD).
     */
    private void emitWholeDeadMarkers(int sid, List<LiveContext> ctxs, int[][] setResU) {
        int nCtx = ctxs.size();
        if (nCtx <= 1) {
            return;
        }
        for (int bi = 0; bi < cellCount; bi++) {
            meter.tick();
            int rangeLo = breakpoints[bi];
            int rangeHi = breakpoints[bi + 1] - 1;
            int setId = activeSetId[bi];
            for (int ci = 0; ci < nCtx; ci++) {
                if (setResU[ci][setId] != -1) {
                    continue;
                }
                for (int cj = ci + 1; cj < nCtx; cj++) {
                    if (setResU[cj][setId] > 0) {
                        addWhole(sid, rangeLo, rangeHi, -1, null, ctxs.get(ci).orMask);
                        break;
                    }
                }
            }
        }
    }

    /**
     * Split a closure into its distinct assertion live-sets. Zero-width
     * assertions enter the DFA as emptyMask bits on kernel configs; the
     * runtime posFlags M decide which configs are alive (emptyMask ⊆ M).
     * Stepping runs per DISTINCT live-set — the closure filtered to its
     * alive configs, kept in true closure-priority order — so every
     * target state is both liveness-complete (no continuation silently
     * dropped) and priority-correct (the kernel order feeds the
     * stop-on-accept table and final-ops variants). The context's OR-mask
     * rides its ranges; contexts are ordered most coverage first and the
     * runner's lowest-index-first scan among mask-satisfied entries
     * resolves overlaps.
     *
     * <p>Live-set dedup keys on the alive-mask PATTERN over the 64 runtime
     * M values (mask-0 configs are alive under every M and fold into the
     * pattern directly); a pattern with no configs at all is unreachable
     * and skipped. A closure without assertion-gated configs collapses
     * into the single whole-closure context (pike-pruned in Perl mode).
     *
     * <p>Each context keeps BOTH stepping inputs: {@link LiveContext#uncut}
     * (the alive list before the pike cut) and {@link LiveContext#configs}
     * (after it). The pruned sweep steps {@code configs}; when
     * {@link LiveContext#cut} is set the whole-side sweep steps
     * {@code uncut} and records the uncut targets as the state's
     * partial-whole side table (see {@link #emitTransitions}).
     */
    private List<LiveContext> liveContexts(List<Config> cur) {
        List<Integer> ctxMasks = null; // distinct nonzero masks when any relevant
        for (Config c : cur) {
            if (c.emptyMask != 0) {
                if (ctxMasks == null) {
                    ctxMasks = new ArrayList<>(4);
                }
                boolean found = false;
                for (int m : ctxMasks) {
                    if (m == c.emptyMask) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    ctxMasks.add(c.emptyMask);
                }
            }
        }
        List<LiveContext> ctxs = new ArrayList<>(4);
        if (ctxMasks == null || ctxMasks.isEmpty()) {
            ctxs.add(new LiveContext(this, 0, 0, cur));
            return ctxs;
        }
        int k = ctxMasks.size();
        boolean anyZero = false;
        for (Config c : cur) {
            if (c.emptyMask == 0) {
                anyZero = true;
                break;
            }
        }
        HashMap<Integer, Integer> patIdx = new HashMap<>(8);
        for (int M = 0; M < posFlagCells; M++) {
            int pat = anyZero ? 1 : 0, r = 0;
            for (int i = 0; i < k; i++) {
                int mi = ctxMasks.get(i);
                if ((mi & ~M) == 0) {
                    pat |= 2 << i;
                    r |= mi;
                }
            }
            if (pat == 0 || patIdx.containsKey(pat)) {
                continue;
            }
            patIdx.put(pat, ctxs.size());
            List<Config> live = new ArrayList<>(cur.size());
            for (Config c : cur) {
                if (c.emptyMask == 0) {
                    if (anyZero) {
                        live.add(c);
                    }
                    continue;
                }
                for (int i = 0; i < k; i++) {
                    if ((pat & (2 << i)) != 0 && c.emptyMask == ctxMasks.get(i)) {
                        live.add(c);
                        break;
                    }
                }
            }
            ctxs.add(new LiveContext(this, r, Integer.bitCount(pat), live));
        }
        // Emit most coverage first: superset live-sets precede their
        // subsets; incomparable patterns have disjoint M sets.
        ctxs.sort((x, y) -> Integer.compare(y.coverage, x.coverage));
        return ctxs;
    }

    /**
     * Context-major, range-inner transition sweep with per-active-set
     * result caching. The stepped configs are a pure function of
     * (stepInput, active edge set) and the active edge set is a pure
     * function of the breakpoint cell — so cells sharing an interned
     * active-set id (activeSetId[bi]) yield identical stepped lists,
     * ε-closures, shape keys and addState results. The expensive
     * closure/regops/addState pipeline runs at most once per distinct
     * active set per context, and the builder's coalesce() later merges
     * the same-target ranges. On wide-class patterns
     * ([\s\S]{0,100} etc.) this skips the large majority of per-cell
     * work; on narrow patterns every cell is distinct and the cache
     * degenerates to one entry per cell.
     *
     * <p>When {@code whole} is set (some context of this state cut and
     * the partial-whole side is active), every context ALSO contributes
     * its entry to the state's whole-walk list: the cut contexts via
     * {@link #wholeSideStep} (uncut step → uncut target, budgeted on the
     * side meter, cleanly abandoned on exhaustion), the uncut contexts by
     * mirroring the pruned entry (identical transition).
     *
     * @return per-context results keyed by active-set id: target state
     *         id, -1 for stepped-empty, 0 for not-yet-computed. Contexts
     *         run most-specific first; live ranges emit immediately. When
     *         {@code ctxSetResU} is non-null it is filled with the UNCUT
     *         liveness (same encoding) for the whole dead-marker pass.
     */
    private int[][] emitTransitions(int sid, List<LiveContext> ctxs, int[][] ctxSetResU) {
        boolean whole = ctxSetResU != null;
        int nCtx = ctxs.size();
        int[][] ctxSetRes = new int[nCtx][];
        for (int ci = 0; ci < nCtx; ci++) {
            LiveContext ctx = ctxs.get(ci);
            int[] setRes = new int[activeSetCount];
            Arrays.fill(setRes, 0);
            ctxSetRes[ci] = setRes;
            int[] setResU = null;
            if (whole) {
                setResU = ctxSetResU[ci] != null ? ctxSetResU[ci] : new int[activeSetCount];
                Arrays.fill(setResU, 0);
                ctxSetResU[ci] = setResU;
            }
            TdfaStateIndex.AddResult[] perSet = new TdfaStateIndex.AddResult[activeSetCount];
            // Whole-side per-set results: null = uncut stepped-empty,
            // otherwise the uncut AddResult (may equal the pruned one).
            TdfaStateIndex.AddResult[] perSetU = whole ? new TdfaStateIndex.AddResult[activeSetCount] : null;
            boolean[] perSetDone = new boolean[activeSetCount];
            for (int bi = 0; bi < cellCount; bi++) {
                // One tick per (context, cell) sweep step: the per-set
                // DEDUP fast path below still does real work per cell (an
                // addRange + charge), and the sweep is states × cells —
                // hundreds of thousands of states times tens of thousands
                // of cells must trip the budget, not just the slow path.
                meter.tick();
                int rangeLo = breakpoints[bi];
                int rangeHi = breakpoints[bi + 1] - 1;
                int setId = activeSetId[bi];
                // E9: the per-entry silencing flags for this (context, cell)
                // — the pruned walk steps ctx.configs, the whole-side step
                // the uncut list (identical unless this context cut).
                byte flP = (byte) (allStepInternal(ctx.configs, rangeActiveEdges[bi]) ? 1 : 0);
                byte flW = ctx.cut ? (byte) (allStepInternal(ctx.uncut, rangeActiveEdges[bi]) ? 1 : 0) : flP;
                if (perSetDone[setId]) {
                    TdfaStateIndex.AddResult ar = perSet[setId];
                    if (ar != null) {
                        if (builders.get(sid).addRange(rangeLo, rangeHi, ar.targetId, ar.ops, ctx.orMask, flP)) {
                            chargeRange();
                        }
                    }
                    if (perSetU != null) {
                        TdfaStateIndex.AddResult arU = perSetU[setId];
                        if (arU != null) {
                            addWhole(sid, rangeLo, rangeHi, arU.targetId, arU.ops, ctx.orMask, flW);
                        }
                    }
                    continue;
                }
                perSetDone[setId] = true;
                List<Config> stepped = stepOnSymbol(ctx.configs, rangeActiveEdges[bi], ctx.orMask, false);
                if (stepped.isEmpty()) {
                    perSet[setId] = null;
                    setRes[setId] = -1;
                    if (perSetU != null) {
                        // Cut context with a dead PRUNED step: the residue
                        // may still step — a live whole entry where the
                        // pruned relation is dead.
                        TdfaStateIndex.AddResult arU = wholeSideStep(sid, ctx, rangeActiveEdges[bi]);
                        perSetU[setId] = arU;
                        setResU[setId] = arU == null ? -1 : arU.targetId;
                        if (arU != null) {
                            addWhole(sid, rangeLo, rangeHi, arU.targetId, arU.ops, ctx.orMask, flW);
                        }
                    }
                    continue;
                }
                List<Config> closed = epsilonClosure(stepped);
                if (debug && closed.size() > 100) {
                    System.err.println(
                        "[tdfa] state " + sid + " range " + rangeLo + ".." + rangeHi + " closure=" + closed.size());
                }
                int[] ops = variants.transitionRegops(closed, sid);
                TdfaStateIndex.AddResult ar = index.addState(closed, ops, stepped);
                bindCuts(ar.targetId);
                if (debug) {
                    System.err.println("[tdfa] state " + sid + " on '" + (char) rangeLo + "' (" + rangeLo + ") -> "
                        + ar.targetId + " ops.len=" + ops.length + " mask=" + ctx.orMask);
                }
                if (builders.get(sid).addRange(rangeLo, rangeHi, ar.targetId, ar.ops, ctx.orMask, flP)) {
                    chargeRange();
                }
                if (!processed.get(ar.targetId)) {
                    work.push(ar.targetId);
                }
                perSet[setId] = ar;
                setRes[setId] = ar.targetId;
                if (perSetU != null) {
                    TdfaStateIndex.AddResult arU = ctx.cut ? wholeSideStep(sid, ctx, rangeActiveEdges[bi]) : ar;
                    perSetU[setId] = arU;
                    setResU[setId] = arU == null ? -1 : arU.targetId;
                    if (arU != null) {
                        addWhole(sid, rangeLo, rangeHi, arU.targetId, arU.ops, ctx.orMask, flW);
                    }
                }
            }
        }
        return ctxSetRes;
    }

    /**
     * One whole-side step+closure+intern, or null when the uncut step is
     * empty or the side was abandoned. Fresh targets join the worklist —
     * the target states intern into the SHARED space (one interning index:
     * kernels the pruned sweep also reaches are visited, not duplicated),
     * so their own cut contexts grow the side table transitively.
     *
     * <p>Bounded + clean abandon: the whole-side pipeline runs on the
     * side meter (the secondary phase's fork — half of the compile's
     * remaining ticks AFTER the pruned build completed), and its boxed
     * entries charge the same compile RAM budget as pruned ones (see
     * {@link #addWhole}). On exhaustion the side is ABANDONED — the
     * recorded whole lists are stripped, the artifact stays a plain
     * pruned one, and the facade rejects the compile with the standard
     * "pattern too large" family (the whole surface did not build —
     * accept-only-what-ships). Budget rejections raised by the shared
     * caps (closure spike, state/kernel totals) are
     * {@link PatternTooLargeException}s and abandon the same way;
     * anything else is a bug and propagates.
     */
    private TdfaStateIndex.AddResult wholeSideStep(int sid, LiveContext ctx, long[] activeEdges) {
        if (!ctx.cut || wholeAbandoned) {
            return null;
        }
        // Runs inside the secondary phase, on its side meter.
        try {
            List<Config> steppedU = stepOnSymbol(ctx.uncut, activeEdges, ctx.orMask, true);
            if (steppedU.isEmpty()) {
                return null;
            }
            List<Config> closedU = epsilonClosure(steppedU);
            // Shared-cap pre-flight: whole-side states debit the SAME
            // state/kernel totals as pruned ones (one interning space).
            // Abandon BEFORE the add would push the shared totals over a
            // cap — a fatal throw from a later addState would fail a
            // compile whose artifacts fit (the caps belong to the primary
            // build; the side is optional).
            long weight = (long) closedU.size() * kernelConfigBytes;
            if (kernels.size() + 1 > maxStates || kernelsWeighted + weight > Budgets.compileMemoryBytes()) {
                abandonWholeSide(null);
                return null;
            }
            int[] opsU = variants.transitionRegops(closedU, sid);
            TdfaStateIndex.AddResult arU = index.addState(closedU, opsU, steppedU);
            bindCuts(arU.targetId);
            if (!processed.get(arU.targetId)) {
                work.push(arU.targetId);
            }
            return arU;
        } catch (PatternTooLargeException e) {
            abandonWholeSide(e);
            return null;
        }
    }

    private boolean addWhole(int sid, int lo, int hi, int target, int[] ops, int requiredMask) {
        return addWhole(sid, lo, hi, target, ops, requiredMask, (byte) 0);
    }

    /**
     * Record one whole-list entry, charging the side table against the
     * compile RAM budget. Returns false (and abandons the side) when the
     * charge would exceed it. The E9 silenced flag rides like the pruned
     * one (see {@link #allStepInternal}).
     */
    private boolean addWhole(int sid, int lo, int hi, int target, int[] ops, int requiredMask, byte flags) {
        if (wholeAbandoned) {
            return false;
        }
        if (boxedRangeBytes + BudgetWeights.RANGE_BOXED_BYTES > Budgets.compileMemoryBytes()) {
            abandonWholeSide(null);
            return false;
        }
        List<Range> wholeList = builders.get(sid).wholeRanges;
        if (wholeList == null) {
            return false;
        }
        boolean fresh = DfaStateBuilder.addRange(wholeList, lo, hi, target, ops, requiredMask, flags);
        if (fresh) {
            boxedRangeBytes += BudgetWeights.RANGE_BOXED_BYTES;
        }
        return fresh;
    }

    /**
     * E9 (docs/fuzz-jur-2026-11-25.md): would EVERY config that steps on
     * the active edges be mid-cluster for a {@code \X} (carrying a
     * cutReject fork's body bit from OUTSIDE that fork's entry zone)? Such
     * a transition is the atom's own continuation, and java's {@code \X}
     * is one node whose scan is capped at the region end — the flag probes
     * never count it as an end read. An ENTRY-zone config (the atom
     * entered, nothing consumed — java's {@code i < to} check sets hitEnd)
     * or a non-{@code \X} config (the pattern's continuation — its own
     * node rules) makes the entry read. Pure function of (configs, edges):
     * the per-set dedup and the slow path agree.
     */
    private boolean allStepInternal(List<Config> configs, long[] activeEdges) {
        if (cutEntryZone == null) {
            return false;
        }
        for (Config c : configs) {
            for (int idx : symOut[c.state]) {
                if ((activeEdges[idx >> 6] & (1L << (idx & 63))) == 0) {
                    continue;
                }
                boolean internal = false;
                for (int f = 0; f < possessiveForks && !internal; f++) {
                    if ((nfa.cutRejectForks & (1 << f)) != 0 && (c.forkArr & (1 << (2 * f))) != 0
                        && (cutEntryZone[f] == null || !cutEntryZone[f][c.state])) {
                        internal = true; // mid-cluster (consumed) for this fork
                    }
                }
                if (!internal) {
                    return false; // an entry-zone or non-\X source steps: the entry reads
                }
            }
        }
        return true;
    }

    /**
     * Abandon the partial-whole side: strip every recorded whole list (the
     * artifact reverts to the plain pruned one; states interned only by
     * the side's exploration stay as find-unreachable dead weight —
     * correct, and bounded by the caps that tripped) and record the
     * reason. The facade sees wholeSideComplete == false and rejects the
     * compile (the whole surface did not build).
     */
    private void abandonWholeSide(Exception cause) {
        if (wholeAbandoned) {
            return;
        }
        wholeAbandoned = true;
        abandonCause = cause;
        for (DfaStateBuilder b : builders) {
            b.wholeRanges = null;
        }
    }

    /**
     * The whole side is active for this compile: pruned Perl mode that
     * asked for the side table, not already abandoned.
     */
    private boolean wholeSideActive() {
        return wholeSide && !wholeAbandoned;
    }

    /**
     * Emit DEAD markers for context overlaps. A context that steps EMPTY
     * on a cell emits a DEAD entry (target -1, its orMask) for cells where
     * any LESS-specific context is live: at runtime, when M ⊇ orMask that
     * context OWNS the position — its lack of a transition means the walk
     * dies there, and the marker blocks the less-specific
     * (wrong-context) range from firing. A single context owns every
     * cell unambiguously, so markers only exist when overlaps do
     * (nCtx &gt; 1).
     *
     * <p>The whole list (when present) gets its own marker pass keyed on
     * the UNCUT liveness: a cut context whose residue still steps is
     * LIVE in the whole relation (no marker there), while a context whose
     * uncut step is empty owns its cells with a whole-side DEAD.
     */
    private void emitDeadMarkers(int sid, List<LiveContext> ctxs, int[][] ctxSetRes, int[][] ctxSetResU) {
        int nCtx = ctxs.size();
        if (nCtx <= 1) {
            return;
        }
        for (int bi = 0; bi < cellCount; bi++) {
            meter.tick(); // cells × contexts marker scan — same sweep bound
            int rangeLo = breakpoints[bi];
            int rangeHi = breakpoints[bi + 1] - 1;
            int setId = activeSetId[bi];
            // for each EMPTY context: marker iff some LATER (less specific) context is live
            for (int ci = 0; ci < nCtx; ci++) {
                if (ctxSetRes[ci][setId] != -1) {
                    continue;
                }
                for (int cj = ci + 1; cj < nCtx; cj++) {
                    if (ctxSetRes[cj][setId] > 0) {
                        if (builders.get(sid).addRange(rangeLo, rangeHi, -1, null, ctxs.get(ci).orMask)) {
                            chargeRange();
                        }
                        if (debug) {
                            System.err.println("[tdfa] state " + sid + " cell " + rangeLo + ".." + rangeHi
                                + " DEAD marker mask=" + Integer.toBinaryString(ctxs.get(ci).orMask));
                        }
                        break;
                    }
                }
            }
            // whole relation: same rule over the uncut liveness matrix
            if (ctxSetResU != null && !wholeAbandoned && builders.get(sid).wholeRanges != null) {
                for (int ci = 0; ci < nCtx; ci++) {
                    if (ctxSetResU[ci][setId] != -1) {
                        continue;
                    }
                    for (int cj = ci + 1; cj < nCtx; cj++) {
                        if (ctxSetResU[cj][setId] > 0) {
                            addWhole(sid, rangeLo, rangeHi, -1, null, ctxs.get(ci).orMask);
                            break;
                        }
                    }
                }
            }
        }
    }

    /**
     * Derive the per-state tables the runner reads off the artifact:
     * entryMask (assertions required to enter a state — the intersection
     * of its kernel's emptyMasks), acceptMask (assertions required to
     * declare a match — the intersection over the accept configs), and
     * the position-aware stop-on-accept table (Perl mode only; POSIX
     * keeps stepping past accepts and stores nothing). Also computes the
     * pike-cut hazard predicate.
     */
    private StateTables computeStateTables() {
        int n = kernels.size();
        // E7: the EXIT bits (2f+1) of the cutReject forks (the \X cluster
        // wraps) — spread once; an accept config carrying any of them marks
        // the accepting state (see the per-state loop). E9: the BODY bits
        // (2f) — a config carrying one OUTSIDE its fork's entry zone has
        // CONSUMED cluster code points; the state is marked so the flag
        // probes can silence the atom's end reads.
        int cutRejectExitBits = 0;
        int cutRejectBodyBits = 0;
        for (int f = 0; f < possessiveForks && f < 16; f++) {
            if ((nfa.cutRejectForks & (1 << f)) != 0) {
                cutRejectExitBits |= 2 << (2 * f);
                cutRejectBodyBits |= 1 << (2 * f);
            }
        }
        int[] stateEntryMask = new int[n];
        int[] stateAcceptMask = new int[n];
        // int[state * posFlagCells + posFlags] encodes 0 (stop) or NEVER_STOP
        // (don't stop); posFlagCells = 2^position-flag bits (BEGIN/END_TEXT,
        // WORD/NO_WORD, ABS_BEGIN/ABS_END, and FINAL_END for axis-unset plain-$
        // compiles). POSIX (longest) mode never reads this table —
        // the artifact stores neither stop tier and every reader gates on
        // Perl mode — so the n*cells alloc/fill is pure churn there (~25 MB
        // at 100 K states) and is skipped entirely.
        int cells = posFlagCells;
        int[] stateStopOnAcceptMask = longest ? null : new int[n * cells];
        if (stateStopOnAcceptMask != null) {
            Arrays.fill(stateStopOnAcceptMask, NEVER_STOP);
        }
        boolean pikeCutMatters = false;
        // E9: the state mark uses the constructor's cutEntryZone (the
        // per-fork entry zones — see cutEntryZone's javadoc).
        boolean[][] entryZone = cutEntryZone;
        for (int s = 0; s < n; s++) {
            Kernel k = kernels.get(s);
            int cnt = k.size();
            int entryIntersect = Tnfa.BEGIN_TEXT | Tnfa.END_TEXT | Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY
                | Tnfa.ABS_BEGIN | Tnfa.ABS_END | Tnfa.FINAL_END | Tnfa.PREV_MATCH_END;
            for (int i = 0; i < cnt; i++) {
                entryIntersect &= k.maskAt(i);
            }
            stateEntryMask[s] = entryIntersect;
            int acceptIntersect = Tnfa.BEGIN_TEXT | Tnfa.END_TEXT | Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY
                | Tnfa.ABS_BEGIN | Tnfa.ABS_END | Tnfa.FINAL_END | Tnfa.PREV_MATCH_END | Tnfa.GRAPH_BOUNDARY
                | Tnfa.BEGIN_TEXT_UNIX | Tnfa.END_TEXT_UNIX | Tnfa.FINAL_END_UNIX;
            boolean anyAccept = false;
            for (int i = 0; i < cnt; i++) {
                if (k.stateAt(i) == nfa.accept) {
                    acceptIntersect &= k.maskAt(i);
                    anyAccept = true;
                }
            }
            stateAcceptMask[s] = anyAccept ? acceptIntersect : 0;
            if (anyAccept && cutRejectExitBits != 0) {
                // E7: mark the accepting state when one of its ACCEPT
                // configs carries a cutReject fork's EXIT bit — a \X
                // cluster's exit. The runner rejects such an accept at a
                // region-end cut when the cluster continues into the cut
                // code point (java's XGrapheme fail-whole). The mark rides
                // stateMeta bit 17 through the whole artifact chain.
                for (int i = 0; i < cnt; i++) {
                    if (k.stateAt(i) == nfa.accept && (k.forkAt(i) & cutRejectExitBits) != 0) {
                        cutRejectAccept.set(s);
                        break;
                    }
                }
            }
            if (entryZone != null) {
                // E9: mark the state when any config carries a cutReject
                // fork's body bit AND sits OUTSIDE that fork's entry zone —
                // CONSUMED code points of a \X cluster — AND no other config
                // of a cutReject fork sits INSIDE its zone WITHOUT an
                // assertion mask (an UNGATED atom's ENTRY — that atom needs
                // its first code point, and entered at to java's node fails
                // with hitEnd, so the state's reads must stand). A GATED
                // entry defers to its gate: the gate failing means java's
                // walk died before the atom and reads nothing (marking the
                // state is right); the gate holding means the atom is
                // entered and its check applies — the per-TRANSITION flag
                // (allStepInternal) keeps that entry's edge live. The mark
                // itself silences the state's accept gate and drives the
                // success half's survival rule; the entries are silenced
                // individually. java's \X is one node whose scan is capped
                // at to: the atom's liveness reads nothing at the region
                // end, where a real loop's (a*) does.
                boolean consumed = false;
                boolean anyUngatedEntry = false;
                for (int i = 0; i < cnt && !(consumed && anyUngatedEntry); i++) {
                    int fa = k.forkAt(i);
                    if ((fa & cutRejectBodyBits) == 0) {
                        continue;
                    }
                    int st = k.stateAt(i);
                    for (int f = 0; f < possessiveForks; f++) {
                        if ((nfa.cutRejectForks & (1 << f)) == 0) {
                            continue;
                        }
                        if ((fa & (1 << (2 * f))) == 0) {
                            continue;
                        }
                        if (entryZone[f] != null && entryZone[f][st]) {
                            if (k.maskAt(i) == 0) {
                                anyUngatedEntry = true; // this fork's ENTRY, ungated
                            }
                        } else {
                            consumed = true; // this fork's cluster code consumed
                        }
                    }
                }
                if (consumed) {
                    // E7's check pin (stateMeta bit 19): the kernel has
                    // CONSUMED cluster code points — WITHOUT the entry
                    // exemption bit 18 carries (a loop's next iteration
                    // enters ungated, and `\X+`'s give-back states must stay
                    // checked). The E7 boundary check requires this beside
                    // the accept mark (bit 17): bit 17 alone also fires on
                    // DOWNSTREAM accepts (the fork's exit bit rides the
                    // continuation), and checking those validates the
                    // pattern's END instead of the atom's exit.
                    cutRejectConsumed.set(s);
                }
                if (consumed && !anyUngatedEntry) {
                    cutRejectInternal.set(s);
                }
            }
            if (!longest && anyAccept) {
                Object seed = stateSeeds.get(s);
                if (debug) {
                    System.err.println("[stop] state " + s + " cnt=" + cnt);
                    for (int i = 0; i < cnt; i++) {
                        int st = k.stateAt(i);
                        System.err.println("[stop]   cfg[" + i + "] nfa=" + st + (st == nfa.accept ? " ACCEPT" : "")
                            + " mask=" + Integer.toBinaryString(k.maskAt(i)) + " symEdges=" + symOut[st].length);
                    }
                }
                if (stateStopOnAcceptMask != null) {
                    System.arraycopy(stopRowFor(seed, k), 0, stateStopOnAcceptMask, s * cells, cells);
                }
                if (!unpruned && !pikeCutMatters) {
                    pikeCutMatters = pikeCutHazard(k);
                }
            }
        }
        return new StateTables(stateEntryMask, stateAcceptMask, stateStopOnAcceptMask, pikeCutMatters, cutRejectAccept,
            cutRejectInternal, cutRejectConsumed);
    }

    /**
     * Perl stop-on-accept decision for one accepting state, per posFlags
     * value M. The decision is position-aware because re2j's runtime
     * closure evaluates each assertion against the current cursor's cond
     * and kills failing threads before they can claim a densePcs slot —
     * so the same DFA state can have a different "highest-priority
     * outcome" at different positions. For each M, compute the kernel's
     * DFS arrival order (re2j's densePcs semantics) skipping assertion
     * edges whose requirements aren't subset of M, then check whether any
     * sym-bearing config outranks accept in that order: if yes the runner
     * should extend the match (NEVER_STOP); if no it should stop (0).
     * Accept-unreachable-under-M also yields NEVER_STOP (no accept to
     * stop on; the runner's accept-mask check filters anyway).
     *
     * <p>Example: for {@code ^((?:$)|.)*} at pos 0 of "a", $ fails, so
     * the .-branch outranks the skip-exit MATCH and we extend; at pos 1
     * (EOF), $ holds, the $-loop-back MATCH outranks . and we stop.
     */
    @SuppressWarnings("unchecked")
    private int[] stopRowFor(Object seed, Kernel k) {
        int[] row = new int[posFlagCells];
        int cnt = k.size();
        for (int M = 0; M < posFlagCells; M++) {
            // seed is int[] (tagless) or List<Config> (tagged) — see stateSeeds
            int[] perStateOrder = seed instanceof int[] ? computePerStateOrder((int[]) seed, M)
                : computePerStateOrder((List<Config>) seed, M);
            int acceptOrder = perStateOrder[nfa.accept];
            if (acceptOrder == -1) {
                row[M] = NEVER_STOP;
                continue;
            }
            boolean higherPriSym = false;
            for (int i = 0; i < cnt; i++) {
                int st = k.stateAt(i);
                if (st == nfa.accept) {
                    continue;
                }
                if (symOut[st].length == 0) {
                    continue;
                }
                int o = perStateOrder[st];
                if (o != -1 && o < acceptOrder) {
                    higherPriSym = true;
                    break;
                }
            }
            row[M] = higherPriSym ? NEVER_STOP : 0;
        }
        return row;
    }

    /**
     * Pike-cut hazard predicate (feeds {@link DeterminizedDfa#pikeCutMatters}):
     * true iff under some posFlags M an alive AND steppable config sits
     * below the first alive accept in this kernel. The cut deletes every
     * config below an accept alive in a stepping context, so such a
     * config means the cut deleted a real continuation — a whole-input
     * walk on this artifact could then miss accepts ((a|ab) on "ab": the
     * b-continuation sits below the accept and is cut). When no state
     * trips this, every cut removed only non-steppable configs, which
     * contribute nothing to target kernels, so the artifact is identical
     * to a cut-free build and whole walks on it are exact.
     *
     * <p>Conservative: kernel masks approximate the runner's fm/sam
     * record gates from above, so this flags a superset of the real
     * hazard positions.
     */
    private boolean pikeCutHazard(Kernel k) {
        int cnt = k.size();
        for (int M = 0; M < posFlagCells; M++) {
            int firstAliveAccept = -1;
            for (int i = 0; i < cnt; i++) {
                if ((k.maskAt(i) & ~M) != 0) {
                    continue;
                } // dead under M
                if (k.stateAt(i) == nfa.accept) {
                    firstAliveAccept = i;
                    break;
                }
            }
            if (firstAliveAccept < 0) {
                continue;
            }
            for (int i = firstAliveAccept + 1; i < cnt; i++) {
                if ((k.maskAt(i) & ~M) != 0) {
                    continue;
                } // dead under M
                if (symOut[k.stateAt(i)].length > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Solve each accepting state's final register ops (φ) BEFORE the
     * register optimization, so the CFG pass sees final blocks along with
     * transition ops. Tagless accepts arrive here with their kernels
     * already packed: finalRegops yields empty ops (no registers), but
     * the per-M aliveness variants are still computed — an accept state
     * whose configs carry DIFFERENT emptyMasks is an OR of
     * assertion-gated accepts, which the conjunctive stateAcceptMask
     * (intersection) collapses to "always alive" (e.g.
     * {@code Z(?:\A|\B)} matching at pos 1 where \A and \B both fail).
     */
    private void solveFinalOps() {
        int n = kernels.size();
        // states discovered after the last cut binding never grew the
        // table (bindCuts returns early when no cuts were recorded for
        // them) — grow to the final kernel count so the reads below see
        // null (no override) instead of falling off the end. Found by the
        // WBS item-7 jur twins: (.{0,5}){3,} records cuts early, then the
        // bounded-repeat desugar discovers later kernels.
        if (cutOverrideByState != null && cutOverrideByState.length < n) {
            cutOverrideByState = Arrays.copyOf(cutOverrideByState, n);
        }
        for (int s = 0; s < n; s++) {
            if (!accept.get(s)) {
                continue;
            }
            DfaStateBuilder sb = builders.get(s);
            Kernel k = kernels.get(s);
            // Growth guard: bindCuts sizes cutOverrideByState to the kernel
            // count AT BIND TIME; kernels discovered after the last bind
            // (no cut pairs of their own) sit beyond the array's tail —
            // null there, exactly like the never-bound case (found by the
            // evidence-re-base jur-lane matrix: a nested-quantifier shape
            // whose cut binds all happened before late whole-side states).
            int[] cutPairs =
                cutOverrideByState == null || s >= cutOverrideByState.length ? null : cutOverrideByState[s];
            if (Boolean.getBoolean("tdfa.debug.finals") && cutPairs != null) {
                System.err.println("  [finals] state " + s + " cutPairs=" + Arrays.toString(cutPairs));
            }
            if (k.boxed != null) {
                sb.finalOpsArr = variants.finalRegops(k.boxed, cutPairs);
                if (Boolean.getBoolean("tdfa.debug.finals") && cutPairs != null) {
                    System.err.println("  [finals] state " + s + " ops=" + Arrays.toString(sb.finalOpsArr)
                        + (sb.finalOpsVariants != null ? " variants=" + Arrays.deepToString(sb.finalOpsVariants) : ""));
                }
                variants.computeFinalVariants(sb, k.boxed, cutPairs);
            } else {
                sb.finalOpsArr = null;
                variants.computeFinalVariantsPacked(sb, k.packed);
            }
        }
    }

    // ---------------- Algorithm 3 building blocks ----------------

    /**
     * ε-closure via DFS with priority-ordered exploration (paper Algorithm 3).
     * Uses a stack (LIFO): children pushed in REVERSE priority order so the
     * highest-priority child is on top and popped first. This ensures the
     * leftmost-greedy preferred path is explored all the way down before
     * lower-priority alternatives.
     * <p>
     * When the accept state is reached, remaining configs on the stack are
     * suppressed (they're all lower-priority — DFS has already explored
     * higher-priority paths). This prevents the DFA from having transitions
     * that follow lower-priority alternatives past an accept.
     */
    List<Config> epsilonClosure(List<Config> seed) {
        List<Config> out = new ArrayList<>(seed.size() * 2);
        cutScratchN = 0;
        // For deterministic exploration we visit (state, mask) pairs — same NFA state
        // can appear with different assertion masks (e.g. loop entered 0 vs 1 times).
        // A visited set keyed only on state would wrongly suppress the second path.
        // Open-addressing primitive (state<<32|mask) set: a boxed HashSet<Long>
        // would allocate a Long per visited config per closure call — the #1
        // allocation site on wide-class determinization. Initial size seed*2 (not
        // seed*8): closures grow it geometrically on demand, and the smaller initial
        // table saves ~2/3 of the per-call fill cost on the 1.4 M closure calls of
        // large determinizations.
        long[] visitedSM = new long[Math.max(16, Integer.highestOneBit(seed.size() * 2 - 1) << 1)];
        int visitedMask = visitedSM.length - 1;
        int visitedCount = 0;
        // The fork's ALTERNATION COMMIT (atomic groups, possessive bodies):
        // java commits the fork to the first alternative that COMPLETES,
        // not the first that steps. The closure pops in priority order, so
        // a PURE EXIT (bit 2f+1 set, 2f clear — past the fork's exit edge)
        // marks the fork committed here, and every LATER PURE BODY member
        // (bit 2f set, 2f+1 clear — inside the body, never exited) of a
        // committed fork is dead: the backtracker's lower-priority
        // alternatives it would only reach after the committed one's body
        // succeeded. A member carrying BOTH bits re-entered the body
        // (a loop's next iteration) — the alternation reset, alive.
        int committedForks = 0;
        // Forks whose loop ENTRY (rank 3 — the s0→hub routing) was crossed in
        // THIS closure: the hub's ITERATE edge crossed right after is the
        // first body entry, not a completed iteration — the iterate-fire is
        // suppressed for them here. Reset per closure.
        int enteredNow = 0;
        ArrayDeque<Config> stack = new ArrayDeque<>();
        // Push seed configs in reverse so the first seed config is on top (popped first).
        // A pre-push membership check skips seeds whose (state,mask) was already
        // POPPED (marked visited) — they would die at the pop check anyway. Seeds
        // still un-popped are pushed normally: the first POP of a key wins (DFS
        // priority order), so marking at push time would reverse the winner among
        // co-resident duplicates — see the child-loop comment below.
        for (int i = seed.size() - 1; i >= 0; i--) {
            Config c = seed.get(i);
            long key = visitKey(c.state, c.emptyMask, c.forkArr);
            if (containsKey(visitedSM, visitedMask, key)) {
                continue;
            }
            stack.push(c);
        }
        if (epochCtr == Integer.MAX_VALUE) {
            Arrays.fill(maskEpoch, 0);
            epochCtr = 1;
        }
        final int epoch = ++epochCtr;
        while (!stack.isEmpty()) {
            meter.tick();
            Config c = stack.pop();
            // The stack watermark when this config was popped: everything
            // pushed ABOVE it belongs to this config's own ε-expansion (the
            // sibling children of the edge being traversed) and is protected
            // from an ITERATE-crossing give-back kill; everything below was
            // minted earlier and is killable.
            final int expandBase = stack.size();
            if (possessiveForks > 0 && c.forkArr != 0) {
                for (int f = 0; f < possessiveForks; f++) {
                    // PER-FORK bits, regardless of other forks' bits: a
                    // nested construct's config carries the outer fork's
                    // membership beside the inner's, and the inner's
                    // commit must still kill its uncompleted alternatives.
                    int fa = (c.forkArr >> (2 * f)) & 3;
                    if (fa == 2) {
                        committedForks |= 1 << f;
                    } else if (fa == 1 && (committedForks & (1 << f)) != 0) {
                        if (zoneBodyFires(f, c.state)) {
                            c = null; // body-only member of a committed fork: dead
                            break;
                        }
                        // An unconsumed member of a non-nullable body after
                        // an exit: another invocation's fresh entry (see
                        // forkFreshEntry) — alive.
                    }
                }
                if (c == null) {
                    continue;
                }
            }
            long key = visitKey(c.state, c.emptyMask, c.forkArr);
            int slot = (int) (mix(key) & visitedMask);
            while (visitedSM[slot] != 0) {
                if (visitedSM[slot] == key) {
                    slot = -1;
                    break;
                }
                slot = (slot + 1) & visitedMask;
            }
            if (slot < 0) {
                continue;
            }
            visitedSM[slot] = key;
            if (++visitedCount * 2 > visitedMask) {
                visitedSM = growVisited(visitedSM);
                visitedMask = visitedSM.length - 1;
            }
            if (maskEpoch[c.state] != epoch) {
                maskEpoch[c.state] = epoch;
                Arrays.fill(maskBitset, c.state * maskWords, (c.state + 1) * maskWords, 0L);
                if (surfaceTags != null) {
                    firstPopLEpoch[c.state] = epoch;
                    firstPopL[c.state] = c.l;
                }
            }
            maskBitset[c.state * maskWords + (c.emptyMask >>> 6)] |= 1L << (c.emptyMask & 63);
            out.add(c);
            // Per-kernel spike bound (weighted bytes): kernelsTotal only
            // counts after addState, so a single closure of a
            // nested-counted bomb could otherwise exhaust the heap on
            // its own. Tag-aware: the config weight carries its regs.
            if ((out.size() + 1) * (long) kernelConfigBytes > maxClosureBytes) {
                throw new PatternTooLargeException(
                    "pattern too large: TDFA ε-closure exceeds the closure spike budget (" + (out.size() + 1)
                        + " configs x " + kernelConfigBytes + " weighted bytes, cap " + maxClosureBytes + "; " + c.state
                        + " reached — raise -D" + Budgets.COMPILE_MEMORY_PROP + ")");
            }
            // Push children in REVERSE priority order. Same contract as the seeds:
            // the pre-push check skips only already-POPPED keys; co-resident
            // duplicates are all pushed (each needs its own tag history — the
            // first pop decides which survives) and resolved at pop time.
            int[] eps = epsOut[c.state];
            for (int i = eps.length - 1; i >= 0; i--) {
                int idx = eps[i];
                int to = nfa.epsTo[idx];
                // Subsumption cut — the exact form of the empty-iteration cut.
                // A re-arrival (to, newMask) is SUBSUMED when an earlier,
                // higher-priority variant (to, m') with m' ⊆ newMask was already
                // popped: at every position where the re-arrival's path is alive
                // (newMask ⊆ posFlags), the earlier variant is alive too, and from
                // the same NFA state produces the same continuations — re2j's pike
                // VM realizes this by per-position pc dedup (its threads carry no
                // deferred masks, so the FIRST alive thread to reach a pc wins).
                // For nullable loop bodies the re-entry around the ε-cycle carries
                // the cycle's accumulated assertion bits — a superset of the entry
                // variant's — so empty iterations die here ((?:.*?9{0,}\b){1,} on
                // "99x" matches [0,0) like the refs, not [0,3)). Incomparable-mask
                // re-arrivals survive ((?:^|$)+ needs both the BEGIN and END
                // junction variants); that is the difference from a blanket
                // state-only dedup, and it is what the position-aware tables
                // downstream rely on. Masks are at most 7 bits: exact submask check
                // over a per-state popped-mask bitset (three words, see submaskPopped).
                int edgeEmpty = nfa.epsEmptyMask[idx];
                int newMask = c.emptyMask | edgeEmpty;
                int edgeFork = nfa.epsForkRole[idx];
                int newFork = c.forkArr;
                if (simFork >= 0 && edgeFork != 0) {
                    // Sub-simulation mode (the exit-gate lookahead, see
                    // buildExitGates): this fork's boundary edges are not
                    // crossed. ITERATE records completion — the pending
                    // iteration finishing over the simulated input is the
                    // answer the lookahead exists to compute — and every
                    // other role (BODY re-entry, EXIT, ENTER) simply drops
                    // the config from the simulation (it left the
                    // construct; it can no longer complete this iteration).
                    int role = edgeFork - 1;
                    if ((role >>> 2) == simFork) {
                        if ((role & 3) == 2 && simCountCompletion) {
                            simCompleted = true;
                        }
                        continue;
                    }
                }
                if (edgeFork != 0) {
                    // The role encoding: (forkId << 2) | rank — rank 0 = BODY
                    // (the construct's entry edge: set the fork's body bit),
                    // 1 = EXIT (the possessive skip edge, the atomic's hub
                    // edge, the bounded wrap's exit hub: clear the fork's
                    // bits and set the exit bit — leaving the construct is
                    // committing out, and the continuation carries the exit
                    // bit so the step's give-back can drop it), 2 = ITERATE
                    // (the loop's back edge: an iteration COMPLETED — set
                    // the body bit and fire the give-back HERE, killing the
                    // fork's pure-exit configs minted before this crossing.
                    // For a repeated body the exit-after-k dies exactly when
                    // iteration k+1 completes — java's backtracker — and a
                    // body member merely STEPPING is not completion: the
                    // iteration may still fail mid-way and the exit must
                    // live, (?:(?>[ab])a)++b on "aab"), 3 = ENTER (the
                    // STAR_PLAIN initial entry's s0→hub routing: the iterate
                    // crossing that follows in the same closure is the first
                    // body entry, not a completion — suppress the fire). A
                    // config crossing BODY while already exit-marked keeps
                    // BOTH bits: a re-entry (a loop's next iteration past a
                    // previous exit), which neither fires nor is dropped.
                    int role = edgeFork - 1;
                    int fork = role >>> 2;
                    int rank = role & 3;
                    if (rank == 0 || rank == 2 || rank == 3) {
                        newFork |= 1 << (2 * fork); // BODY/ITERATE/ENTER: join/continue the fork's body side
                        // The fork's ENTRY resets its commit — a re-entry (a
                        // loop's next iteration, the + hub iterating back to
                        // the body start) is a FRESH alternation, not a
                        // lower-priority alternative the previous exit's
                        // commit should kill. The alternatives within the
                        // body enter through the body's own ε-children,
                        // never this edge, so the reset is invisible to them.
                        committedForks &= ~(1 << fork);
                        if (rank == 2) {
                            if ((enteredNow & (1 << fork)) == 0) {
                                fireIteration(fork, out, stack, expandBase);
                            }
                        } else if (rank == 3) {
                            enteredNow |= 1 << fork;
                        }
                    } else {
                        // EXIT: leaving the fork is committing OUT — clear the
                        // fork's bits (an entry-wrap context must not pollute
                        // the exit path) and mark the exit side.
                        newFork = (newFork & ~(3 << (2 * fork))) | (1 << (2 * fork + 1));
                    }
                }
                if (newFork == 0 && maskEpoch[to] == epoch
                    && submaskPopped(maskBitset, to * maskWords, maskWords, newMask)) {
                    if (surfaceTags != null) {
                        recordCut(idx, to, newMask, c);
                    }
                    continue;
                }
                long childKey = visitKey(to, newMask, newFork);
                if (containsKey(visitedSM, visitedMask, childKey)) {
                    if (surfaceTags != null) {
                        recordCut(idx, to, newMask, c);
                    }
                    continue;
                }
                int tag = nfa.epsTag[idx];
                int newL;
                if (tag == Tnfa.NO_TAG || tag < 0) {
                    newL = c.l;
                } else {
                    newL = hist.intern(appendTag(hist.content(c.l), tag));
                }
                // In longest-match mode all NFA states of the closure survive
                // (no priority suppression); pri stays 0 there.
                int childPri = !longest ? Math.max(c.pri, nfa.epsPri[idx]) : 0;
                stack.push(new Config(to, c.regs, c.h, newL, newMask, childPri, newFork));
            }
        }
        return out;
    }

    /**
     * The give-back for a LOOP fork, fired at the ITERATE-edge crossing: an
     * iteration of the fork's loop just completed, so every PURE-EXIT member
     * of the fork minted BEFORE this crossing dies — java's exit-after-k
     * lives only while iteration k+1 has not completed. The sibling SKIP
     * child minted by the SAME hub crossing (the exit-after-k+1, pushed
     * above {@code base} during this config's expansion) is protected; so
     * is anything this expansion already pushed. The kill reaches both the
     * already-popped configs in {@code out} (they would step) and the
     * pending ones on {@code stack} below the watermark (they would pop).
     */
    private void fireIteration(int fork, List<Config> out, ArrayDeque<Config> stack, int base) {
        meter.tick();
        int mask = 3 << (2 * fork);
        int exitOnly = 2 << (2 * fork);
        for (int i = out.size() - 1; i >= 0; i--) {
            if ((out.get(i).forkArr & mask) == exitOnly) {
                out.remove(i);
            }
        }
        // Scan the pre-expansion region of the stack (the oldest `base`
        // entries, from the deque's tail) without disturbing order.
        Iterator<Config> it = stack.descendingIterator();
        int seen = 0;
        while (it.hasNext() && seen < base) {
            Config s = it.next();
            seen++;
            if ((s.forkArr & mask) == exitOnly) {
                it.remove();
            }
        }
    }

    /**
     * Compute per-state DFS arrival order (re2j's densePcs semantics) for the
     * closure rooted at {@code seed}, assuming the cursor's position-flags
     * are exactly {@code posMask}. Assertion ε-edges whose required bits
     * aren't subset of {@code posMask} are skipped — mirroring re2j's
     * runtime closure, which kills threads failing EMPTY_WIDTH before they
     * can claim a densePcs slot.
     *
     * <p>Unlike {@link #epsilonClosure} which tracks (state, mask) pairs to
     * preserve assertion-mask info, this does strict per-state dedup: each
     * NFA state is visited at most once, the first time any of its masks
     * would be popped.
     *
     * <p>The resulting order matches re2j's recursive DFS — a state's entire
     * subtree is fully explored before any of its lower-priority siblings.
     * Without this, patterns like ((^|.)* ) get the wrong priority: alt (^|.)
     * is re-visited with mask=BEGIN_TEXT via the loop-back, and dotState
     * ends up "before" accept in (state,mask) arrival order even though
     * re2j (which visits alt once) places it after.
     *
     * @param posMask runtime position-flags (subset of
     *                {@code BEGIN_TEXT|END_TEXT|WORD_BOUNDARY|NO_WORD_BOUNDARY});
     *                0xF ("all assertions hold") makes every assertion edge
     *                traversable, so ordering ignores assertion gating.
     * @return int[] indexed by NFA state; value = arrival index (0-based),
     * or -1 for unreachable states (incl. states only reachable via
     * assertion edges whose requirements aren't in posMask).
     */
    int[] computePerStateOrder(int[] seedStates, int posMask) {
        return computePerStateOrderDfs(seedStates, posMask);
    }

    int[] computePerStateOrder(List<Config> seed, int posMask) {
        int[] seedStates = new int[seed.size()];
        for (int i = 0; i < seed.size(); i++) {
            seedStates[i] = seed.get(i).state;
        }
        return computePerStateOrderDfs(seedStates, posMask);
    }

    private int[] computePerStateOrderDfs(int[] seedStates, int posMask) {
        if (psoOrder == null || psoOrder.length < nfa.stateCount) {
            psoOrder = new int[nfa.stateCount];
            psoVisited = new boolean[nfa.stateCount];
            psoStack = new int[Math.max(nfa.stateCount * 2, 64)];
        }
        int[] order = psoOrder;
        boolean[] visited = psoVisited;
        int[] stackArr = psoStack;
        Arrays.fill(order, 0, nfa.stateCount, -1);
        Arrays.fill(visited, 0, nfa.stateCount, false);
        int sp = 0;
        for (int i = seedStates.length - 1; i >= 0; i--) {
            int s = seedStates[i];
            if (!visited[s]) {
                stackArr[sp++] = s;
            }
        }
        int counter = 0;
        while (sp > 0) {
            meter.tick(); // per popped node: this DFS runs 64× per accepting state
            int s = stackArr[--sp];
            if (visited[s]) {
                continue;
            }
            visited[s] = true;
            order[s] = counter++;
            int[] eps = epsOut[s];
            for (int i = eps.length - 1; i >= 0; i--) {
                int idx = eps[i];
                int required = nfa.epsEmptyMask[idx];
                if ((required & ~posMask) != 0) {
                    continue;
                } // assertion fails at this position
                int to = nfa.epsTo[idx];
                if (!visited[to]) {
                    if (sp == stackArr.length) {
                        stackArr = Arrays.copyOf(stackArr, sp * 2);
                        psoStack = stackArr;
                    }
                    stackArr[sp++] = to;
                }
            }
        }
        return order;
    }

    /**
     * Step every config in {@code configs} that has an outgoing symbol
     * transition matching one of the active edges, preserving the list's
     * priority order (it is a live-set of ONE assertion context — every
     * config is a priority competitor).
     *
     * <p>Pike-cut (Perl pruned mode, {@code uncutStep == false}): when the
     * first accept config in the list is alive in this context
     * ({@code ctxMask ⊇ acceptEmptyMask}), every config below it is cut
     * exactly like a pike VM cuts threads below a match-recording thread —
     * they can never produce the answer. Contexts where the accept is
     * dead keep the fallbacks: no accept fired there, so nothing was cut.
     * {@code uncutStep == true} (the partial-whole side sweep) skips the
     * cut: whole-input walks must follow the continuations past an
     * earlier accept (see {@link #wholeSideStep}).
     *
     * <p>Stepping resets emptyMask to 0 — assertions are position-bound;
     * the context's OR-mask rides the emitted range as requiredMask.
     */
    List<Config> stepOnSymbol(List<Config> configs, long[] activeEdges, int ctxMask, boolean uncutStep) {
        int firstAcceptIdx = -1;
        int acceptEmptyMask = 0;
        boolean suppress = false;
        if (!longest && !unpruned && !uncutStep) {
            for (int i = 0; i < configs.size(); i++) {
                Config c = configs.get(i);
                if (c.state == nfa.accept) {
                    firstAcceptIdx = i;
                    acceptEmptyMask = c.emptyMask;
                    break;
                }
            }
            if (firstAcceptIdx >= 0 && (acceptEmptyMask & ~ctxMask) == 0) {
                suppress = true;
                if (debug) {
                    System.err.println("[step] PIKE-CUT accept@" + firstAcceptIdx + " mask="
                        + Integer.toBinaryString(acceptEmptyMask) + " ctx=" + Integer.toBinaryString(ctxMask));
                }
            }
        }
        List<Config> out = new ArrayList<>();
        // The possessive fork rule's GIVE-BACK half, applied
        // per range in closure-priority order: the FIRST config carrying a
        // fork's BODY bit that steps on this range marks the fork fired;
        // every later PURE EXIT config of that fork is dropped for this
        // range (the body consumed, the exit cannot compete here). The
        // lower-priority BODY alternatives are NOT dropped — they are the
        // alternation's other candidates, and they die at CLOSURE time
        // when the fork commits to the first completing alternative
        // (the alternation commit above), mirroring java's
        // try-in-order-until-success backtracker.
        // SUSPENDED in loop-composition kernels: a config carrying BOTH
        // bits of some fork is a re-entry OR (the kernel-split landing) a
        // plain greedy loop's ENTER-stamped EXIT path — the backtrack
        // point. The loop's different iteration counts share this kernel;
        // the LATER exit's fresh body fires its fork and would drop the
        // EARLIER exit's completed continuation — java's backtrack
        // fallback. The possessive wraps' exit chains stay exit-only (no
        // ENTER stamp) and keep the give-back; the truncated-exit paths
        // (no loop, no stamp) die to it as before.
        boolean loopComposition = false;
        if (possessiveForks > 0) {
            for (Config c : configs) {
                int fa = c.forkArr;
                for (int f = 0; f < possessiveForks && fa != 0; f++, fa >>>= 2) {
                    if ((fa & 3) == 3) {
                        loopComposition = true;
                        break;
                    }
                }
                if (loopComposition) {
                    break;
                }
            }
        }
        int fired = possessiveForks > 0 && (simFork >= 0 || !loopComposition) ? 0 : -1;
        for (int ci = 0; ci < configs.size(); ci++) {
            if (suppress && ci > firstAcceptIdx) {
                continue; // pike-cut: lower-priority paths past the first live accept
                // can never win once that accept fires in this context
            }
            Config c = configs.get(ci);
            if (fired != -1 && c.forkArr != 0) {
                int fa = c.forkArr;
                for (int f = 0; f < possessiveForks; f++) {
                    int bodyBit = 1 << (2 * f);
                    // Only the PURE EXIT is dropped (the give-back: the
                    // body stepped, the exit cannot compete on this range).
                    // Pure body members are the alternation's other
                    // alternatives — they die at closure time when the
                    // fork commits to the first completing alternative,
                    // not here at step time. BOTH-bits members (the loop
                    // re-entry; the plain greedy loop's EXIT path since the
                    // kernel-split landing stamps its exit edge ENTER) are
                    // immune — the backtrack point, never the give-back's
                    // target.
                    if (((fa >> (2 * f)) & 3) == 2 && (fired & bodyBit) != 0) {
                        c = null; // a later exit-only member: the give-back drop
                        break;
                    }
                }
                if (c == null) {
                    continue;
                }
            }
            boolean stepped = false;
            for (int idx : symOut[c.state]) {
                meter.tick(); // per (config, symbol): step's cost is this loop
                if ((activeEdges[idx >> 6] & (1L << (idx & 63))) != 0) {
                    // emptyMask resets on step (assertions are position-bound,
                    // gated via requiredMask); fork bits SURVIVE — the fork
                    // spans its construct, and every boundary edge out of it
                    // carries the EXIT role that resets them (possessive's
                    // exit edges, atomic's hub edge).
                    out.add(new Config(nfa.symTo[idx], c.regs, c.l, HistTable.EMPTY_ID, 0, c.pri, c.forkArr));
                    stepped = true;
                }
            }
            if (stepped && fired != -1 && c.forkArr != 0) {
                for (int f = 0; f < possessiveForks; f++) {
                    // Only a PURE BODY member (bit 2f set, 2f+1 clear) of a
                    // NON-LOOP fork fires the give-back at step time (atomic
                    // groups, QUEST bodies, the bounded wrap — their exit
                    // continuations exist only after a completion, so a
                    // stepping body member means the construct is still
                    // eating). LOOP forks fire at the closure's ITERATE
                    // crossing instead (fireIteration): a body member merely
                    // stepping is not completion — the iteration may still
                    // fail mid-way and the exit must live. A BOTH-bits member
                    // re-entered the body (a loop's next iteration past a
                    // previous exit) — its step is a new iteration, and the
                    // fork's exit continuation beside it is a FOLLOWING
                    // construct's path (\X+\X's second \X), not the
                    // give-back the fork must prevent.
                    // An unconsumed pure body of a NON-NULLABLE fork does
                    // not fire either (zoneBodyFires): nothing of its own
                    // invocation is consumed, so every exit beside it is
                    // another invocation's completed exit — the backtrack
                    // fallback java keeps (a?(?>a|..)b on "abb").
                    if (((c.forkArr >> (2 * f)) & 3) == 1 && (loopForks & (1 << f)) == 0 && zoneBodyFires(f, c.state)) {
                        fired |= 1 << (2 * f);
                    }
                }
            }
        }
        return out;
    }

    /**
     * Topologically sort register ops — paper §3.3 Algorithm 6
     * ({@code topological_sort}). {@code I[r]} counts the remaining COPY ops
     * that READ register {@code r}; an op is emittable only when
     * {@code I[dst] = 0}, so every read of a register happens before any op
     * (COPY or SET) updates it: old values are consumed before they are
     * overwritten, which resolves both copy-chain (RAW) and copy-vs-set
     * (WAR) hazards.
     *
     * <p>A stall with ops remaining means the remainder is exactly a set of
     * cyclic copy dependencies. Trivial cycles (self-copies, dst = src) are
     * no-ops and ignored; any remaining copy with dst != src forms a
     * <em>non-trivial</em> cycle — unexecutable without a temporary register
     * — so the function returns false and the caller ({@code tryMap}, paper
     * §2 {@code map} line 43 {@code return topological_sort(O)}) rejects the
     * mapping: determinization creates a fresh state instead of emitting a
     * value-corrupting copy cycle. The cycle remainder is appended in
     * original order either way, as the paper's Algorithm 6 does.
     *
     * @return true iff no non-trivial cycle was found; {@code ops} is
     *         reordered in place.
     */
    boolean topologicalSort(List<int[]> ops) {
        int n = ops.size();
        if (n < 2) {
            return true;
        }
        boolean hasAppend = false;
        for (int[] op : ops) {
            if (op[0] == OP_APPEND_POS) {
                hasAppend = true;
                break;
            }
        }
        if (hasAppend) {
            return topologicalSortUnits(ops);
        }
        int maxReg = 0;
        for (int[] op : ops) {
            maxReg = Math.max(maxReg, op[1]);
            if (op[0] == OP_COPY) {
                maxReg = Math.max(maxReg, op[2]);
            }
        }
        if (topoReads == null || topoReads.length <= maxReg) {
            int cap = Math.max(64, Integer.highestOneBit(maxReg) << 1);
            topoReads = new int[cap];
            topoTouched = new int[cap];
        }
        if (topoRemoved == null || topoRemoved.length < n) {
            int cap = Math.max(8, n * 2);
            topoRemoved = new boolean[cap];
            topoOut = new int[cap][];
        }
        int[] reads = topoReads;
        // I[r] = number of ops in O that read register r (COPY sources; SETs
        // read nothing). Registers entering I are recorded for the zero-back.
        int touched = 0;
        for (int[] op : ops) {
            if (op[0] == OP_COPY && reads[op[2]]++ == 0) {
                topoTouched[touched++] = op[2];
            }
        }
        boolean[] removed = topoRemoved;
        int[][] out = topoOut;
        int remaining = n;
        int w = 0;
        boolean progress = true;
        while (remaining > 0 && progress) {
            progress = false;
            for (int i = 0; i < n; i++) {
                meter.tick(); // per scanned op per round: O(n²) worst case
                if (removed[i]) {
                    continue;
                }
                int[] op = ops.get(i);
                if (reads[op[1]] != 0) {
                    continue;
                }
                out[w++] = op;
                removed[i] = true;
                remaining--;
                progress = true;
                if (op[0] == OP_COPY) {
                    reads[op[2]]--;
                }
            }
        }
        boolean nontrivialCycle = false;
        if (remaining > 0) {
            for (int i = 0; i < n; i++) {
                if (removed[i]) {
                    continue;
                }
                int[] op = ops.get(i);
                if (op[0] == OP_COPY && op[1] != op[2]) {
                    nontrivialCycle = true;
                }
                out[w++] = op;
            }
        }
        for (int i = 0; i < touched; i++) {
            reads[topoTouched[i]] = 0;
        }
        Arrays.fill(removed, 0, n, false);
        for (int i = 0; i < n; i++) {
            ops.set(i, out[i]);
        }
        return !nontrivialCycle;
    }

    /**
     * Multi-valued twin of {@link #topologicalSort}: append chains are
     * scheduled as UNITS under the same READERS-BEFORE-WRITERS rule the
     * copy-only twin implements (a writer is blocked while any other
     * pending unit still reads its destination). Every unit — copy or
     * chain — models the same parallel-assignment semantics: it reads
     * SOURCE-state registers and writes TARGET-state registers, and a
     * renamed chain may write a register that another unit's source
     * lineage still needs to read (the append form of the classic copy
     * shuffle hazard), so the reader must go first. A chain's leading
     * {@code dst ← src} append is its only external read; the trailing
     * {@code dst ← dst} self-appends (the trivial cycles the paper's
     * topological sort ignores) are internal to the unit. A stall that
     * leaves more than lone trivial self-units pending is a genuine
     * cross-unit cycle and rejects the mapping.
     */
    private boolean topologicalSortUnits(List<int[]> ops) {
        int n = ops.size();
        // Unit boundaries: append chains are maximal runs of append ops
        // sharing one dst (their construction order); every other op is its
        // own unit.
        int[] uStart = new int[n];
        int[] uEnd = new int[n];
        int[] uRead = new int[n];
        int[] uWrite = new int[n];
        int units = 0;
        for (int i = 0; i < n;) {
            int[] op = ops.get(i);
            int opc = op[0];
            if (opc == OP_APPEND_POS) {
                int dst = op[1];
                int j = i + 1;
                while (j < n) {
                    int[] nx = ops.get(j);
                    if (nx[0] != OP_APPEND_POS || nx[1] != dst) {
                        break;
                    }
                    j++;
                }
                uStart[units] = i;
                uEnd[units] = j;
                uWrite[units] = dst;
                uRead[units] = op[2] == dst ? -1 : op[2];
                units++;
                i = j;
            } else {
                uStart[units] = i;
                uEnd[units] = i + 1;
                uWrite[units] = op[1];
                uRead[units] = opc == OP_COPY && op[2] != op[1] ? op[2] : -1;
                units++;
                i++;
            }
        }
        boolean[] emitted = new boolean[units];
        int[][] out = new int[n][];
        int w = 0;
        int remaining = units;
        boolean progress = true;
        while (remaining > 0 && progress) {
            progress = false;
            for (int u = 0; u < units; u++) {
                meter.tick();
                if (emitted[u]) {
                    continue;
                }
                // Readers before writers: u is blocked while any OTHER
                // pending unit still needs to READ u's destination.
                boolean blocked = false;
                for (int v = 0; v < units && !blocked; v++) {
                    if (v != u && !emitted[v] && uRead[v] == uWrite[u] && uRead[v] >= 0) {
                        blocked = true;
                    }
                }
                if (blocked) {
                    continue;
                }
                for (int k = uStart[u]; k < uEnd[u]; k++) {
                    out[w++] = ops.get(k);
                }
                emitted[u] = true;
                remaining--;
                progress = true;
            }
        }
        if (remaining > 0) {
            // Cycle remainder: only lone trivial self-units (a self-copy,
            // or a chain whose own dst is its src) may remain; anything
            // else is a cross-unit cycle — reject.
            boolean nontrivial = false;
            for (int u = 0; u < units; u++) {
                if (emitted[u]) {
                    continue;
                }
                if (uEnd[u] - uStart[u] != 1) {
                    nontrivial = true; // a whole chain cannot be a self-unit
                } else {
                    int[] op = ops.get(uStart[u]);
                    if (op[0] == OP_COPY && op[1] != op[2]) {
                        nontrivial = true;
                    }
                }
                for (int k = uStart[u]; k < uEnd[u]; k++) {
                    out[w++] = ops.get(k);
                }
            }
            for (int i = 0; i < n; i++) {
                ops.set(i, out[i]);
            }
            return !nontrivial;
        }
        for (int i = 0; i < n; i++) {
            ops.set(i, out[i]);
        }
        return true;
    }

    /**
     * Append one tag to a history sequence, returning a fresh array (the
     * shared EMPTY sentinel maps to a single-element sequence).
     */
    @SuppressWarnings("ReferenceEquality")
    int[] appendTag(int[] seq, int tag) {
        // Reference compare against the shared EMPTY sentinel is the point
        // (hash-consed histories share one array; value-equality would
        // rescan every empty history).
        if (seq == EMPTY || seq.length == 0) {
            return new int[]{tag};
        }
        int[] out = new int[seq.length + 1];
        System.arraycopy(seq, 0, out, 0, seq.length);
        out[seq.length] = tag;
        return out;
    }

    /**
     * Hashable intern key for one cell's active-edge bitset (deterministic
     * first-seen id assignment — no rescanning of earlier sets).
     */
    private static final class ActiveSetKey {
        final long[] bits;
        final int hash;

        ActiveSetKey(long[] bits) {
            this.bits = bits;
            this.hash = Arrays.hashCode(bits);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ActiveSetKey && Arrays.equals(bits, ((ActiveSetKey) o).bits);
        }
    }

    /**
     * One DFA state's kernel (the subset-construction closure) in one of
     * two forms:
     * <ul>
     * <li>{@code boxed} — the closure as Configs in arrival (priority)
     * order. Needed by every consumer that reads registers or tag
     * histories: tryMap's register bijection, the final-φ solver, the
     * transition-op allocator. Tagged compiles retain it for the state's
     * whole lifetime.</li>
     * <li>{@code packed} — the (state, emptyMask) projection, 2 ints per
     * config. Everything the mask/aliveness consumers need (entry/accept
     * masks, stop table, final-variant aliveness).</li>
     * </ul>
     *
     * <p>Tagless compiles (tags == 0) have no registers or histories, so
     * once a state is processed nothing can read its boxed configs: pack()
     * replaces them with the projection (~8 B/config vs ~48 B+ boxed —
     * boxed kernels would dominate the heap on six-figure-state
     * determinizations). Tagged compiles never pack. Both forms expose
     * the same accessors, so mask-only consumers are form-agnostic.
     */
    static final class Kernel {
        List<Config> boxed;
        int[] packed;

        Kernel(List<Config> boxed) {
            this.boxed = boxed;
        }

        /**
         * Replace the boxed closure with its (state, emptyMask)
         * projection. Tagless compiles only, after the state is fully
         * processed — the boxed form is the memory-dominant part of a
         * giant determinization and has no reader left at that point.
         */
        void pack() {
            int[] p = new int[boxed.size() * 3];
            for (int i = 0; i < boxed.size(); i++) {
                p[i * 3] = boxed.get(i).state;
                p[i * 3 + 1] = boxed.get(i).emptyMask;
                p[i * 3 + 2] = boxed.get(i).forkArr;
            }
            packed = p;
            boxed = null;
        }

        int size() {
            return packed != null ? packed.length / 3 : boxed.size();
        }

        int stateAt(int i) {
            return packed != null ? packed[i * 3] : boxed.get(i).state;
        }

        int maskAt(int i) {
            return packed != null ? packed[i * 3 + 1] : boxed.get(i).emptyMask;
        }

        int forkAt(int i) {
            return packed != null ? packed[i * 3 + 2] : boxed.get(i).forkArr;
        }
    }

    /**
     * One assertion context of a closure: the configs alive under one
     * alive-mask pattern over the runtime posFlags values, in
     * closure-priority order, plus the OR of their emptyMasks ({@code
     * orMask} — rides the emitted ranges as requiredMask) and the
     * pattern's {@code coverage} (alive-config count; contexts are
     * emitted most-coverage first so superset live-sets precede their
     * subsets).
     *
     * <p>Perl pruned compiles split the context's stepping input at the
     * first alive accept: {@code configs} is the pike-cut list the pruned
     * sweep steps, {@code uncut} the pre-cut list the whole-side sweep
     * steps, and {@code cut} records whether anything was actually
     * removed (only then does the state grow a partial-whole side table
     * for this context). POSIX and cut-free compiles never cut
     * ({@code configs == uncut}).
     *
     * <p>The pike cut is re2j's post-match thread pruning, determinized:
     * the moment a live set contains an ACCEPT config, every config
     * ranked BELOW the first (highest-priority) alive accept is dead —
     * any match those threads reach is discarded by leftmost-first (re2j
     * records only the first Match), and non-matching continuations of
     * them are irrelevant. Without the prune, the walk extends past a
     * recorded accept via a lower-priority body and the runner's
     * unconditional lastAccept overwrite turns the result
     * leftmost-LONGEST for that window ({@code .+?\b[^\d]*} on "ß9"
     * reports [0,2) where re2j/sim/jdk report [0,1): the lazy {@code .}
     * body matched '9' although ranked below the \b-gated accept at pos
     * 1). Configs ranked ABOVE the accept are kept: their later match
     * legitimately replaces the recorded one (the stop table's
     * higherPriSym NEVER_STOP exists for exactly them). The KERNEL
     * itself is never pruned (state identity and the stop/final tables
     * see the full closure); only the stepping input — and the pre-cut
     * list survives beside it, because whole-input walks need exactly
     * those below-accept continuations ({@code (a|ab)} on "ab").
     */
    static final class LiveContext {
        final int orMask;
        final int coverage;
        final List<Config> configs;
        final List<Config> uncut;
        final boolean cut;

        LiveContext(TdfaCompiler c, int orMask, int coverage, List<Config> uncut) {
            this.orMask = orMask;
            this.coverage = coverage;
            this.uncut = uncut;
            if (c.longest || c.unpruned) {
                this.configs = uncut;
                this.cut = false;
                return;
            }
            int cutAt = firstAccept(uncut, c.nfa.accept);
            if (cutAt < 0 || cutAt == uncut.size() - 1) {
                this.configs = uncut;
                this.cut = false;
                return;
            }
            this.configs = new ArrayList<>(uncut.subList(0, cutAt + 1));
            this.cut = true;
        }
    }

    /**
     * Index of the first accept config in the list, or -1.
     */
    private static int firstAccept(List<Config> live, int accept) {
        for (int i = 0; i < live.size(); i++) {
            if (live.get(i).state == accept) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Per-state tables derived from the kernels: the carrier for what
     * {@link #computeStateTables()} hands to the {@link DeterminizedDfa}.
     */
    private static final class StateTables {
        final int[] entryMask;
        final int[] acceptMask;
        final int[] stopOnAcceptMask;
        final boolean pikeCutMatters;
        /** E7: accepting states marked cut-reject (the \X cluster's exit
         *  accepts) — indexed by state id. */
        final BitSet cutRejectAccept;
        /** E9: states with CONSUMED configs of a cutReject fork (the \X
         *  cluster's body bits outside the entry zone) — the atom's
         *  post-entry states; the flag probes silence their end reads. */
        final BitSet cutRejectInternal;
        /** E7: states with CONSUMED cut-fork code points, no entry
         *  exemption — the boundary check's exit pin (bit 19). */
        final BitSet cutRejectConsumed;

        StateTables(int[] entryMask, int[] acceptMask, int[] stopOnAcceptMask, boolean pikeCutMatters,
            BitSet cutRejectAccept, BitSet cutRejectInternal, BitSet cutRejectConsumed) {
            this.entryMask = entryMask;
            this.acceptMask = acceptMask;
            this.stopOnAcceptMask = stopOnAcceptMask;
            this.pikeCutMatters = pikeCutMatters;
            this.cutRejectAccept = cutRejectAccept;
            this.cutRejectInternal = cutRejectInternal;
            this.cutRejectConsumed = cutRejectConsumed;
        }
    }
}
