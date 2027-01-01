package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.parser.PatternSyntaxException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The JDK class grammar's two compositions, on both engine tiers: a
 * {@code [} inside a class opens a nested class, and {@code &&}
 * intersects. Every cell is also asked of the live {@code
 * java.util.regex}, so the table is a differential and not just a pin of
 * this engine's reading (the nested-class gap was 132 silent wrong
 * answers in the JDK's own corpus — docs/jdk-suite-triage.md, G1).
 */
class NestedClassTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** One cell: the pattern, an input, and whether a match is found. */
    record Cell(String pattern, String input, boolean expected) {
        @Override
        public String toString() {
            return pattern + " on \"" + input + "\"";
        }
    }

    static Stream<Arguments> cells() {
        List<Cell> cells = List.of(
            // nesting is union
            new Cell("[a[b]]", "b", true), new Cell("[a[b]]", "a", true), new Cell("[a[b]]", "c", false),
            new Cell("[[a][b]]", "b", true), new Cell("[ab[cd]]", "d", true), new Cell("[ab[cd]]", "e", false),
            new Cell("[a-c[b-d]]", "c", true), new Cell("x[a[b]]y", "xby", true), new Cell("[a[b]]+", "abb", true),
            // a nested class carries its own caret
            new Cell("[^a[bc]]", "d", true), new Cell("[^a[bc]]", "b", false), new Cell("[^a-d[m-p]]", "e", true),
            new Cell("[^a-d[m-p]]", "p", false), new Cell("[a[^b]]", "c", true), new Cell("[a[^b]]", "a", true),
            new Cell("[[^[^a]]]", "a", true), new Cell("[[^[^a]]]", "b", false), new Cell("[^a[b]]c", "cc", true),
            new Cell("[^a[b]]c", "bc", false),
            // && is intersection, with or without nesting
            new Cell("[a-z&&[^b]]", "c", true), new Cell("[a-z&&[^b]]", "b", false), new Cell("[\\w&&[^a]]", "b", true),
            new Cell("[\\w&&[^a]]", "a", false), new Cell("[[a-c]&&[b-d]]", "b", true),
            new Cell("[[a-c]&&[b-d]]", "a", false), new Cell("[[a-c]&&[b-d]]", "d", false),
            new Cell("[^[[b-d]&&[c-f]]]", "c", false), new Cell("[^[[b-d]&&[c-f]]]", "e", true),
            new Cell("[あ-い&&ぅ-ぇ]", "あ", false), new Cell("[a-z&&[b-y]&&[c-x]]", "c", true),
            new Cell("[a-z&&[b-y]&&[c-x]]", "b", false), new Cell("[a&&b]", "a", false), new Cell("[a&&a]", "a", true),
            new Cell("[\\d&&\\s]", "1", false), new Cell("[\\d&&\\s]", " ", false),
            new Cell("[\\p{L}&&[^a]]", "b", true), new Cell("[\\p{L}&&[^a]]", "a", false),
            new Cell("[\\d&&\\p{Nd}]", "5", true), new Cell("[a&&b&&c]", "a", false),
            new Cell("[[a]&&[b]&&[c]]", "a", false), new Cell("[\\h&&\\H]", " ", false),
            new Cell("[^\\w&&\\d]", "a", true), new Cell("[^\\w&&\\d]", "1", false), new Cell("[^[a]&&[b]]", "a", true),
            new Cell("[^[a]&&[b]]", "x", true),
            // an operand with no content is dropped, not intersected as empty
            new Cell("[&&a]", "a", true), new Cell("[&&a]", "b", false), new Cell("[a&&]", "a", true),
            // a single & is a member; the inner ] after [ is a member of the inner class
            new Cell("[a&b]", "&", true), new Cell("[a&b]", "a", true), new Cell("[]a[b]]", "]", true),
            // case-insensitive compositions
            new Cell("(?i)[a[B]]", "b", true), new Cell("(?i)[a[B]]", "A", true),
            new Cell("(?i)[a-z&&[^B]]", "b", false), new Cell("(?i)[a-z&&[^B]]", "c", true),
            new Cell("(?i)[[K]]", "k", true), new Cell("(?i)[[K]&&[k]]", "k", true),
            new Cell("(?i)[[K]&&[k]]", "j", false),
            // [[:alpha:]] is a nested class here, not a POSIX bracket expression
            new Cell("[[:alpha:]]", "b", false), new Cell("[[:alpha:]]", ":", true), new Cell("[[:alpha:]]", "h", true),
            new Cell("[[:alpha:]]", "p", true));
        return TIERS.stream().flatMap(f -> cells.stream().map(c -> Arguments.of(c, f)));
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("cells")
    void answersAsJavaDoes(Cell cell, RegexEngineFactory factory) {
        java.util.regex.Pattern oracle = java.util.regex.Pattern.compile(cell.pattern());
        boolean live = oracle.matcher(cell.input()).find();
        assertThat(live).as("the live JDK's reading of %s", cell).isEqualTo(cell.expected());
        assertThat(Pattern.compile(cell.pattern(), 0, factory).matcher(cell.input()).find()).as(cell.toString())
            .isEqualTo(cell.expected());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"[a[b]", "[&&]", "[a&&"})
    void rejectsWhatJavaRejects(String pattern) {
        assertThatThrownBy(() -> java.util.regex.Pattern.compile(pattern))
            .isInstanceOf(java.util.regex.PatternSyntaxException.class);
        for (RegexEngineFactory factory : TIERS) {
            assertThatThrownBy(() -> Pattern.compile(pattern, 0, factory)).isInstanceOf(PatternSyntaxException.class);
        }
    }
}
