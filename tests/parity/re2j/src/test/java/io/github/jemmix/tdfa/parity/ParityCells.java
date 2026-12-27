package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.provider.Arguments;

import java.util.Arrays;
import java.util.stream.Stream;

/**
 * The table-driven shape of the corpus-style parity suites: one
 * {@code CELLS} table per suite, {@code {name, pattern, input, re2j lane,
 * jur lane}}, and two lane tests over it. Each lane column names the
 * assertion the cell runs on that lane, or {@code "-"} when the cell is
 * pinned on the other lane only:
 * <ul>
 * <li>{@code find} — one {@code find()} with every group span</li>
 * <li>{@code all} — the find-all list</li>
 * <li>{@code posix} — leftmost-longest {@code find()} (re2j lane only)</li>
 * <li>{@code ok} / {@code reject} — the oracle and the facade both compile /
 * both reject</li>
 * <li>{@code divReject} / {@code divAccept} — the pinned jur divergences:
 * the JDK compiles where the facade rejects, and vice versa</li>
 * </ul>
 * A suite-local kind (one with a suite-local helper behind it) is answered
 * by the suite's own lane test before it delegates here.
 */
final class ParityCells {

    private ParityCells() {
    }

    /** The lane's cells, each over both engine factories:
     *  {@code Arguments(name, pattern, input, kind, factory)}. */
    static Stream<Arguments> grid(String[][] cells, boolean jur) {
        return Arrays.stream(cells).filter(c -> kind(c, jur) != null)
            .flatMap(c -> Re2jOracle.engineFactories().map(f -> Arguments.of(c[0], c[1], c[2], kind(c, jur), f)));
    }

    /** No jur column = both lanes alike; the POSIX reading has no JDK twin. */
    private static String kind(String[] c, boolean jur) {
        String k = !jur ? c[3] : c.length > 4 ? c[4] : "posix".equals(c[3]) ? null : c[3];
        return "-".equals(k) ? null : k;
    }

    static void check(boolean jur, String kind, String pattern, String input, RegexEngineFactory factory) {
        switch (kind) {
            case "find" :
                if (jur) {
                    JurOracle.assertSameFind(pattern, input, factory);
                } else {
                    Re2jOracle.assertSameFind(pattern, input, factory);
                }
                break;
            case "all" :
                if (jur) {
                    JurOracle.assertSameAllMatches(pattern, input, factory);
                } else {
                    Re2jOracle.assertSameAllMatches(pattern, input, factory);
                }
                break;
            case "posix" :
                Re2jOracle.assertSameFindPosix(pattern, input, factory);
                break;
            case "ok" :
                if (jur) {
                    JurOracle.assertSameCompileSuccess(pattern, factory);
                } else {
                    Re2jOracle.assertSameCompileSuccess(pattern, factory);
                }
                break;
            case "reject" :
                if (jur) {
                    JurOracle.assertSameCompileReject(pattern, factory);
                } else {
                    Re2jOracle.assertSameCompileReject(pattern, factory);
                }
                break;
            case "divReject" :
                JurOracle.assertDivergentReject(pattern, factory);
                break;
            case "divAccept" :
                JurOracle.assertDivergentAccept(pattern, factory);
                break;
            default :
                throw new IllegalArgumentException("unknown cell kind " + kind);
        }
    }
}
