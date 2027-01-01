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
 * A single-member class under {@code (?i)} reaches the whole fold orbit of
 * its member — the orbit comes back from the fold universe as lo/hi
 * RANGES, and an orbit that is one contiguous run (the digraph triples
 * Ǆ-ǅ-ǆ, whose middle letter is the titlecase one) is one range with two
 * ends. Read as singletons it kept only its ends: {@code (?iu)[Ǆ]} did not
 * match {@code ǅ} (the last four errors of the JDK's CaseFoldingTest —
 * docs/jdk-suite-triage.md, G8). Every cell is also asked of the live JDK,
 * on both tiers.
 */
class ClassMemberOrbitTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** The four titlecase digraphs: lowercase, titlecase, uppercase. */
    static Stream<Arguments> digraphs() {
        int[][] triples = {{0x1C6, 0x1C5, 0x1C4}, {0x1C9, 0x1C8, 0x1C7}, {0x1CC, 0x1CB, 0x1CA}, {0x1F3, 0x1F2, 0x1F1}};
        List<Arguments> cells = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (int[] t : triples) {
                for (int member : t) {
                    for (int input : t) {
                        for (String flags : List.of("i", "iu")) {
                            cells.add(Arguments.of("(?" + flags + ")[" + new String(Character.toChars(member)) + "]",
                                Integer.toHexString(input).toUpperCase(), factory));
                        }
                    }
                }
            }
        }
        return cells.stream();
    }

    @ParameterizedTest(name = "{0} on U+{1} [{2}]")
    @MethodSource("digraphs")
    void everyMemberOfAContiguousOrbitMatches(String pattern, String hex, RegexEngineFactory factory) {
        String input = new String(Character.toChars(Integer.parseInt(hex, 16)));
        java.util.regex.Pattern oracle = java.util.regex.Pattern.compile(pattern);
        boolean live = oracle.matcher(input).matches();
        if (pattern.startsWith("(?iu)")) {
            // the full universe: every member reaches the whole triple
            assertThat(live).as("the live JDK matches %s on U+%s", pattern, hex).isTrue();
        }
        // bare (?i) is ASCII-only in the JDK and leaves the digraphs alone,
        // except for a member matching itself — whatever it says, we say
        assertThat(Pattern.compile(pattern, 0, factory).matcher(input).matches()).as("%s on U+%s", pattern, hex)
            .isEqualTo(live);
    }
}
