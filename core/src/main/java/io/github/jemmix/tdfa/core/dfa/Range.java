package io.github.jemmix.tdfa.core.dfa;

/**
 * One transition range in a builder state; ops rewritten in place by CFG optimization.
 */
public final class Range {
    public final int lo, hi, target;
    public final int requiredMask;
    public int[] ops; // non-final: rewritten in place by CFG optimization (BT22 §6.3)
    /**
     * E9 (docs/fuzz-jur-2026-11-25.md): every config that steps onto this
     * entry sits INSIDE a {@code \X} cluster past its entry (the atom's
     * mid-cluster position). Java's {@code \X} is one node whose scan is
     * capped at the region end, so this entry never reads past it — the
     * flag probes skip it. Entries an entry-zone or non-{@code \X} config
     * steps onto (the atom's first symbol — java's {@code i < to} check —
     * or the pattern's continuation — its own node rules) stay live.
     * Entries differ only in this flag do not coalesce.
     */
    /** Bit 0: E9's per-entry silencing (see Tdfa.rangeSil). Bit 1: the
     *  kernel-split boundary check — the entry's source configs include a
     *  \X atom's exit path; the walk validates the step's SOURCE position
     *  as a cluster boundary (java's atom never exits mid-cluster). */
    public final byte flags;

    public Range(int lo, int hi, int target, int[] ops, int requiredMask) {
        this(lo, hi, target, ops, requiredMask, (byte) 0);
    }

    public Range(int lo, int hi, int target, int[] ops, int requiredMask, byte flags) {
        this.lo = lo;
        this.hi = hi;
        this.target = target;
        this.ops = ops;
        this.requiredMask = requiredMask;
        this.flags = flags;
    }
}
