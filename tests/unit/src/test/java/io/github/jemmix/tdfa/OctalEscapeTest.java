package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.parser.PatternSyntaxException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * java's {@code \0} octal escape (docs/jdk-suite-triage.md, G5): the escape's
 * marker, then one to three octal digits taken greedily while the value
 * stays ≤ 0xFF — {@code \0007} is 7, {@code \0077} is 63, {@code \0777} is
 * {@code \077} then a literal {@code 7}, {@code \00007} is {@code \0000}
 * then {@code 7}. A bare {@code \0} is an error. The engine used to take
 * the digits the C way ({@code \0007} was {@code \000} then {@code 7}).
 * Every cell is asked of a live JDK matcher and of ours, on both tiers.
 */
class OctalEscapeTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    static Stream<Arguments> cells() {
        // every \0 + up to 4 following characters from this alphabet, and the
        // code points an escape can denote plus the digits as text
        String alphabet = "01234567x";
        List<String> patterns = new ArrayList<>();
        patterns.add("\\0");
        for (char a : alphabet.toCharArray()) {
            patterns.add("\\0" + a);
            for (char b : alphabet.toCharArray()) {
                patterns.add("\\0" + a + b);
                for (char c : "017x".toCharArray()) {
                    patterns.add("\\0" + a + b + c);
                    for (char d : "07x".toCharArray()) {
                        patterns.add("\\0" + a + b + c + d);
                    }
                }
            }
        }
        List<String> inputs = new ArrayList<>();
        for (int cp = 0; cp < 0x100; cp++) {
            inputs.add(new String(Character.toChars(cp)));
        }
        for (String s : new String[]{"0", "7", "07", "007", "077", "x", "7x", "07x"}) {
            inputs.add(s);
        }
        List<Arguments> out = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (String p : patterns) {
                out.add(Arguments.of(p, inputs, factory));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0} [{2}]")
    @MethodSource("cells")
    void readsAsJavaDoes(String pattern, List<String> inputs, RegexEngineFactory factory) {
        boolean javaRejects;
        try {
            java.util.regex.Pattern.compile(pattern);
            javaRejects = false;
        } catch (java.util.regex.PatternSyntaxException e) {
            javaRejects = true;
        }
        try {
            TDFAPattern compiled = (TDFAPattern) Pattern.compile(pattern, 0, factory);
            assertThat(javaRejects).as("ours compiles %s", pattern).isFalse();
            assertThat(render(pattern, inputs, compiled)).as(pattern).isEqualTo(render(pattern, inputs, null));
        } catch (PatternSyntaxException e) {
            assertThat(javaRejects).as("java rejects %s too", pattern).isTrue();
        }
    }

    private static String render(String pattern, List<String> inputs, TDFAPattern ours) {
        StringBuilder sb = new StringBuilder();
        for (String in : inputs) {
            boolean found = ours == null ? java.util.regex.Pattern.compile(pattern).matcher(in).matches()
                : ours.matcher(in).matches();
            if (found) {
                sb.append(in.codePointAt(0) < 0x100 ? String.format("U+%04X ", in.codePointAt(0)) : in + " ");
            }
        }
        return sb.toString();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"\\0", "\\08", "\\09", "\\0x", "\\0d"})
    void aBareZeroIsAnError(String pattern) {
        assertThatThrownBy(() -> java.util.regex.Pattern.compile(pattern))
            .isInstanceOf(java.util.regex.PatternSyntaxException.class);
        assertThatThrownBy(() -> Pattern.compile(pattern)).isInstanceOf(PatternSyntaxException.class);
    }

    /** The re2j lane keeps re2j's reading: a bare {@code \0} is NUL there. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"\\0"})
    void theRe2jLaneKeepsItsBareZero(String pattern) {
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile(pattern).matcher("\u0000").matches()).isTrue();
        assertThatThrownBy(() -> Pattern.compile(pattern)).isInstanceOf(PatternSyntaxException.class);
    }
}
