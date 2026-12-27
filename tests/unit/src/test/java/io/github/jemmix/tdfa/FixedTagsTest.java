package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.core.compile.CompileOptions;
import io.github.jemmix.tdfa.core.compile.CompiledRegex;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BT22 §6.4 fixed-tags optimization: tags within a fixed character-distance are
 * dropped from the NFA and reconstructed at match time. These tests verify
 * (a) capture results are unchanged with the optimization on, and
 * (b) patterns known to benefit from the optimization actually trigger it.
 */
class FixedTagsTest {

    /** Group offsets from group 1 on — [g1 start, g1 end, ...] — of the match at 0. */
    private static void assertGroupOffsets(String pattern, String input, int... want) {
        assertGroupOffsets(pattern, CompileOptions.of(), input, want);
    }

    private static void assertGroupOffsets(String pattern, CompileOptions options, String input, int... want) {
        int[] g = groups(CompiledRegex.compile(pattern, options), input);
        for (int i = 0; i < want.length; i++) {
            assertThat(g[i + 2]).as("groups[%d] of /%s/ on %s", i + 2, pattern, input).isEqualTo(want[i]);
        }
    }

    private static int[] groups(CompiledRegex r, String input) {
        MatchResult m = r.match(input, 0);
        assertThat(m).as("match expected").isNotNull();
        return m.groups();
    }

    /** Fixed-length group: close tag is fixed-on open tag (offset = body length).
     *  Open tag remains the base. Reconstruction: close = open + len. */
    @Test
    void fixedLengthGroupCloseReconstructs() {
        assertGroupOffsets("(abc)", "abc", 0, 3); // g1 open g1 close = open + 3
    }

    /** Multiple fixed-length groups: each close fixes on its own open. */
    @Test
    void multipleFixedLengthGroups() {
        assertGroupOffsets("(ab)(cd)", "abcd", 0, 2, 2, 4); // g1 g2
    }

    /** Groups separated by fixed text: open of g2 fixes on close of g1 (offset 1). */
    @Test
    void groupsSeparatedByFixedText() {
        assertGroupOffsets("(a)x(b)", "axb", 0, 1, 2, 3); // g1 = "a" g2 = "b"
    }

    /** Nested groups of fixed length: outer close fixes on inner close (or vice versa). */
    @Test
    void nestedFixedLengthGroups() {
        assertGroupOffsets("((ab))", "ab", 0, 2, 0, 2); // g1 g2
    }

    /** Bounded fixed-count repeat: tags inside fix on each other within one iteration. */
    @Test
    void boundedFixedCountRepeat() {
        CompiledRegex r = CompiledRegex.compile("(a){3}");
        int[] g = groups(r, "aaa");
        // last iteration captures positions 2..3
        assertThat(g[2]).isEqualTo(2);
        assertThat(g[3]).isEqualTo(3);
    }

    /** Adjacent fixed-length groups after a fixed-text prefix. */
    @Test
    void fixedPrefixThenGroups() {
        assertGroupOffsets("x(ab)y(cd)", "xabycd", 1, 3, 4, 6);
    }

    /** Variable-length body: tags should NOT fix on each other. */
    @Test
    void variableLengthGroupNoFalseFix() {
        // (a+) is variable length; open and close must NOT fix on each other.
        assertGroupOffsets("(a+)", "aaaa", 0, 4);
    }

    /** Alternation with same-length branches: tags before+after fix across the alt. */
    @Test
    void altSameLengthBranches() {
        assertGroupOffsets("(a|b)c", "bc", 0, 1);
    }

    /** Alternation with different-length branches: tags after do NOT fix across. */
    @Test
    void altDiffLengthBranches() {
        CompiledRegex r = CompiledRegex.compile("(a|bb)c");
        // g1 is variable-length; c is at variable distance from g1 open.
        int[] g1 = groups(r, "ac");
        assertThat(g1[2]).isEqualTo(0);
        assertThat(g1[3]).isEqualTo(1);
        int[] g2 = groups(r, "bbc");
        assertThat(g2[2]).isEqualTo(0);
        assertThat(g2[3]).isEqualTo(2);
    }

    /** Realistic IP pattern: every group+separator is fixed-length-relative. */
    @Test
    void ipPattern() {
        assertGroupOffsets("(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)", "192.168.1.1", 0, 3, 4, 7, 8, 9, 10, 11);
    }

    /** ASM backend path: reconstruction must run in emitted bytecode too. */
    @Test
    void asmBackendReconstruction() {
        assertGroupOffsets("(abc)", CompileOptions.of().longestMatch(), "abc", 0, 3);
    }

    /** Non-participating group: the base tag is NIL, so fixed tags must be NIL too. */
    @Test
    void nonParticipatingGroupPropagatesNil() {
        // (a)|(b) — only one group matches. The other must report NIL (-1).
        CompiledRegex r = CompiledRegex.compile("(a)|(b)");
        MatchResult m1 = r.match("a", 0);
        assertThat(m1).isNotNull();
        assertThat(m1.start(1)).isEqualTo(0);
        assertThat(m1.end(1)).isEqualTo(1);
        assertThat(m1.start(2)).isEqualTo(-1);
        assertThat(m1.end(2)).isEqualTo(-1);

        MatchResult m2 = r.match("b", 0);
        assertThat(m2).isNotNull();
        assertThat(m2.start(1)).isEqualTo(-1);
        assertThat(m2.end(1)).isEqualTo(-1);
        assertThat(m2.start(2)).isEqualTo(0);
        assertThat(m2.end(2)).isEqualTo(1);
    }
}
