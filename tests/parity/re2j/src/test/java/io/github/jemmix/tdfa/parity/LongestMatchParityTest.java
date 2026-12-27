package io.github.jemmix.tdfa.parity;

import com.google.re2j.Pattern;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;
import java.util.stream.Stream;

import static io.github.jemmix.tdfa.parity.Re2jOracle.re2jFindPosix;
import static io.github.jemmix.tdfa.parity.Re2jOracle.tdfaFindPosix;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Leftmost-longest ({@code LONGEST_MATCH}) CAPTURE parity vs re2j — the
 * boundaries-only coverage in QuantifierParityTest extended to group spans,
 * where POSIX submatch disambiguation (BT19 §7 closure_gtop winner selection)
 * is the hard part: with equal-length overall matches, WHICH alternative's
 * groups get the span.
 *
 * <p>Oracle: re2j {@code Pattern.LONGEST_MATCH} (its POSIX mode is the
 * reference our API mirrors). Every case compares the full
 * {@code [start, end, g1s, g1e, ...]} array, both backends.
 *
 * <p>Plus a deterministic randomized differential sweep: small random
 * alternation/quantifier/group patterns over a 3-char alphabet, fixed seed —
 * regenerable failures.
 *
 * <p>RE2-lane-pinned by construction (WBS item 7): {@code LONGEST_MATCH}
 * has no JDK reading — the java.util.regex oracle cannot be asked a
 * leftmost-longest question, so no jur twin exists for this suite.
 */
class LongestMatchParityTest {
    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
    *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
    *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {
        // ---- curated capture-ambiguous corpus ----
        {"re2DocsSubmatch", "-|(a)", "aa", "posix", "-"}, {"re2DocsSubmatch2", "(a)(-|b)", "ab", "posix", "-"},
        {"re2DocsSubmatch3", "-|(a)(b)", "ab", "posix", "-"},
        {"alternationEqualLength", "(a|ab)(c|bcd)", "abcd", "posix", "-"},
        {"alternationEqualLength2", "(a|ab)(c|bcd)(d*)", "abcd", "posix", "-"},
        {"alternationPrefixLonger", "(ab|a)(b?)", "ab", "posix", "-"},
        {"alternationPrefixShorter", "(a|ab)(b?)", "ab", "posix", "-"},
        {"nestedAltEqual", "((a)|(ab))", "ab", "posix", "-"}, {"nestedAltEqual2", "((ab)|(a))", "ab", "posix", "-"},
        {"adjacentGroups", "(a*)(a*)", "aa", "posix", "-"}, {"adjacentGroupsPlus", "(a+)(a*)", "aaa", "posix", "-"},
        {"adjacentGroupsMixed", "(a*)(ab)", "aab", "posix", "-"}, {"loopAltGroups", "x(a|ab)*y", "xaaby", "posix", "-"},
        {"loopAltGroups2", "x(ab|a)*y", "xaaby", "posix", "-"},
        {"loopAltSingleIter", "x(a|ab)+y", "xaby", "posix", "-"},
        {"optionalParticipation", "(a)?(b)", "b", "posix", "-"},
        {"optionalParticipation2", "(a)?(b)?", "", "posix", "-"},
        {"optionalParticipation3", "(a)?(b)?", "a", "posix", "-"},
        {"altWithOptionalArm", "(ab?|a)(c?)", "abc", "posix", "-"},
        {"lazyUnderLongest", "(a+?)(a*)", "aaa", "posix", "-"},
        {"lazyUnderLongest2", "(a|ab)+?(b|c)", "abc", "posix", "-"}, {"anchoredBoth", "^(a|ab)$", "ab", "posix", "-"},
        {"wordBoundaryGroups", "\\b(a|ab)\\b", "ab", "posix", "-"},
        {"wordGroups", "(\\w+)(\\w+)", "abcd", "posix", "-"},
        {"caseInsensitiveLongest", "(?i)(a|AB)(b|bc)", "abc", "posix", "-"},
        {"unicodeLiteralAlt", "(а|аб)(б|бвд)", "абвд", "posix", "-"},
        {"threeWayEqualLength", "(a|ab|abc)(x|xy)", "abcxy", "posix", "-"},
        {"midPatternAlt", "p(a|ab)q", "pabq", "posix", "-"},
        {"midPatternAltSuffixAlt", "p(a|ab)(q|qr)", "pabqr", "posix", "-"},
        {"boundedAlt", "(a|ab){1,2}", "abab", "posix", "-"}, {"emptyAltArm", "(a|)(b)", "b", "posix", "-"},
        {"unmatchedInLongerAlt", "(x(a|ab)|(xa)b)", "xab", "posix", "-"},};

