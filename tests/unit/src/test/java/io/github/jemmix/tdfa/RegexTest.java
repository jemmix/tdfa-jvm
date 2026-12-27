package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.core.compile.CompileOptions;
import io.github.jemmix.tdfa.core.compile.CompiledRegex;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Correctness tests for the core compiled-regex tier. Patterns are pinned; inputs chosen to exercise
 * the TDFA determinization (capture groups under repetition, alternation, alternation
 * under repetition).
 */
class RegexTest {

    private static int[] groups(CompiledRegex r, String input) {
        MatchResult m = r.match(input, 0);
        assertThat(m).as("match expected").isNotNull();
        return m.groups();
    }

    /** Group offsets from group 1 on — [g1 start, g1 end, g2 start, ...] — of the match at 0. */
    private static void assertGroups(String pattern, String input, int... want) {
        int[] g = groups(CompiledRegex.compile(pattern), input);
        for (int i = 0; i < want.length; i++) {
            assertThat(g[i + 2]).as("groups[%d] of /%s/ on %s", i + 2, pattern, input).isEqualTo(want[i]);
        }
    }

    private static void assertWhole(String pattern, String input, boolean expected) {
        assertThat(whole(CompiledRegex.compile(pattern), input)).as("/%s/ whole on %s", pattern, input)
            .isEqualTo(expected);
    }

    private static void assertFinds(String pattern, String input, boolean expected) {
        assertThat(CompiledRegex.compile(pattern).find(input)).as("/%s/ find on %s", pattern, input)
            .isEqualTo(expected);
    }

    /** Whole-input probe on the find surface: a full-span match from 0
     *  (CompiledRegex carries no whole-match entry). */
    private static boolean whole(CompiledRegex r, CharSequence input) {
        MatchResult m = r.match(input, 0);
        return m != null && m.start(0) == 0 && m.end(0) == input.length();
    }

    // ----------------- basic recognition -----------------

    @Test
    void literalMatches() {
        assertWhole("abc", "abc", true);
        assertWhole("abc", "abcd", false);
        assertWhole("abc", "ab", false);
        assertFinds("abc", "xxabcxx", true);
    }

    @Test
    void charClassMatches() {
        assertWhole("[abc]+", "aabcc", true);
        assertWhole("[abc]+", "abd", false);
    }

    @Test
    void negatedClass() {
        assertWhole("[^0-9]+", "abc", true);
        assertWhole("[^0-9]+", "abc1", false);
    }

    @Test
    void digitClass() {
        assertFinds("\\d+", "abc123def", true);
        assertFinds("\\d+", "abc", false);
    }

    @Test
    void dotClass() {
        assertWhole("a.c", "abc", true);
        assertWhole("a.c", "a c", true);
        assertWhole("a.c", "a\nc", false);
    }

    // ----------------- quantifiers -----------------

    @Test
    void starQuantifier() {
        assertWhole("ab*c", "ac", true);
        assertWhole("ab*c", "abc", true);
        assertWhole("ab*c", "abbbbc", true);
        assertWhole("ab*c", "axc", false);
    }

    @Test
    void plusQuantifier() {
        assertWhole("ab+c", "ac", false);
        assertWhole("ab+c", "abc", true);
        assertWhole("ab+c", "abbbbc", true);
    }

    @Test
    void optionalQuantifier() {
        assertWhole("colou?r", "color", true);
        assertWhole("colou?r", "colour", true);
        assertWhole("colou?r", "coloar", false);
    }

    @Test
    void countedQuantifier() {
        assertWhole("a{3}", "aaa", true);
        assertWhole("a{3}", "aa", false);
        assertWhole("a{3}", "aaaa", false);
    }

    @Test
    void rangeQuantifier() {
        assertWhole("a{2,4}", "aa", true);
        assertWhole("a{2,4}", "aaaa", true);
        assertWhole("a{2,4}", "aaaaa", false);
        assertWhole("a{2,4}", "a", false);
    }

    // ----------------- alternation -----------------

    @Test
    void alternation() {
        assertWhole("cat|dog|bird", "cat", true);
        assertWhole("cat|dog|bird", "dog", true);
        assertWhole("cat|dog|bird", "bird", true);
        assertWhole("cat|dog|bird", "fish", false);
    }

    // ----------------- capture groups (the profit case) -----------------

    @Test
    void alternationWithGroups() {
        assertWhole("(cat|dog)", "cat", true);
        assertGroups("(cat|dog)", "dog", 0, 3); // group 1 start, end
    }

