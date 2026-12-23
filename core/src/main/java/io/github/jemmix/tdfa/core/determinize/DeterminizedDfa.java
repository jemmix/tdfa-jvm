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
     * E7: accepting states marked cut-reject — their accept configs carry a
     * cutReject fork's EXIT bit (the {@code \X} cluster's exits). The
     * materializer sets stateMeta bit 17 on these; the runner's region walk
     * rejects such accepts at a region-end cut when the cluster continues
     * into the cut code point (java's XGrapheme fail-whole).
     */
    final BitSet cutRejectAccept;
    /**
     * E9: states with CONSUMED configs of a cutReject fork (a {@code \X}
     * cluster's BODY bits outside the fork's entry zone) — the atom's
     * post-entry states. The materializer sets stateMeta bit 18; the flag
     * probes silence their end reads (java's {@code \X} is one node whose
     * scan is capped at the region end — it does not probe past it the way
     * a real loop like {@code a*} does; see the runner's readsPastEnd).
     */
    final BitSet cutRejectInternal;
    /**
     * E7: states with CONSUMED cut-fork code points — WITHOUT bit 18's
     * entry exemption (a loop's next-iteration entry does not suppress
     * it, so the {@code \X+} give-back states stay checked). The
     * materializer sets stateMeta bit 19; the E7 boundary check requires
     * it beside the accept mark (bit 17) to pin itself to the atom's
     * exit — bit 17 alone also fires on downstream accepts (the fork's
     * exit bit rides the continuation), whose positions are the
     * pattern's END, not the atom's exit.
     */
    final BitSet cutRejectConsumed;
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
        int[] stopOnAcceptMask, int posFlagCells, boolean pikeCutMatters, BitSet cutRejectAccept,
        BitSet cutRejectInternal, BitSet cutRejectConsumed, int registerCount, boolean wholeSideComplete,
        int[] gateSeeds, int[] gateRows, int[] gateRowOff, int[] gateRowCount, byte[] gateDone) {
        this.stateCount = stateCount;
        this.builders = builders;
        this.accept = accept;
        this.entryMask = entryMask;
        this.acceptMask = acceptMask;
        this.stopOnAcceptMask = stopOnAcceptMask;
        this.posFlagCells = posFlagCells;
        this.pikeCutMatters = pikeCutMatters;
        this.cutRejectAccept = cutRejectAccept;
        this.cutRejectInternal = cutRejectInternal;
        this.cutRejectConsumed = cutRejectConsumed;
        this.registerCount = registerCount;
        this.wholeSideComplete = wholeSideComplete;
        this.gateSeeds = gateSeeds;
        this.gateRows = gateRows;
        this.gateRowOff = gateRowOff;
        this.gateRowCount = gateRowCount;
        this.gateDone = gateDone;
    }
}
