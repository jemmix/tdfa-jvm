package io.github.jemmix.tdfa.core.determinize;

import io.github.jemmix.tdfa.core.tnfa.Tnfa;

/**
 * The source order of an artifact's position-predicate gates, for the
 * end-flag probe ({@code TdfaRunner}): {@code java.util.regex} runs the
 * zero-width nodes of one branch IN SEQUENCE and the branch dies at the
 * first that fails, so a gate that holds before a later one fails leaves
 * its flags on the failed match ({@code $\A9} on {@code "9\n"} under
 * {@code find()}: {@code $} holds one before the end and sets both flags,
 * then {@code \A} fails). A determinized edge carries its gates as a
 * bit-set with no order; this recovers one.
 *
 * <p>Every assertion is one ε-edge with a single-bit mask, and an edge's
 * required mask is the union of the masks on an ε-path to its consuming
 * node. For each gate bit, the gate bits reachable from its edge's tail
 * over ε-edges alone are the gates that follow it on some path; the order
 * is any topological order of those "before" pairs (ties — gates of
 * different alternatives, which never share a mask — by bit value).
 *
 * <p>Two paths through the same gates in opposite directions
 * ({@code (?:$\A|\A$)9}) leave a cycle: both alternatives reach the same
 * consuming node with the same mask, and java's flags there are the UNION
 * over both — at a position where {@code $} holds and {@code \A} fails,
 * this pattern leaves both flags and its mirror {@code (?:\A$|$\A)9}
 * leaves them too. No single order expresses that, so the bits on a
 * cycle are reported apart ({@link Result#cyclic}): the probe credits a
 * cycle's gates unconditionally, each being the first of one alternative.
 *
 * <p>Nothing to order ({@link #of} returns null) when the artifact
 * carries fewer than two gate bits.
 */
final class GateOrder {

    private GateOrder() {
    }

    /** The recovered order: {@code order} lists the gate bits earliest
     *  first, {@code cyclic} is the bit-set of the gates lying on an
     *  ε-cycle with another gate. */
    static final class Result {
        final int[] order;
        final int cyclic;

        Result(int[] order, int cyclic) {
            this.order = order;
            this.cyclic = cyclic;
        }
    }

    /** The gate order of {@code nfa}; null when there is nothing to
     *  order. */
    static Result of(Tnfa nfa) {
        int edgeCount = nfa.epsEmptyMask.length;
        int seen = 0;
        for (int e = 0; e < edgeCount; e++) {
            seen |= nfa.epsEmptyMask[e];
        }
        if (Integer.bitCount(seen) < 2) {
            return null;
        }
        // succ[s]: the gate bits on the ε-edges reachable from s over ε
        // only — a worklist fixpoint; each pass pushes every bit at least
        // one edge up, so it converges in at most (longest ε-chain) passes.
        int[] succ = new int[nfa.stateCount];
        for (boolean changed = true; changed;) {
            changed = false;
            for (int e = 0; e < edgeCount; e++) {
                int from = nfa.epsFrom[e];
                int gain = (nfa.epsEmptyMask[e] | succ[nfa.epsTo[e]]) & ~succ[from];
                if (gain != 0) {
                    succ[from] |= gain;
                    changed = true;
                }
            }
        }
        // after[i]: the gate bits that follow bit (1 << i) on some ε-path.
        int[] after = new int[Integer.SIZE];
        for (int e = 0; e < edgeCount; e++) {
            int bit = nfa.epsEmptyMask[e];
            if (bit != 0) {
                int i = Integer.numberOfTrailingZeros(bit);
                after[i] |= succ[nfa.epsTo[e]] & ~bit;
            }
        }
        // A bit that reaches itself over `after`, transitively, lies on
        // a cycle.
        int cyclic = 0;
        for (int candidates = seen; candidates != 0;) {
            int b = Integer.lowestOneBit(candidates);
            candidates ^= b;
            int r = after[Integer.numberOfTrailingZeros(b)];
            for (int todo = r; todo != 0;) {
                int a = Integer.lowestOneBit(todo);
                todo ^= a;
                int gain = after[Integer.numberOfTrailingZeros(a)] & ~r;
                r |= gain;
                todo |= gain;
            }
            if ((r & b) != 0) {
                cyclic |= b;
            }
        }
        int[] order = new int[Integer.bitCount(seen)];
        int placed = 0;
        int pending = seen;
        while (pending != 0) {
            // Placeable: no pending gate precedes it; the lowest bit goes
            // first. A cycle leaves none placeable — its lowest bit is
            // taken then (the probe reads a cyclic mask unordered anyway).
            int pick = 0;
            for (int candidates = pending; candidates != 0;) {
                int b = Integer.lowestOneBit(candidates);
                candidates ^= b;
                if (!preceded(pending, b, after)) {
                    pick = b;
                    break;
                }
            }
            if (pick == 0) {
                pick = Integer.lowestOneBit(pending);
            }
            order[placed++] = pick;
            pending ^= pick;
        }
        return new Result(order, cyclic);
    }

    /** Whether any gate in {@code pending} other than {@code b} precedes
     *  {@code b} on some ε-path. */
    private static boolean preceded(int pending, int b, int[] after) {
        int rest = pending & ~b;
        while (rest != 0) {
            int a = Integer.lowestOneBit(rest);
            rest ^= a;
            if ((after[Integer.numberOfTrailingZeros(a)] & b) != 0) {
                return true;
            }
        }
        return false;
    }
}
