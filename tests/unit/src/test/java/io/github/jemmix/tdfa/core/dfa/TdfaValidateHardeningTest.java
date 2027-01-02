package io.github.jemmix.tdfa.core.dfa;

import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Artifact-check hardening (TdfaArtifactVerifier — the structural checks
 * that used to ride the Tdfa constructor, now test-only): the four
 * review-named gaps — per-state array lengths unchecked, target ≤ -2
 * passing, missing OP_END terminator crashing with a bare AIOOBE inside
 * the checks, and a short entryHiPrefix — must surface as precise
 * IllegalStateExceptions, not as corruption downstream. Every case runs
 * the checks first, then (when they pass) builds the artifact for real.
 */
class TdfaValidateHardeningTest {

    /** Minimal well-formed single-state artifact (tagless, no ranges, no ops). */
    private static Object[] validArrays() {
        return new Object[]{1, // stateCount
            new int[]{0}, // stateMeta: no ranges, not accepting
            new int[]{0}, // stateBase
            new int[]{0}, // stateFinalOpsOff
            null, // stateFinalOpsByMask
            new int[0], // ranges
            new int[0], // ops
            new int[0], // entryHiPrefix
            new int[]{0}, // stateEntryMask
            new int[]{0}, // stateAcceptMask
        };
    }

    private static Tdfa build(Object[] a) {
        return build(a, null);
    }

    /** The artifact checks over the hand-built arrays, in the constructor's
     *  order (the same arguments {@link #build} passes on). */
    private static void verify(Object[] a, int[] gateOrder, int cyclicGates) {
        TdfaArtifactVerifier.validate(0, (Integer) a[0], (int[]) a[1], (int[]) a[2], (int[]) a[3], (int[]) a[4],
            (int[]) a[5], (int[]) a[7], (int[]) a[6], (int[]) a[8], (int[]) a[9], 0, 0, 0, false, 64);
        TdfaArtifactVerifier.validateGateOrder(gateOrder, cyclicGates, 64);
    }

    private static Tdfa buildWithCyclic(int[] gateOrder, int cyclicGates) {
        // The fullest constructor, constants spelled (see build).
        verify(validArrays(), gateOrder, cyclicGates);
        return new Tdfa(0, 0, null, 0, 0, 0, 1, new int[]{0}, new int[]{0}, new int[]{0}, null, null, new int[0],
            new int[0], new int[0], new int[]{0}, new int[]{0}, false, null, null, false, false, null, null, null, null,
            false, null, null, null, null, false, false, Semantics.of(), 64, false, false, gateOrder, cyclicGates, null,
            null, null, null, null, null);
    }

    private static Tdfa build(Object[] a, int[] gateOrder) {
        verify(a, gateOrder, 0);
        // The fullest constructor, constants spelled: no side table, no
        // multi-valued tags, the java.util.regex-parity lane (semantics is
        // inert to the validation under test), the 64-cell flag table.
        return new Tdfa(0, 0, null, 0, 0, 0, (Integer) a[0], (int[]) a[1], (int[]) a[2], (int[]) a[3], (int[]) a[4],
            null, (int[]) a[5], (int[]) a[6], (int[]) a[7], (int[]) a[8], (int[]) a[9], false, null, null, false, false,
            null, null, null, null, false, null, null, null, null, false, false, Semantics.of(), 64, false, false,
            gateOrder, 0, null, null, null, null, null, null);
    }

    private static Tdfa buildValid() {
        return build(validArrays());
    }

    @Test
    void minimalArtifactPasses() {
        Tdfa t = buildValid();
        assertThat(t.stateCount()).isEqualTo(1);
        assertThat(t.gateOrder).isNull();
    }

    // ---- gate order (the end-flag probe's source order of the gates) ----

    @Test
    void gateOrderOfDistinctKnownBitsPasses() {
        int[] order = {Tnfa.ABS_END, Tnfa.ABS_BEGIN}; // e.g. \z\A9: \z before \A
        assertThat(build(validArrays(), order).gateOrder).isSameAs(order);
        int[] empty = {};
        assertThat(build(validArrays(), empty).gateOrder).isEmpty();
    }

    @Test
    void gateOrderWithAMultiBitEntryRejected() {
        assertThatThrownBy(() -> build(validArrays(), new int[]{Tnfa.ABS_BEGIN | Tnfa.ABS_END}))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("not a single gate bit");
        assertThatThrownBy(() -> build(validArrays(), new int[]{0})).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not a single gate bit");
    }