    @Test
    void simpleCaptureGroup() {
        assertGroups("(abc)", "abc", 0, 3);
    }

    @Test
    void multipleCaptureGroups() {
        assertGroups("(a)(b)(c)", "abc", 0, 1, 1, 2, 2, 3); // g1 start/end, g2 start/end, g3 start/end
    }

    @Test
    void captureUnderRepetition() {
        // group 1 captures the last 'a' (positions 3..4)
        assertGroups("(a)*b", "aaaab", 3, 4);
    }

    @Test
    void captureUnderRepetitionLongInput() {
        // last iteration: positions 4..6
        assertGroups("(ab)+", "ababab", 4, 6);
    }

    @Test
    void alternationUnderRepetitionWithCapture() {
        // (a|b)*c — classic TDFA example pattern
        // group 1 captures last alternation choice: 'b' at position 3..4
        assertGroups("(a|b)*c", "aabbc", 3, 4);
        assertWhole("(a|b)*c", "aabbc", true);
        assertWhole("(a|b)*c", "abc", true);
        assertWhole("(a|b)*c", "c", true);
        assertWhole("(a|b)*c", "d", false);
    }

    @Test
    void ipPatternWithCaptures() {
        // realistic capture-heavy pattern
        // octets 192, 168, 1, 1
        assertGroups("(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)", "192.168.1.1", 0, 3, 4, 7, 8, 9, 10, 11);
    }

    @Test
    void logLinePatternWithCaptures() {
        // Apache-log-style capture
        assertGroups("(\\w+) (\\w+)", "hello world", 0, 5, 6, 11);
    }

    // ----------------- anchors -----------------

    @Test
    void startAnchor() {
        assertFinds("^abc", "abc def", true);
        assertFinds("^abc", "def abc", false);
    }

    @Test
    void endAnchor() {
        assertFinds("abc$", "def abc", true);
        assertFinds("abc$", "abc def", false);
    }

    @Test
    void bothAnchors() {
        assertWhole("^abc$", "abc", true);
        assertWhole("^abc$", "abcd", false);
        assertFinds("^abc$", " abc ", false);
    }

    @Test
    void backslashAnchors() {
        // \A = start of text, \z = end of text (RE2 semantics; matches our ^ $ in default mode).
        assertWhole("\\Aabc\\z", "abc", true);
        assertWhole("\\Aabc\\z", "abcd", false);
        assertFinds("\\Aabc\\z", "x abc", false);
    }

    @Test
    void wordBoundary() {
        // \b matches at any position where one side is a word char and the other isn't.
        assertFinds("\\bword\\b", "a word here", true);
        assertFinds("\\bword\\b", "awordhere", false);
        assertFinds("\\bword\\b", "the word.", true);
    }

    @Test
    void noWordBoundary() {
        // \B is the complement of \b.
        assertFinds("\\Bword", "password", true); // 'word' mid-word, \B holds before 'w'
        assertFinds("\\Bword", "a word", false); // 'word' preceded by space, \b holds (not \B)
    }

    @Test
    void perlLeftmostFirst() {
        // re2j/Perl: try alternatives left-to-right, first one that match wins.
        // (a|ab) on "ab": alt 1 matches [0,1) — Perl returns [0,1); POSIX returns [0,2).
        CompiledRegex perl = CompiledRegex.compile("(a|ab)");
        MatchResult m1 = perl.match("ab", 0);
        assertThat(m1).as("Perl (a|ab) on 'ab' should be [0,1)").isNotNull();
        assertThat(m1.start(0)).isEqualTo(0);
        assertThat(m1.end(0)).isEqualTo(1);

        // (ab|a) on "ab": alt 1 matches [0,2) — Perl returns [0,2); POSIX also [0,2).
        CompiledRegex perl2 = CompiledRegex.compile("(ab|a)");
        MatchResult m3 = perl2.match("ab", 0);
        assertThat(m3).as("Perl (ab|a) on 'ab' should be [0,2)").isNotNull();
        assertThat(m3.start(0)).isEqualTo(0);
        assertThat(m3.end(0)).isEqualTo(2);

        // (a|aa) on "aaa": Perl alt 1 matches [0,1).
        CompiledRegex perl3 = CompiledRegex.compile("(a|aa)");
        MatchResult m4 = perl3.match("aaa", 0);
        assertThat(m4).as("Perl (a|aa) on 'aaa' should be [0,1)").isNotNull();
        assertThat(m4.end(0)).isEqualTo(1);
    }

