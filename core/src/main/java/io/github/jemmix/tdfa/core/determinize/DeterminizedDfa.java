package io.github.jemmix.tdfa.core.determinize;

import io.github.jemmix.tdfa.core.dfa.DfaStateBuilder;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;

import java.util.BitSet;
import java.util.List;

/**
 * Determinization output: the subset-constructed DFA before register
 * optimization, flat-array materialization and minimization (those run in
 * {@link TdfaMaterializer}).
 *
 * <p>Carries the per-state builder transition lists plus the per-state
 * tables derived from the kernels. The kernels themselves, the interning
 * index and the ε-closure scratch never leave {@link TdfaCompiler}: they
 * become unreachable together with that instance as soon as determinization
 * has produced this value.
 */
final class DeterminizedDfa {
    final int stateCount;
    final List<DfaStateBuilder> builders;
    /**
     * Ids of accepting states (bit s = state s accepts).
     */
    final BitSet accept;
    /**
     * [state] → intersection of the kernel configs' assertion masks: the
     * zero-width assertions that must hold at the position where the state
     * is entered.
     */
    final int[] entryMask;
    /**
     * [state] → intersection of the ACCEPT configs' assertion masks (0 if
     * none): the assertions that must hold for a match declared in this
     * state.
     */
    final int[] acceptMask;
    /**
     * [state * posFlagCells + posFlags] → 0 (stop on accept) or {@link
     * io.github.jemmix.tdfa.core.dfa.Tdfa#NEVER_STOP}
     * (extend). Perl mode only; null in POSIX (no reader exists there).
     */
    final int[] stopOnAcceptMask;
    /**
     * Cells per state in the posFlags-indexed tables (64, or 128 when the
     * compile's NFA gates any edge on {@link Tnfa#FINAL_END} — the axis-unset
     * plain-{@code $} bit). Derived once here; every downstream builder and
     * reader (materializer, minimizer, artifact, runner, ASM emitter) takes
     * it from the value chain so the stride is one decision, not many.
     */
    final int posFlagCells;
    /**
     * True iff the Perl pike cut deleted a steppable continuation below an
     * alive accept in some state — the condition under which whole-input
     * walks on this artifact can miss accepts (see Tdfa.pikeCutMatters()).
     * Always false for POSIX and cut-free compiles.
     */
    final boolean pikeCutMatters;
    /**
     * E7/E9: [state] → the cut-reject marks, as the stateMeta bits the
     * materializer ORs in: bit 17 = an accepting state whose accept configs
     * carry a cutReject fork's EXIT bit (the {@code \X} cluster's exits —
     * the runner rejects such an accept at a region-end cut when the cluster
     * continues into the cut code point); bit 18 = CONSUMED configs of a
     * cutReject fork, the atom's post-entry states (the flag probes silence
     * their end reads — java's {@code \X} is one node whose scan is capped
     * at the region end); bit 19 = CONSUMED with no entry exemption (a
     * loop's next-iteration entry does not suppress it, so the {@code \X+}
     * give-back states stay checked — the E7 boundary check requires it
     * beside the accept mark to pin itself to the atom's exit).
     */
    final int[] cutRejectMarks;
    /** Whether any state carries bit 18: the E9 per-entry silencing
     *  tables are allocated iff it does. */
    final boolean anyCutRejectInternal;
    /**
     * Size of the register universe at the end of determinization (the
     * global nextReg counter); the register optimization's initial count.
     */
    final int registerCount;
    /**
     * The possessive-exit completion gates (see TdfaCompiler's
     * buildExitGates): [state] → the seed node of the state's completion
     * lookahead, or -1. Null when the compile built no gates.
     */
    final int[] gateSeeds;
    /**
     * The gate lookahead nodes' transition rows: {@code (lo, hi, next)}
     * triples in codepoint space ({@code next == -1} = the body died).
     * Parallel to {@link #gateRowOff}/{@link #gateRowCount}/{@link
     * #gateDone}.
     */
    final int[] gateRows;
    /** Per gate node: its row offset into {@link #gateRows}. */
    final int[] gateRowOff;
    /** Per gate node: its row count (0 = terminal). */
    final int[] gateRowCount;
    /** Per gate node: 1 = the pending iteration COMPLETES here (the
     *  gated accept is suppressed — java's possessive kill). */
    final byte[] gateDone;
    /**
     * The partial-whole side table completed: every cut context's uncut
     * transitions were recorded (bounded exploration never exhausted),
     * so whole-input walks on THIS artifact are exact and the facade
     * must not determinize the cut-free second build. False when the
     * side was disabled/abandoned or never fired.
     */
    final boolean wholeSideComplete;

    DeterminizedDfa(int stateCount, List<DfaStateBuilder> builders, BitSet accept, int[] entryMask, int[] acceptMask,
        int[] stopOnAcceptMask, int posFlagCells, boolean pikeCutMatters, int[] cutRejectMarks,
        boolean anyCutRejectInternal, int registerCount, boolean wholeSideComplete, int[] gateSeeds, int[] gateRows,
        int[] gateRowOff, int[] gateRowCount, byte[] gateDone) {
        this.stateCount = stateCount;
        this.builders = builders;
        this.accept = accept;
        this.entryMask = entryMask;
        this.acceptMask = acceptMask;
        this.stopOnAcceptMask = stopOnAcceptMask;
        this.posFlagCells = posFlagCells;
        this.pikeCutMatters = pikeCutMatters;
        this.cutRejectMarks = cutRejectMarks;
        this.anyCutRejectInternal = anyCutRejectInternal;
        this.registerCount = registerCount;
        this.wholeSideComplete = wholeSideComplete;
        this.gateSeeds = gateSeeds;
        this.gateRows = gateRows;
        this.gateRowOff = gateRowOff;
        this.gateRowCount = gateRowCount;
        this.gateDone = gateDone;
    }
}