    /** Every {@link #CELLS} row pinned on the re2j lane, each on both engine factories. */
    static Stream<Arguments> re2jCells() {
        return ParityCells.grid(CELLS, false);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("re2jCells")
    void re2jLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        ParityCells.check(false, kind, pattern, input, factory);
    }

    // ---- randomized differential sweep (fixed seed) ----

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void randomizedDifferential(RegexEngineFactory factory) {
        RandomGeneratorFactory<RandomGenerator> rf = RandomGeneratorFactory.of("L64X256MixRandom");
        RandomGenerator rnd = rf.create(20260818L);
        for (int i = 0; i < 3_000; i++) {
            String pattern = randomPattern(rnd);
            String input = randomInput(rnd);
            try {
                int[] expected = re2jFindPosix(pattern, input);
                int[] actual = tdfaFindPosix(pattern, input, factory);
                assertThat(actual).as("seed-case #%d pattern=\"%s\" input=\"%s\"", i, pattern, input)
                    .isEqualTo(expected);
            } catch (RuntimeException e) {
                // both engines must agree on rejection too; anything else is a bug
                try {
                    Pattern.compile(pattern, Pattern.LONGEST_MATCH);
                } catch (RuntimeException expectedToo) {
                    continue; // both reject — fine
                }
                throw new AssertionError("case #" + i + " pattern=\"" + pattern + "\" rejected by us only: " + e, e);
            }
        }
    }

    /** Small random pattern over {a,b,c} with alternations, groups, quantifiers —
     *  INCLUDING nested quantifiers ((x*)*, the Fowler nullsubexpr family). */
    static String randomPattern(RandomGenerator rnd) {
        StringBuilder sb = new StringBuilder();
        int parts = 1 + rnd.nextInt(3);
        for (int p = 0; p < parts; p++) {
            switch (rnd.nextInt(8)) {
                case 0 -> sb.append(atom(rnd));
                case 1 -> sb.append('(').append(atom(rnd)).append('|').append(atom(rnd)).append(')');
                case 2 -> sb.append('(').append(atom(rnd)).append(')').append(quant(rnd));
                case 3 -> sb.append('(').append(atom(rnd)).append('|').append(atom(rnd)).append(')').append(quant(rnd));
                case 4 -> sb.append(atom(rnd)).append(quant(rnd));
                case 5 -> sb.append('(').append(atom(rnd)).append(quant(rnd)).append(')');
                // nested quantifiers: quantified group whose body is itself quantified —
                // nullable-body stars, the (a*?)*? submatch-disambiguation family
                case 6 -> sb.append('(').append(atom(rnd)).append(quant(rnd)).append(')').append(quant(rnd));
                case 7 -> sb.append("((").append(atom(rnd)).append(quant(rnd)).append(")|(").append(atom(rnd))
                    .append(quant(rnd)).append("))").append(quant(rnd));
            }
        }
        return sb.toString();
    }

    static String atom(RandomGenerator rnd) {
        return switch (rnd.nextInt(4)) {
            case 0 -> "a";
            case 1 -> "b";
            case 2 -> "ab";
            case 3 -> "bc";
            default -> "c";
        };
    }

    static String quant(RandomGenerator rnd) {
        return switch (rnd.nextInt(5)) {
            case 0 -> "*";
            case 1 -> "+";
            case 2 -> "?";
            case 3 -> "*?";
            default -> "+?";
        };
    }

    static String randomInput(RandomGenerator rnd) {
        int len = rnd.nextInt(7);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            sb.append("abc".charAt(rnd.nextInt(3)));
        }
        return sb.toString();
    }
}
