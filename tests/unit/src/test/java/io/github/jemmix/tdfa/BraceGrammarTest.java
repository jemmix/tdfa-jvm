package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.budget.UnsupportedPatternException;
import io.github.jemmix.tdfa.core.compile.PatternMatcher;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.parser.PatternSyntaxException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * java's brace grammar and its two class-syntax rules (docs/jdk-suite-triage.md,
 * G6). The parser used to read what java rejects as literals: {@code .{}},
 * {@code .{x}}, {@code a{^InGreek}}, {@code [˜\H +F&&]}, and a stacked
 * closure it now reads java's way. Every row is asked of a live JDK matcher
 * and of ours, on both tiers.
 *
 * <ul>
 * <li>a {@code '{'} after an atom is a quantifier or an error;</li>
 * <li>a quantifier-shaped {@code '{'} with nothing to repeat quantifies the
 * empty atom ({@code {2}} matches the empty string); any other brace there is
 * an error ({@code {a}}, {@code {2x}});</li>
 * <li>a counted closure after a quantified atom quantifies an EMPTY atom:
 * {@code a{2}{3}} is {@code a{2}(?:){3}}, which matches {@code "aa"};</li>
 * <li>{@code *} {@code +} {@code ?} after a flags-only group is an error,
 * {@code (?s){2}} is not; a possessive {@code '+'} follows the quantifier
 * only ({@code a{2}?+} is an error);</li>
 * <li>under {@code (?x)} whitespace may surround the comma, nowhere else;</li>
 * <li>an empty {@code &&} operand is an error after an operand that mixes
 * wider members with single characters below U+0100 ({@code [\w a&&]}),
 * fine after either kind alone ({@code [a b&&]}, {@code [a-c&&]});</li>
 * <li>ampersand runs: one, or an odd number of three or more, is a literal
 * {@code '&'} and no operator ({@code [a&&&b]} is {@code {a, &, b}}); an
 * even number is {@code &&} operators back to back (empty operands in
 * between); only {@code [&&a]} may lead with them; after a dropped
 * intersection every empty operand and further odd run is an error.</li>
 * <li>the leading {@code ']'} of a class can open a range ({@code []-x]}).</li>
 * </ul>
 *
 * <p>Not claimed (G14, open): java's answer for an empty {@code &&} operand
 * next to property or nested-class members — {@code [\w\W&&]} is empty
 * where {@code [\H\w&&]} keeps {@code \w}.
 */
class BraceGrammarTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** A pattern and an input it is asked to find in. */
    record Cell(String pattern, String input) {
        @Override
        public String toString() {
            return "/" + pattern.replace("\n", "\\n") + "/ on \"" + input.replace("\n", "\\n") + "\"";
        }
    }

    static Stream<Arguments> cells() {
        List<Cell> cells = new ArrayList<>();
        String[] accepted = {"{2}", "{2,3}", "{2,3}}", "a|{2}", "a{2}{3}", "a{2}{1}", "a{2}{3}?", "a{2}{1,3}", "a*{2}",
            "a+{2}", "a?{2}", "a*+{2}", "a{2}+{2}", "a{2}?{2}", "a{2}*?", "(a){2}{3}", "a{2}{3}{4}", "(?s){2}",
            "(?x)a{2 , 3}", "a\\{2}", "[{]", "a\\{b}", "a{2}b\\{", "a{0}", "[a&&&b]", "[a&&&&b]", "[a&b]", "[a && b]",
            "[a&&]", "[&&a]", "[a&&b&&]", "[a&&b&&c]", "[a[b]c]", "[[a][b]]", "[a[b]&&[c]]", "[a~~b]", "[a-b&&c-d]",
            "[\\w&&[^a]]", "[]a]", "[a]]", "[[a]]", "[a&&[b[c]]]", "[\\H a&&\\Hb]", "[\\Ha&&b]", "[b&&\\Ha]", "[a&&&&]",
            "[A&&&b&&c]", "[A&&&&b&&&]", "[a&&&&&&b]", "[a&&&&&&&b]", "[&&a&&&]", "[]-x]", "[]-]", "[]-a]", "[]a]",
            "[]-\\w]"};
        String[] rejected = {"{", "a{", "a{2", "a{,2}", "{a}", "a{b}", "a{}", "a{ }", "(?x)a{ }", "a{1,2,3}", "a{2,1}",
            "a{99999999999}", "{a", "{ }", "a|{", "({2}", "{,", "{x}", "a|{x}", "(?:{x}", "{2", "{2,", "{2,3",
            "a{2}{x}", "a{n}", "a{1,2}{m}", "a{2}b{", "a{,}", "a{,1}", "x{", ".{}", ".{x}", ".{,}", ".{-1}",
            ".{4294967296}", ".{{0,0}}", "a{^InGreek}", "[˜\\H +F&&]", "[&&]", "[a--b]", "[]&&[]", "[a[]", "[\\H a&&]",
            "[\\Ha&&\\Hb&&]", "[a&&\\Ha&&]", "[˜a&&]", "[˜ab&&]", "[a-cd&&]", "[a-cde&&]", "[\\w a&&]", "[\\H˜a&&]",
            "[a-c\t&&]", "[A&&&b&&]", "[A&&&b&&&c]", "[A&&&b&&&&c]", "[A&&b&&&c&&]", "[&&&a]", "[&&&&a]", "{2&}",
            "{2x}", "{2 x}", "{2,3x}", "{2}{x}", "{2}{x}{3}", "{2a}", "(?x)?", "(?i)*", "(?i)+", "a(?i)*", "(?i)(?x)+",
            "a?*", "a{2}?+", "a*?+", "a??+", "a+?+", "(?:a){2}?+", "a{2}++", "a{2}+?", "(?x)a{ 2 }", "(?x)a{ 2 , 3 }",
            "[]--]"};
        for (String p : accepted) {
            for (String in : new String[]{"", "a", "aa", "aaa", "aaaa", "aaaaaa", "b", "x", "{2}", "a{2}", "{2,3}",
                "ab", "]"}) {
                cells.add(new Cell(p, in));
            }
        }
        for (String p : rejected) {
            cells.add(new Cell(p, ""));
        }
        cells.add(new Cell("a{2}{3}", "aaaaaa"));
        cells.add(new Cell("(ab){2}{2}", "abab"));
        List<Arguments> out = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (Cell c : cells) {
                out.add(Arguments.of(c, factory));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("cells")
    void readsBracesAsJavaDoes(Cell cell, RegexEngineFactory factory) {
        String find = live(cell);
        io.github.jemmix.tdfa.Pattern ours;
        try {
            ours = Pattern.compile(cell.pattern(), 0, factory);
        } catch (PatternSyntaxException | UnsupportedPatternException e) {
            assertThat(find).as("java rejects %s too", cell).startsWith("reject: ");
            return;
        }
        assertThat(find).as("java compiles %s", cell).doesNotStartWith("reject: ");
        PatternMatcher m = ours.matcher(cell.input());
        assertThat(m.find() ? m.start() + ".." + m.end() + " " + m.group() : "none").as(cell.toString())
            .isEqualTo(find);
    }

    private static String live(Cell cell) {
        java.util.regex.Pattern oracle;
        try {
            oracle = java.util.regex.Pattern.compile(cell.pattern());
        } catch (java.util.regex.PatternSyntaxException e) {
            return "reject: " + e.getMessage().split("\n")[0];
        }
        Matcher m = oracle.matcher(cell.input());
        return m.find() ? m.start() + ".." + m.end() + " " + m.group() : "none";
    }

    /** The re2j lane keeps its own readings: an invalid brace is a literal
     *  there, and a stacked closure is a nested repetition. */
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"a{,2}", "a{"})
    void theRe2jLaneKeepsItsLiteralBrace(String pattern) {
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile(pattern).matcher(pattern).find()).isTrue();
        assertThatThrownBy(() -> Pattern.compile(pattern)).isInstanceOf(PatternSyntaxException.class);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"a{2}{3}", "a*{2}"})
    void theRe2jLaneKeepsItsNestedRepetitionRejection(String pattern) {
        assertThatThrownBy(() -> io.github.jemmix.tdfa.re2j.Pattern.compile(pattern))
            .isInstanceOf(PatternSyntaxException.class);
        assertThat(((TDFAPattern) Pattern.compile(pattern)).matcher("aaaaaa").find()).isTrue();
    }
}
