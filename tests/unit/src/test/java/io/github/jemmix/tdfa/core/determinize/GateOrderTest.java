package io.github.jemmix.tdfa.core.determinize;

import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.report.CompileObserver;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;
import io.github.jemmix.tdfa.core.unicode.UnicodeProviders;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The source order of an artifact's gates ({@link GateOrder}): java's
 * backtracker runs a branch's zero-width nodes in sequence, and the
 * end-flag probe needs the sequence — {@code $\A9} one before the end
 * leaves both flags where {@code \A$9} leaves none, the two artifacts
 * carrying the same gate bit-set.
 */
class GateOrderTest {

    private static Tnfa nfa(String pattern) {
        WorkMeter ledger = new WorkMeter(Budgets.compileComputeTicks());
        return Tnfa.compile(pattern, false, false, false, Semantics.of(), UnicodeProviders.get(), CompileObserver.NONE,
            ledger);
    }

    private static GateOrder.Result order(String pattern) {
        return GateOrder.of(nfa(pattern));
    }

    @Test
    void sequentialGatesKeepTheirSourceOrder() {
        assertThat(order("$\\A9").order).containsExactly(Tnfa.FINAL_END, Tnfa.ABS_BEGIN);
        assertThat(order("\\A$9").order).containsExactly(Tnfa.ABS_BEGIN, Tnfa.FINAL_END);
        assertThat(order("\\Z\\z\\A").order).containsExactly(Tnfa.FINAL_END, Tnfa.ABS_END, Tnfa.ABS_BEGIN);
        assertThat(order("(?m)$^9").order).containsExactly(Tnfa.END_TEXT, Tnfa.BEGIN_TEXT);
        assertThat(order("(?m)^$9").order).containsExactly(Tnfa.BEGIN_TEXT, Tnfa.END_TEXT);
        assertThat(order("\\b$9").order).containsExactly(Tnfa.WORD_BOUNDARY, Tnfa.FINAL_END);
        assertThat(order("$\\b{g}x").order).containsExactly(Tnfa.FINAL_END, Tnfa.GRAPH_BOUNDARY);
        // a non-multiline ^ is java's Begin — the same gate bit as \A
        assertThat(order("$$^\\A").order).containsExactly(Tnfa.FINAL_END, Tnfa.ABS_BEGIN);
        assertThat(order("\\z\\A").cyclic).isZero();
    }

    @Test
    void orderSurvivesAGateBetweenConsumingNodes() {
        // \b before x, $ after it: no ε-path leads from one to the other,
        // so the two stay unordered (a permutation, either way) — they
        // never share a mask.
        GateOrder.Result o = order("\\bx$");
        assertThat(o.order).hasSize(2).contains(Tnfa.WORD_BOUNDARY, Tnfa.FINAL_END);
        assertThat(o.cyclic).isZero();
    }

    @Test
    void fewerThanTwoGateBitsOrderNothing() {
        assertThat(order("abc")).isNull();
        assertThat(order("a\\b")).isNull();
        assertThat(order("\\Aabc")).isNull();
        assertThat(order("$\\Z9")).isNull(); // one lane's $ and \Z share FINAL_END
    }

    @Test
    void gatesOfDifferentAlternativesHaveNoOrderToRecover() {
        GateOrder.Result o = order("(?:\\Ax|\\bx)");
        assertThat(o.order).hasSize(2).contains(Tnfa.ABS_BEGIN, Tnfa.WORD_BOUNDARY);
        assertThat(o.cyclic).isZero();
    }

    @Test
    void gatesOnACycleAreReportedApart() {
        // Both orders exist in the ε-graph and both alternatives reach
        // the same consuming node with the same mask: java's flags are
        // the union over both, which no single order expresses.
        GateOrder.Result mirror = order("(?:$\\A|\\A$)9");
        assertThat(mirror.order).hasSize(2).contains(Tnfa.FINAL_END, Tnfa.ABS_BEGIN);
        assertThat(mirror.cyclic).isEqualTo(Tnfa.FINAL_END | Tnfa.ABS_BEGIN);
        assertThat(order("(?:\\A$|$\\A)9").cyclic).isEqualTo(Tnfa.ABS_BEGIN | Tnfa.FINAL_END);
        // A gate beside the cycle is not on it.
        GateOrder.Result beside = order("(?:\\z$\\A|\\z\\A$)9");
        assertThat(beside.cyclic).isEqualTo(Tnfa.FINAL_END | Tnfa.ABS_BEGIN);
        assertThat(beside.order).hasSize(3);
    }

    @Test
    void theArtifactCarriesTheOrder() {
        Tnfa nfa = nfa("$\\A9");
        Tdfa tdfa = Determinizer.compileWithWholeSide(nfa, false, CompileObserver.NONE,
            new WorkMeter(Budgets.compileComputeTicks()).fork(0));
        assertThat(tdfa.gateOrder()).containsExactly(Tnfa.FINAL_END, Tnfa.ABS_BEGIN);
        assertThat(tdfa.cyclicGates()).isZero();
        Tdfa single = Determinizer.compile(nfa("a\\b"), false);
        assertThat(single.gateOrder()).isNull();
        assertThat(single.cyclicGates()).isZero();
    }
}
