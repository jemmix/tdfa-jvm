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
    public final boolean silenced;

    public Range(int lo, int hi, int target, int[] ops, int requiredMask) {
        this(lo, hi, target, ops, requiredMask, false);
    }

    public Range(int lo, int hi, int target, int[] ops, int requiredMask, boolean silenced) {
        this.lo = lo;
        this.hi = hi;
        this.target = target;
        this.ops = ops;
        this.requiredMask = requiredMask;
        this.silenced = silenced;
    }
}