    @Test
    void gateOrderWithAnUnknownBitRejected() {
        // FINAL_END (bit 64) exists on 128-cell artifacts only; this one has 64 cells.
        assertThatThrownBy(() -> build(validArrays(), new int[]{Tnfa.ABS_BEGIN, Tnfa.FINAL_END}))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("not an assertion-mask bit");
    }

    @Test
    void cyclicGatesOutsideTheOrderRejected() {
        int[] order = {Tnfa.ABS_END, Tnfa.ABS_BEGIN};
        assertThat(build(validArrays(), order).cyclicGates).isZero();
        assertThatThrownBy(() -> buildWithCyclic(order, Tnfa.WORD_BOUNDARY)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("outside the gate order");
        assertThatThrownBy(() -> buildWithCyclic(null, Tnfa.ABS_BEGIN)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("without a gate order");
    }

    @Test
    void gateOrderRepeatingABitRejected() {
        assertThatThrownBy(() -> build(validArrays(), new int[]{Tnfa.ABS_END, Tnfa.ABS_BEGIN, Tnfa.ABS_END}))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("repeats gate bit");
    }

    @Test
    void shortStateMetaRejected() {
        Object[] a = validArrays();
        a[1] = new int[2];
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("stateMeta length 2");
    }

    @Test
    void shortStateBaseRejected() {
        Object[] a = validArrays();
        a[2] = new int[0];
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("stateBase length 0");
    }

    @Test
    void shortFinalOpsOffRejected() {
        Object[] a = validArrays();
        a[3] = new int[0];
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("stateFinalOpsOff length 0");
    }

    @Test
    void shortEntryMaskRejected() {
        Object[] a = validArrays();
        a[8] = new int[0];
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("stateEntryMask length 0");
    }

    @Test
    void shortHiPrefixRejected() {
        Object[] a = validArrays();
        a[5] = new int[5]; // one range entry
        a[7] = new int[0]; // but empty prefix table
        a[1] = new int[]{1 << 1};
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("entryHiPrefix length 0");
    }

    @Test
    void deadMarkerBelowMinusOneRejected() {
        Object[] a = validArrays();
        a[5] = new int[]{0, 0, -2, 0, 0}; // target = -2 (only -1 is the dead marker)
        a[7] = new int[1];
        a[1] = new int[]{1 << 1};
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("target -2 < -1");
    }

    @Test
    void unterminatedTransitionOpsRejected() {
        Object[] a = validArrays();
        a[5] = new int[]{0, 0, 0, 1, 0}; // one entry, opsOff = 1
        a[6] = new int[]{0, 3, 0, 0, 3, 0, 0}; // slot 0 = empty block; block at 1 runs off the stride grid
        a[7] = new int[1];
        a[1] = new int[]{1 << 1};
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not OP_END-terminated");
    }

    @Test
    void unterminatedFinalOpsRejected() {
        Object[] a = validArrays();
        a[3] = new int[]{1}; // final-ops offset 1
        a[6] = new int[]{0, 3, 0, 0, 3, 0, 0};
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("not OP_END-terminated");
    }

    @Test
    void terminatedBlockAtArrayTailAccepted() {
        Object[] a = validArrays();
        a[5] = new int[]{0, 0, 0, 1, 0};
        a[6] = new int[]{0, 1, 2, 0, 0, Tdfa.OP_END}; // SET_POS triple + terminator as last int
        a[7] = new int[1];
        a[1] = new int[]{1 << 1};
        Tdfa t = build(a);
        assertThat(t.rangeCount(t.stateMeta()[0])).isEqualTo(1);
    }

    @Test
    void unknownOpCodeRejected() {
        Object[] a = validArrays();
        a[5] = new int[]{0, 0, 0, 1, 0};
        a[6] = new int[]{0, 7, 2, 0, 0, Tdfa.OP_END}; // op code 7 does not exist
        a[7] = new int[1];
        a[1] = new int[]{1 << 1};
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unknown register op code 7");
    }

    @Test
    void appendOpRequiresMultiValuedArtifact() {
        Object[] a = validArrays();
        a[5] = new int[]{0, 0, 0, 1, 0};
        a[6] = new int[]{0, Tdfa.OP_APPEND_POS, 2, 0, 0, Tdfa.OP_END};
        a[7] = new int[1];
        a[1] = new int[]{1 << 1};
        // single-valued artifact: an append op has no runtime tree
        assertThatThrownBy(() -> build(a)).isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unknown register op code 4");
    }
}
