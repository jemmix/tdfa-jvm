package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A class with more than one member that expands under {@code CANON_EQ}
 * compiles and answers as java does. The canonical-equivalence rewrite
 * pulled the expanding members out of a copy of the item list while
 * indexing it with the original positions — the second one indexed past
 * the end and {@code test[abc\u00e5def\u00e0]} threw
 * {@code IndexOutOfBoundsException} (the JDK's ceTest,
 * docs/jdk-suite-triage.md G3).
 */
class CanonEqClassTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** A pattern with a composable class, and an input. */
    record Cell(String pattern, String input) {
        @Override
        public String toString() {
            return "/" + pattern + "/ on U+" + Integer.toHexString(input.codePointAt(0));
        }
    }

    static Stream<Arguments> cells() {
        List<Cell> cells = List.of(new Cell("test[abc\u00e5def\u00e0]", "test\u00e5"),
            new Cell("[\u00e5\u00e0]", "\u00e5"), new Cell("[abc\u00e5def\u00e0]", "\u00e5"),
            new Cell("[abc\u00e5def\u00e0]", "\u00e0"), new Cell("[abc\u00e5def\u00e0]", "x"),
            new Cell("[\u00e5\u00e5\u00e5]", "\u00e5"), new Cell("^(?:[abc\u00e5def\u00e0])+$", "a\u00e5\u00e0"),
            new Cell("[\u00e5bcd\u00e0]", "a\u0065\u0300"), new Cell("[\u00e5-\u00e5\u00e0]", "\u00e5"));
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
    void answersAsJavaDoes(Cell cell, RegexEngineFactory factory) {
        boolean live = java.util.regex.Pattern.compile(cell.pattern(), java.util.regex.Pattern.CANON_EQ)
            .matcher(cell.input()).find();
        assertThat(Pattern.compile(cell.pattern(), Pattern.CANON_EQ, factory).matcher(cell.input()).find())
            .as(cell.toString()).isEqualTo(live);
    }
}
