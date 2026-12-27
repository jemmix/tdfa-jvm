package io.github.jemmix.tdfa.core.determinize;

import java.util.Arrays;

import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_APPEND_POS;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_COPY;
import static io.github.jemmix.tdfa.core.dfa.Tdfa.OP_END;

/**
 * Flat-array form of the DFA: the builders' range/ops lists frozen
 * into int[] tables. Minimization may replace the per-state arrays
 * with renumbered copies (fields are mutable for that rewrite); the
 * shared ops stream is never rewritten — remapping only touches range
 * targets and per-state offsets.
 */
final class FlatDfa {
    int stateCount;
    /**
     * [state] → packed (rangeCount << 1) | acceptBit.
     */
    int[] meta;
    /**
     * [state] → range base index into ranges.
     */
    int[] base;
    /**
     * [state] → final-ops offset into ops (0 = the shared empty block).
     */
    int[] finalOpsOff;
    /**
     * 5 ints per entry: lo, hi, target, opsOff, requiredMask.
     */
    int[] ranges;
    /**
     * E9: per-entry silencing flags, parallel to {@link #ranges} (one
     * byte per 5-int entry): bit 0 set = the atom's own transition
     * (every stepping config mid-cluster for a {@code \X}) — the flag
     * probes skip it (java's capped scan). Null when no {@code \X}.
     */
    byte[] rangeSil;
    /**
     * The possessive-exit completion gate's node tables, copied
     * verbatim from the determinized value (they are state-INDEPENDENT
     * — the minimizer never touches them; the per-state seeds ride
     * meta, which it does remap). Null when the compile built no
     * gates.
     */
    int[] gateRows;
    int[] gateRowOff;
    int[] gateRowCount;
    byte[] gateDone;
    /**
     * Partial-whole side table (null when the compile never fired the
     * pike cut on any state or the side was abandoned): 5 ints per
     * entry like {@link #ranges}, holding the UNCUT whole-walk
     * relation of the states in {@link #wholeBase} (cut contexts'
     * uncut targets; uncut contexts mirror {@link #ranges}).
     */
    int[] wholeRanges;
    /**
     * E9: per-entry silencing flags, parallel to {@link #wholeRanges}.
     * Null when no {@code \X} or no side table.
     */
    byte[] wholeRangeSil;
    /**
     * [state] → base index into wholeRanges, or -1 (the whole walk
     * then dispatches on {@link #ranges}, which is the exact uncut
     * relation of that state).
     */
    int[] wholeBase;
    /**
     * [state] → entry count in wholeRanges (0 when base < 0).
     */
    int[] wholeCount;
    /**
     * True iff the side table completed (never abandoned); see
     * {@link DeterminizedDfa#wholeSideComplete}.
     */
    boolean wholeSideComplete;
    /**
     * Per-entry hi-prefix of {@link #wholeRanges} (assigned by
     * {@code TdfaMaterializer.buildHiPrefix}); null when no side table.
     */
    int[] wholeHiPrefix;
    /**
     * Op stream, 3 ints per op + OP_END terminator; ops[0] = OP_END is
     * the shared "no ops" sentinel.
     */
    final int[] ops;
    int[] entryMask;
    int[] acceptMask;
    /**
     * [state * posFlagCells + posFlags] stop decisions; null in POSIX.
     */
    int[] stopOnAcceptMask;
    /**
     * [state * posFlagCells + posFlags] → final-ops offset or -1; null
     * unless some state has position-aware φ variants.
     */
    int[] finalOpsByMask;
    /**
     * [state * posFlagCells + posFlags] → the accept winner's gate
     * mask (E3/E9: acceptGate's per-cell answer — -1 no accept, 0
     * ungated, else the required gates). Allocated iff
     * {@link #finalOpsByMask} is: a state whose accept configs MIX a
     * gated and an ungated variant has no state-level mask, and the
     * intersection (0) read as "ungated" loses the gated winner's
     * held-gate end flags. Uniform states keep exact state-level
     * answers (their one winner's mask IS the intersection).
     */
    int[] finalGateByMask;
    /**
     * Cells per state in the posFlags-indexed tables (see
     * {@link DeterminizedDfa#posFlagCells}); frozen from the
     * determinized value, read by the flat-table build, the
     * minimizer rewrite and the artifact assembly.
     */
    final int posFlagCells;
    final boolean pikeCutMatters;
    int globalMaxReg;
    int finalRegBase;

    FlatDfa(int stateCount, int totalRanges, int totalWholeRanges, int totalOpsSlots, DeterminizedDfa det, int tagCount,
        int finalRegBase) {
        boolean anyCutReject = det.anyCutRejectInternal;
        this.stateCount = stateCount;
        this.meta = new int[stateCount];
        this.base = new int[stateCount];
        this.finalOpsOff = new int[stateCount];
        this.ranges = new int[totalRanges * 5];
        this.wholeRanges = totalWholeRanges > 0 ? new int[totalWholeRanges * 5] : null;
        // E9: per-entry silencing flags, parallel to ranges/wholeRanges —
        // allocated only when the pattern has a \X (null otherwise; the
        // flag is then trivially false everywhere).
        this.rangeSil = anyCutReject ? new byte[totalRanges] : null;
        this.wholeRangeSil = anyCutReject && totalWholeRanges > 0 ? new byte[totalWholeRanges] : null;
        this.wholeBase = new int[stateCount];
        this.wholeCount = new int[stateCount];
        Arrays.fill(this.wholeBase, -1);
        this.wholeSideComplete = det.wholeSideComplete;
        this.ops = new int[totalOpsSlots];
        this.ops[0] = OP_END; // opsOff=0 means "empty block"
        this.entryMask = det.entryMask;
        this.acceptMask = det.acceptMask;
        this.stopOnAcceptMask = det.stopOnAcceptMask;
        this.posFlagCells = det.posFlagCells;
        this.pikeCutMatters = det.pikeCutMatters;
        this.gateRows = det.gateRows;
        this.gateRowOff = det.gateRowOff;
        this.gateRowCount = det.gateRowCount;
        this.gateDone = det.gateDone;
        this.globalMaxReg = 2 * tagCount; // at least the working + final register blocks
        this.finalRegBase = finalRegBase;
    }

    /**
     * Append one flat op block at {@code head}: the triples, then the
     * OP_END terminator; tracks the highest register the block names.
     * Returns the head past the terminator.
     */
    int appendOps(int[] block, int head) {
        for (int j = 0; j < block.length; j += 3) {
            ops[head] = block[j];
            ops[head + 1] = block[j + 1];
            ops[head + 2] = block[j + 2];
            globalMaxReg = Math.max(globalMaxReg, block[j + 1] + 1);
            if (block[j] == OP_COPY || block[j] == OP_APPEND_POS) {
                globalMaxReg = Math.max(globalMaxReg, block[j + 2] + 1);
            }
            head += 3;
        }
        ops[head++] = OP_END;
        return head;
    }
}
