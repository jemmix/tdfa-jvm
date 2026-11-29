package io.github.jemmix.tdfa.fuzz;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The soak's jur-lane skip classifier
 * ({@link DifferentialFuzzer.Results#jurLaneDomain}) on an oracle that
 * threw, and on a tier split:
 * <ul>
 *   <li>tier equality comes before every skip — a split is never skipped,
 *       whatever the oracle did (an {@code oracle-threw} skip used to
 *       return before the tiers were compared at all);</li>
 *   <li>of the oracle's exceptions only the backtracker's
 *       {@code StackOverflowError} is an oracle limit. Any other class is a
 *       JDK bug: a finding under the patched default oracle, and under a
 *       stock JDK only JDK-8396961's
 *       {@code StringIndexOutOfBoundsException} skips — the 120
 *       {@code oracle-threw} records of the 2026-11-25 slice were that
 *       exception, never a stack overflow;</li>
 *   <li>what is not skipped is named for what it is:
 *       {@code ORACLE_EXCEPTION} with the class, or {@code TIER_MISMATCH}
 *       when the tiers split.</li>
 * </ul>
 */
class JurLaneDomainTest {

    private static final String OK = "F=true 0..1 M=false L=true 0..1 R=true 0..1";
    private static final String SOE = "<exception:StackOverflowError>";
    private static final String SIOOBE = "<exception:StringIndexOutOfBoundsException>";
    private static final String ISE = "<exception:IllegalStateException>";
    private static final String STOCK_SIOOBE = "oracle-threw (stock JDK: StringIndexOutOfBoundsException)";

    // the restart-tag-leak signature (RestartLeakPredicateTest): a group span
    // from a failed restart attempt, strictly outside the accepted match
    private static final String LEAK_ORACLE =
        "F=true 2..3 (0..0 2..3) I=[2..3 (0..0 2..3)6..7 (- 6..7)] M=false L=false R=true 6..7 (- 6..7)";
    private static final String LEAK_VM =
        "F=true 2..3 (- 2..3) I=[2..3 (- 2..3)6..7 (- 6..7)] M=false L=false R=true 6..7 (- 6..7)";

    private static DifferentialFuzzer.Outcome jur(String oracle, String asm, String vm) {
        DifferentialFuzzer.Outcome o =
            new DifferentialFuzzer.Outcome(new DifferentialFuzzer.Case("a", "a", 0, DifferentialFuzzer.Lane.JUR));
        o.oracle = oracle;
        o.asm = asm;
        o.vm = vm;
        return o;
    }

    @Test
    void stackOverflowIsTheOneOracleLimit() {
        assertThat(DifferentialFuzzer.Results.oracleExceptionDomain(SOE, true)).isEqualTo("oracle-threw");
        assertThat(DifferentialFuzzer.Results.oracleExceptionDomain(SOE, false)).isEqualTo("oracle-threw");
    }

    @Test
    void anyOtherExceptionIsAJdkBug() {
        // the patched default oracle: nothing but the stack overflow skips
        assertThat(DifferentialFuzzer.Results.oracleExceptionDomain(SIOOBE, false)).isNull();
        assertThat(DifferentialFuzzer.Results.oracleExceptionDomain(ISE, false)).isNull();
        // a stock JDK: the one known exception skips, and is named
        assertThat(DifferentialFuzzer.Results.oracleExceptionDomain(SIOOBE, true)).isEqualTo(STOCK_SIOOBE);
        assertThat(DifferentialFuzzer.Results.oracleExceptionDomain(ISE, true)).isNull();
    }

    @Test
    void anOracleLimitSkipsOnlyWhenTheTiersAgree() {
        assertThat(DifferentialFuzzer.Results.jurLaneDomain(jur(SOE, OK, OK))).isEqualTo("oracle-threw");
        // the split is the finding, even under the oracle's own limit
        DifferentialFuzzer.Outcome split = jur(SOE, OK, OK.replace("L=true", "L=false"));
        assertThat(DifferentialFuzzer.Results.jurLaneDomain(split)).isNull();
        assertThat(DifferentialFuzzer.Results.kindOf(split))
            .isEqualTo("TIER_MISMATCH (oracle threw StackOverflowError)");
    }

    @Test
    void aJdkBugOfTheOracleIsNamedWithItsClass() {
        DifferentialFuzzer.Outcome o = jur(ISE, OK, OK);
        assertThat(DifferentialFuzzer.Results.jurLaneDomain(o)).isNull();
        assertThat(DifferentialFuzzer.Results.kindOf(o)).isEqualTo("ORACLE_EXCEPTION (IllegalStateException)");
    }

    @Test
    void theStockJdkExceptionSkipsOnTheSuiteJvm() {
        // this suite runs the stock JDK (JurOracleLeakProbeTest's contract)
        assertThat(DifferentialFuzzer.JUR_LEAKS).isTrue();
        assertThat(DifferentialFuzzer.Results.jurLaneDomain(jur(SIOOBE, OK, OK))).isEqualTo(STOCK_SIOOBE);
    }

    @Test
    void aLeakShapeIsSkippedOnlyWhenTheTiersAgree() {
        // the leak predicate trips on the stock suite JVM ...
        assertThat(CampaignFuzzer.leakedRestartSpan(LEAK_ORACLE, LEAK_VM)).isTrue();
        assertThat(DifferentialFuzzer.Results.jurLaneDomain(jur(LEAK_ORACLE, LEAK_VM, LEAK_VM)))
            .isEqualTo("restart-tag-leak");
        // ... but with the tiers split it is the engine's finding, not a skip
        DifferentialFuzzer.Outcome split = jur(LEAK_ORACLE, LEAK_VM, LEAK_VM.replace("L=false", "L=true"));
        assertThat(DifferentialFuzzer.Results.jurLaneDomain(split)).isNull();
        assertThat(DifferentialFuzzer.Results.kindOf(split)).startsWith("RESULT_MISMATCH");
    }
}