    @Test
    void posixLeftmostLongest() {
        // Sanity: LONGEST_MATCH should give leftmost-longest.
        CompiledRegex posix = CompiledRegex.compile("(a|ab)", CompileOptions.of().longestMatch());
        MatchResult m = posix.match("ab", 0);
        assertThat(m).as("POSIX (a|ab) on 'ab' should be [0,2)").isNotNull();
        assertThat(m.start(0)).isEqualTo(0);
        assertThat(m.end(0)).isEqualTo(2);
    }

    // ----------------- multi-state find (O(n) unanchored search) -----------------

    /**
     * The classic O(n²) hazard: a regex that never matches on a large haystack.
     * A naive outer-loop restart scans from every position, each walk reaching
     * end-of-input — O(n²). The multi-state search must stay a single
     * O(n × |states|) pass: 200 K chars in well under 1 s, not the &gt;30 s
     * of the quadratic scan.
     */
    @Test
    void unanchoredFindNoMatchOnLargeHaystackIsNotQuadratic() {
        CompiledRegex r = CompiledRegex.compile("[a-z]+b");
        StringBuilder sb = new StringBuilder(200_000);
        for (int i = 0; i < 200_000; i++) {
            sb.append('a');
        }
        String hs = sb.toString();

        long start = System.nanoTime();
        boolean found = r.find(hs);
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(found).as("regex should not match all-a haystack").isFalse();
        assertThat(ms).as("boolean find() should be O(n), not O(n²)").isLessThan(2_000L);

        // Extract path (find with from): the multi-state no-match pre-check
        // should short-circuit to null without the O(n²) outer-loop scan.
        long start2 = System.nanoTime();
        MatchResult m = r.match(hs, 0);
        long ms2 = (System.nanoTime() - start2) / 1_000_000;

        assertThat(m).as("extract should return null for no match").isNull();
        assertThat(ms2).as("extract no-match should be O(n), not O(n²)").isLessThan(2_000L);
    }

    /** The multi-state pre-check must not false-negative when a match does exist. */
    @Test
    void unanchoredFindMatchStillWorksAfterMultistateFix() {
        CompiledRegex r = CompiledRegex.compile("[a-z]+b");
        // Match buried deep in a large haystack.
        StringBuilder sb = new StringBuilder(100_000);
        for (int i = 0; i < 99_990; i++) {
            sb.append('a');
        }
        sb.append("aab");
        String hs = sb.toString();

        assertThat(r.find(hs)).isTrue();
        MatchResult m = r.match(hs, 0);
        assertThat(m).as("should find match at position 0").isNotNull();
        assertThat(m.start(0)).isEqualTo(0);
        assertThat(m.end(0)).isEqualTo(99_993); // all a's + "aab"
    }

    /** Non-fast-path regex (word boundary): multi-state pre-check should still apply. */
    @Test
    void wordBoundaryFindNoMatchOnLargeHaystackIsNotQuadratic() {
        CompiledRegex r = CompiledRegex.compile("\\bword\\b");
        StringBuilder sb = new StringBuilder(200_000);
        for (int i = 0; i < 200_000; i++) {
            sb.append('a');
        }
        String hs = sb.toString();

        long start = System.nanoTime();
        boolean found = r.find(hs);
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(found).isFalse();
        assertThat(ms).as("word-boundary find() should be O(n), not O(n²)").isLessThan(2_000L);
    }

    /** countMatches loop: each find() call after the last match must fast-fail. */
    @Test
    void countMatchesOnLargeNoMatchHaystackIsNotQuadratic() {
        CompiledRegex r = CompiledRegex.compile("[0-9]+");
        StringBuilder sb = new StringBuilder(200_000);
        for (int i = 0; i < 200_000; i++) {
            sb.append('a');
        }
        String hs = sb.toString();

        long start = System.nanoTime();
        long n = 0;
        int pos = 0;
        while (pos <= hs.length()) {
            MatchResult m = r.match(hs, pos);
            if (m == null) {
                break;
            }
            n++;
            pos = (m.end(0) <= m.start(0)) ? m.end(0) + 1 : m.end(0);
        }
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertThat(n).as("no digits in all-a haystack").isZero();
        assertThat(ms).as("count loop should be O(n), not O(n²)").isLessThan(2_000L);
    }
}
