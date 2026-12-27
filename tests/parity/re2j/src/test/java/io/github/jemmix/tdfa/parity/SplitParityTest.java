package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pattern.split() parity: basic split, limit, trailing-empty handling.
 *
 * <p>Jur twin below — the JDK shares the split contract (trailing-empty
 * omission at limit 0, negative limits keep them, zero-width patterns);
 * every case translates.
 */
class SplitParityTest {
    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
    *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
    *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"splitBasic", ",", "a,b,c", "split", "jurSplit"},
        {"splitSingleChar", "\\s+", "a b c", "split", "jurSplit"}, {"splitNoMatch", "x", "abc", "split", "jurSplit"},
        {"splitEmptyInput", ",", "", "split", "jurSplit"}, {"splitTrailingEmpty", ",", "a,b,", "split", "jurSplit"},
        {"splitMultipleTrailingEmpty", ",", "a,b,,,", "split", "jurSplit"},
        {"splitLeadingEmpty", ",", ",a", "split", "jurSplit"}, {"splitOnlyDelimiter", ",", ",,", "split", "jurSplit"},
        /** The cells of re2j #202. */
        {"splitFullyMatched#1", "\\s+", "   ", "split", "-"}, {"splitFullyMatched#2", "\\s+", "   foo", "split", "-"},
        {"splitFullyMatched#3", "\\s+", "foo   ", "split", "-"}, {"splitFullyMatched#4", "\\s+", "", "split", "-"},
        {"splitWordPattern", "\\W+", "hello, world! foo", "split", "jurSplit"},
        {"splitLimit2", ",", "a,b,c", "split@2", "jurSplit@2"}, {"splitLimit1", ",", "a,b,c", "split@1", "jurSplit@1"},
        {"splitLimit0", ",", "a,b,c,", "split@0", "jurSplit@0"},
        {"splitLimitLarge", ",", "a,b,c", "split@10", "jurSplit@10"},
        {"splitLimitNegative", ",", "a,b,c,,,", "split@-1", "jurSplit@-1"},
        // ---- Edge cases ----
        {"splitZeroWidthPattern", "a*", "aaabbb", "split", "jurSplit"}, // zero-width: ["", "", "b", "b", "b"]
        {"splitEveryChar", ".", "abc", "split", "jurSplit"}, {"splitEmptyPattern", "", "abc", "split", "jurSplit"},
        {"splitOnNullByte", "\\x00", "a\u0000b", "split", "jurSplit"},
        {"splitZeroWidthWithLimit", "a*", "aaabbb", "split@3", "jurSplit@3"},
        /** Jur twin: the whole suite against the live java.util.regex oracle. */
    };

    /** Every {@link #CELLS} row pinned on the re2j lane, each on both engine factories. */
    static Stream<Arguments> re2jCells() {
        return ParityCells.grid(CELLS, false);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("re2jCells")
    void re2jLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        int at = kind.indexOf('@');
        String base = at < 0 ? kind : kind.substring(0, at);
        if ("split".equals(base)) {
            if (at < 0) {
                assertSplit(pattern, input, factory);
            } else {
                assertSplit(pattern, input, Integer.parseInt(kind.substring(at + 1)), factory);
            }
            return;
        }
        ParityCells.check(false, kind, pattern, input, factory);
    }

    /** Every {@link #CELLS} row pinned on the jur lane, each on both engine factories. */
    static Stream<Arguments> jurCells() {
        return ParityCells.grid(CELLS, true);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("jurCells")
    void jurLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        int at = kind.indexOf('@');
        String base = at < 0 ? kind : kind.substring(0, at);
        if ("jurSplit".equals(base)) {
            if (at < 0) {
                assertJurSplit(pattern, input, factory);
            } else {
                assertJurSplit(pattern, input, Integer.parseInt(kind.substring(at + 1)), factory);
            }
            return;
        }
        ParityCells.check(true, kind, pattern, input, factory);
    }

    private static void assertSplit(String pattern, String input, RegexEngineFactory factory) {
        String[] re2j = com.google.re2j.Pattern.compile(pattern).split(input);
        String[] tdfa = io.github.jemmix.tdfa.re2j.Pattern.compile(pattern, 0, factory).split(input);
        assertThat(tdfa).as("split \"%s\" on \"%s\"", pattern, input).isEqualTo(re2j);
    }

    private static void assertSplit(String pattern, String input, int limit, RegexEngineFactory factory) {
        String[] re2j = com.google.re2j.Pattern.compile(pattern).split(input, limit);
        String[] tdfa = io.github.jemmix.tdfa.re2j.Pattern.compile(pattern, 0, factory).split(input, limit);
        assertThat(tdfa).as("split \"%s\" on \"%s\" limit=%d", pattern, input, limit).isEqualTo(re2j);
    }

    private static void assertJurSplit(String pattern, String input, RegexEngineFactory factory) {
        String[] jur = java.util.regex.Pattern.compile(pattern).split(input);
        String[] tdfa = io.github.jemmix.tdfa.Pattern.compile(pattern, 0, factory).split(input);
        assertThat(tdfa).as("jur split \"%s\" on \"%s\"", pattern, input).isEqualTo(jur);
    }

    private static void assertJurSplit(String pattern, String input, int limit, RegexEngineFactory factory) {
        String[] jur = java.util.regex.Pattern.compile(pattern).split(input, limit);
        String[] tdfa = io.github.jemmix.tdfa.Pattern.compile(pattern, 0, factory).split(input, limit);
        assertThat(tdfa).as("jur split \"%s\" on \"%s\" limit=%d", pattern, input, limit).isEqualTo(jur);
    }

    /** An input the delimiters consume whole has no trailing segment at
     *  limit 0 — re2j #202 (before it, re2j kept one empty segment; the JDK
     *  never did). */
    private static void assertSplitFullyMatched(String pattern, String input, RegexEngineFactory factory) {
        assertSplit(pattern, input, factory);
    }

}
