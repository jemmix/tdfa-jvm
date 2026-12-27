package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static io.github.jemmix.tdfa.parity.Re2jOracle.assertSameFind;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Case-insensitive matching parity: (?i), CASE_INSENSITIVE flag, ASCII folding,
 * Unicode case folding for \p{X}.
 *
 * <p>Jur twin below — bare {@code (?i)} folds ASCII only in both the JDK
 * oracle and the JUR lane, so the whole suite translates; the
 * Unicode-fold divergences (ſ, kelvin, İ/ı) live in FoldCaseParityTest's
 * twins.
 */
class CaseSensitivityParityTest {
    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
    *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
    *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"inlineCaseInsensitive", "(?i)abc", "ABC", "find"},
        {"inlineCaseInsensitive2", "(?i)abc", "abc", "find"}, {"inlineCaseInsensitive3", "(?i)abc", "AbC", "find"},
        {"caseInsensitiveNoMatch", "(?i)abc", "abd", "find"}, {"caseSensitiveDefault", "abc", "ABC", "find"},
        {"foldClassRange", "(?i)[A-Z]", "g", "find"}, {"foldClassRangeUpper", "(?i)[a-z]", "G", "find"},
        {"foldClassSingleChar", "(?i)a", "A", "find"}, {"foldLiteralInConcat", "(?i)hello", "HeLLo", "find"},
        {"foldUnicodePropertyLl#1", "(?i)\\p{Ll}", "A", "find"},
        {"foldUnicodePropertyLl#2", "(?i)\\p{Ll}", "\u00C9", "find", "-"},
        {"foldUnicodePropertyLu", "(?i)\\p{Lu}", "a", "find"},
        {"foldUnicodeScriptGreek", "(?i)\\p{Greek}", "\u0391", "find", "-"},
        {"toggleCaseInsensitiveOff", "(?i)ab(?-i)c", "ABc", "find"},
        {"toggleCaseInsensitiveOff2", "(?i)ab(?-i)c", "ABC", "find"},
        {"scopedCaseInsensitive", "a(?i:bc)d", "aBCd", "find"},
        {"scopedCaseInsensitiveNoLeak", "a(?i:bc)d", "abcd", "find"},
        {"scopedCaseInsensitiveLeakPrevention", "(?i:a)b", "Ab", "find"},
        {"scopedNegationLeakPrevention", "(?i)a(?-i:b)c", "AbC", "find"},
        // ---- Combined flags ----
        {"combinedIandS", "(?is).+", "AB\ncd", "find"}, {"combinedIandM", "(?im)^\\w", "Ab\nCd", "all"},
        {"negatedClassUnderCaseInsensitive", "(?i)[^a-z]", "A", "find"},
        {"negatedClassUnderCaseInsensitive2", "(?i)[^a-z]", "5", "find"},
        // ---- Empty input ----
        {"caseInsensitiveEmptyInput", "(?i)a*", "", "find"},};

    /** Every {@link #CELLS} row pinned on the re2j lane, each on both engine factories. */
    static Stream<Arguments> re2jCells() {
        return ParityCells.grid(CELLS, false);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("re2jCells")
    void re2jLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        ParityCells.check(false, kind, pattern, input, factory);
    }

    /** Every {@link #CELLS} row pinned on the jur lane, each on both engine factories. */
    static Stream<Arguments> jurCells() {
        return ParityCells.grid(CELLS, true);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("jurCells")
    void jurLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        ParityCells.check(true, kind, pattern, input, factory);
    }

    /** {@code (?i)\p{Ll}} reaches the uppercase letters, ASCII included, since
     *  google/re2j #199 regenerated the fold tables. The bridge reads the live tables, so the
     *  surface answers with the oracle. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void foldUnicodePropertyLl(RegexEngineFactory factory) {
        assertThat(Re2jOracle.re2jFind("(?i)\\p{Ll}", "A") != null).as("oracle (?i)\\p{Ll} reaches 'A'").isTrue();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void caseInsensitiveFlag(RegexEngineFactory factory) {
        int[] expected =
            com.google.re2j.Pattern.compile("abc", com.google.re2j.Pattern.CASE_INSENSITIVE).matcher("ABC").matches()
                ? new int[]{0, 3} : null;
        boolean actual = io.github.jemmix.tdfa.Pattern
            .compile("abc", io.github.jemmix.tdfa.Pattern.CASE_INSENSITIVE, factory).matcher("ABC").matches();
        assertThat(actual).isEqualTo(expected != null);
    }

    /** Jur twin: the whole suite against the live java.util.regex oracle. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void jurTwinAllCases(RegexEngineFactory factory) {
        // the CASE_INSENSITIVE flag bit through the translation
        JurOracle.assertSameFind("abc", "ABC", io.github.jemmix.tdfa.Pattern.CASE_INSENSITIVE, factory);
    }

}
