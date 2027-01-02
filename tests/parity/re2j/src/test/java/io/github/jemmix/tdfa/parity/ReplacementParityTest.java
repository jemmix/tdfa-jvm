package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Replacement API parity: replaceAll, replaceFirst, appendReplacement,
 * appendTail, quoteReplacement with $N backreferences.
 *
 * <p>Jur twin below — the replacement grammar translates, the dangling
 * {@code $} cells included: on the jur facade a {@code '$'} that starts no
 * reference and a trailing {@code '\'} are errors, as in the JDK; the re2j
 * facade passes both through literally, as its oracle does (pinned both
 * ways below).
 */
class ReplacementParityTest {

    /** [name, pattern, input, replacement]: the replaceAll cells. */
    private static final String[][] REPLACE_ALL = {{"replaceAllLiteral", "a", "banana", "X"},
        {"replaceAllWithGroup", "(\\w+)", "hello world", "[$1]"}, {"replaceAllMultipleMatches", "\\d", "a1b2c3", "#"},
        {"replaceAllNoMatch", "xyz", "abc", "Y"}, {"replaceAllWithDollarSign", "x", "axb", "\\$"},
        {"replaceAllZeroDollar", "(\\w+)", "test", "<$0>"}, {"replaceAllEscapedBackslash", "a", "aaa", "\\\\"},
        {"replaceAllNamedGroupRef", "(?<word>\\w+)", "hello world", "[${word}]"},
        {"replaceAllMultiDigitGroupRef", "(a)(b)(c)(d)(e)(f)(g)(h)(i)(j)", "abcdefghij", "$10"},
        {"replaceAllDollarAtEnd", "a", "banana", "x$"}, {"replaceAllNonParticipatingGroup", "(a)|(b)", "b", "$1-$2"},
        {"replaceAllEmptyInput", "a", "", "X"}, {"replaceAllNoMatchKeepsInput", "xyz", "abc", "Y"},
        {"replaceAllDollarNonDigit", "a", "banana", "x$y"}, {"replaceAllBackslashZero", "a", "banana", "\\0"},};

    /** [name, pattern, input, replacement]: the replaceFirst cells. */
    private static final String[][] REPLACE_FIRST = {{"replaceFirstLiteral", "a", "banana", "X"},
        {"replaceFirstWithGroup", "(\\w)(\\w)", "abcd", "$2$1"}, {"replaceFirstNoMatch", "xyz", "abc", "Y"},};

    private static String re2jReplaceAll(String pattern, String input, String repl) {
        com.google.re2j.Pattern p = com.google.re2j.Pattern.compile(pattern);
        com.google.re2j.Matcher m = p.matcher(input);
        return m.replaceAll(repl);
    }

    private static String tdfaReplaceAll(String pattern, String input, String repl, RegexEngineFactory factory) {
        io.github.jemmix.tdfa.Pattern p = io.github.jemmix.tdfa.Pattern.compile(pattern, 0, factory);
        io.github.jemmix.tdfa.core.engine.Matcher m = p.matcher(input);
        return m.replaceAll(repl);
    }

    private static String jurReplaceAll(String pattern, String input, String repl) {
        return java.util.regex.Pattern.compile(pattern).matcher(input).replaceAll(repl);
    }

    private static String facadeReplaceAll(String pattern, String input, String repl, RegexEngineFactory factory) {
        return io.github.jemmix.tdfa.Pattern.compile(pattern, 0, factory).matcher(input).replaceAll(repl);
    }

    private static String jurReplaceFirst(String pattern, String input, String repl) {
        return java.util.regex.Pattern.compile(pattern).matcher(input).replaceFirst(repl);
    }

    private static String facadeReplaceFirst(String pattern, String input, String repl, RegexEngineFactory factory) {
        return io.github.jemmix.tdfa.Pattern.compile(pattern, 0, factory).matcher(input).replaceFirst(repl);
    }

    private static String re2jReplaceFirst(String pattern, String input, String repl) {
        return com.google.re2j.Pattern.compile(pattern).matcher(input).replaceFirst(repl);
    }

    private static String tdfaReplaceFirst(String pattern, String input, String repl, RegexEngineFactory factory) {
        io.github.jemmix.tdfa.Pattern p = io.github.jemmix.tdfa.Pattern.compile(pattern, 0, factory);
        return p.matcher(input).replaceFirst(repl);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void replaceAllCells(RegexEngineFactory factory) {
        for (String[] c : REPLACE_ALL) {
            if (c[0].startsWith("replaceAllDollar")) {
                // the re2j lineage's cells: its FACADE keeps the literal reading
                assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile(c[1]).matcher(c[2]).replaceAll(c[3])).as(c[0])
                    .isEqualTo(re2jReplaceAll(c[1], c[2], c[3]));
                continue;
            }
            assertThat(tdfaReplaceAll(c[1], c[2], c[3], factory)).as(c[0]).isEqualTo(re2jReplaceAll(c[1], c[2], c[3]));
        }
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void replaceFirstCells(RegexEngineFactory factory) {
        for (String[] c : REPLACE_FIRST) {
            assertThat(tdfaReplaceFirst(c[1], c[2], c[3], factory)).as(c[0])
                .isEqualTo(re2jReplaceFirst(c[1], c[2], c[3]));
        }
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void replaceAllGroupRefOutOfRange(RegexEngineFactory factory) {
        assertThatThrownBy(() -> tdfaReplaceAll("(a)", "a", "$2", factory))
            .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> re2jReplaceAll("(a)", "a", "$2")).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void appendReplacementAndTail(RegexEngineFactory factory) {
        String p = "(\\w+)", in = "hello world", repl = "[$1]";
        var re2jSb = new StringBuilder();
        var re2jM = com.google.re2j.Pattern.compile(p).matcher(in);
        while (re2jM.find()) {
            re2jM.appendReplacement(re2jSb, repl);
        }
        re2jM.appendTail(re2jSb);

        var tdfaSb = new StringBuilder();
        var tdfaM = io.github.jemmix.tdfa.Pattern.compile(p, 0, factory).matcher(in);
        while (tdfaM.find()) {
            tdfaM.appendReplacement(tdfaSb, repl);
        }
        tdfaM.appendTail(tdfaSb);

        assertThat(tdfaSb.toString()).isEqualTo(re2jSb.toString());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void quoteReplacementStatic(RegexEngineFactory factory) {
        assertThat(io.github.jemmix.tdfa.core.engine.Matcher.quoteReplacement("$1\\2"))
            .isEqualTo(com.google.re2j.Matcher.quoteReplacement("$1\\2"));
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void stringBufferAppendReplacement(RegexEngineFactory factory) {
        String p = "(\\w+)", in = "hello world", repl = "[$1]";
        var rSb = new StringBuffer();
        var rM = com.google.re2j.Pattern.compile(p).matcher(in);
        while (rM.find()) {
            rM.appendReplacement(rSb, repl);
        }
        rM.appendTail(rSb);

        var tSb = new StringBuffer();
        var tM = io.github.jemmix.tdfa.Pattern.compile(p, 0, factory).matcher(in);
        while (tM.find()) {
            tM.appendReplacement(tSb, repl);
        }
        tM.appendTail(tSb);

        assertThat(tSb.toString()).isEqualTo(rSb.toString());
    }

    /** Jur twin: the shared replacement grammar against the live java.util.regex oracle. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void jurTwin(RegexEngineFactory factory) {
        for (String[] c : REPLACE_ALL) {
            if (c[0].startsWith("replaceAllDollar")) {
                continue; // re2j-lineage cells: both java and the jur facade throw (pinned below)
            }
            assertThat(facadeReplaceAll(c[1], c[2], c[3], factory)).as(c[0]).isEqualTo(jurReplaceAll(c[1], c[2], c[3]));
        }
        assertThat(facadeReplaceAll("xyz", "abc", "Y", factory)).as("the twin's repeat of replaceAllNoMatch")
            .isEqualTo(jurReplaceAll("xyz", "abc", "Y"));
        for (String[] c : REPLACE_FIRST) {
            assertThat(facadeReplaceFirst(c[1], c[2], c[3], factory)).as(c[0])
                .isEqualTo(jurReplaceFirst(c[1], c[2], c[3]));
        }
        // appendReplacement/appendTail loop
        var jSb = new StringBuilder();
        var jM = java.util.regex.Pattern.compile("(\\w+)").matcher("hello world");
        while (jM.find()) {
            jM.appendReplacement(jSb, "[$1]");
        }
        jM.appendTail(jSb);
        var tSb = new StringBuilder();
        var tM = io.github.jemmix.tdfa.Pattern.compile("(\\w+)", 0, factory).matcher("hello world");
        while (tM.find()) {
            tM.appendReplacement(tSb, "[$1]");
        }
        tM.appendTail(tSb);
        assertThat(tSb.toString()).isEqualTo(jSb.toString());
        assertThat(io.github.jemmix.tdfa.core.engine.Matcher.quoteReplacement("$1\\2"))
            .isEqualTo(java.util.regex.Matcher.quoteReplacement("$1\\2"));
        assertThatThrownBy(() -> facadeReplaceAll("(a)", "a", "$2", factory))
            .isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> jurReplaceAll("(a)", "a", "$2")).isInstanceOf(IndexOutOfBoundsException.class);
        // a '$' that starts no reference, a trailing '\', a bare $name (only
        // ${name} names a group): errors on the jur facade as in the JDK
        for (String bad : new String[]{"x$", "x$y", "x\\", "xyz$g"}) {
            assertThatThrownBy(() -> facadeReplaceAll("a", "banana", bad, factory))
                .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> jurReplaceAll("a", "banana", bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> facadeReplaceAll("(abc)", "abcd", "xyz$g", factory))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("Illegal group reference");
        assertThatThrownBy(() -> facadeReplaceAll("(?<w>a)", "a", "${nope}", factory))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("No group with name {nope}");
        // the re2j facade keeps its oracle's literal reading
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile("a").matcher("banana").replaceAll("x$"))
            .isEqualTo("bx$nx$nx$");
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile("a").matcher("banana").replaceAll("x$y"))
            .isEqualTo("bx$ynx$ynx$y");
    }
}
