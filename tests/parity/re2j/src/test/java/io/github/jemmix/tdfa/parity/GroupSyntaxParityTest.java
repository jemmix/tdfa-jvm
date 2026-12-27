package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static io.github.jemmix.tdfa.parity.Re2jOracle.re2jFind;
import static io.github.jemmix.tdfa.parity.Re2jOracle.tdfaFind;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Group syntax parity: non-capturing, named groups, atomic groups,
 * lookarounds, possessive quantifiers, nested captures.
 *
 * Some constructs are not in re2j either (lookarounds, backreferences,
 * possessive) — those are marked RE2J_MISSING.
 * Named groups are in re2j but not in our impl — marked TDFA_MISSING.
 *
 * <p>Jur twins: plain/angle-named groups and captures translate whole
 * ({@code namedGroupQuery} vs the live JDK included); the RE2-lineage
 * spellings {@code (?P<name>...)} and digit-first group names are
 * divergent-accepts (the JDK rejects them); the lookaround/atomic/
 * possessive/backref rejections are divergent-rejects (the JDK compiles
 * them — our DFA discipline rejects).
 */
class GroupSyntaxParityTest {
    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
    *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
    *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"nonCapturingGroup", "(?:abc)", "abc", "find"},
        {"nonCapturingWithQuantifier", "(?:ab)+", "ababab", "find"}, {"capturingGroup", "(abc)", "abc", "find"},
        // ---- Named groups ----
        {"namedGroupPStyle", "(?P<word>\\w+)", "hello", "find", "divAccept"},
        {"namedGroupAngleStyle", "(?<word>\\w+)", "hello", "find"}, // angle-named: JDK spelling
        {"namedGroupDuplicateRejects", "(?P<x>a)(?P<x>b)", "", "reject", "-"},
        {"namedGroupNonParticipating", "(?<x>a)|(?<x>b)", "", "reject", "-"},
        // ---- DFA-incompatible group syntax (both re2j and TDFA reject) ----
        {"lookaheadRejects", "(?=abc)abc", "", "reject", "divReject"},
        {"negativeLookaheadRejects", "a(?!b)c", "", "reject", "divReject"},
        {"lookbehindRejects", "(?<=a)b", "", "reject", "divReject"},
        {"negativeLookbehindRejects", "(?<!a)b", "", "reject", "divReject"},
        {"atomicGroupRejects", "(?>a+)", "", "reject", "-"}, {"possessiveStarRejects", "a*+", "", "reject", "-"},
        {"backreferenceRejects", "(a)\\1", "", "reject", "divReject"},
        // ---- jur-lane-only cells ----
        /** Jur twin: the translatable group cases against the live java.util.regex oracle. */
        {"jurTwinTranslatableCases#1", "(a)(b)(c)", "abc", "-", "find"},
        {"jurTwinTranslatableCases#2", "(a(b)c)", "abc", "-", "find"},
        {"jurTwinTranslatableCases#3", "(a|b)*c", "ababc", "-", "find"},
        {"jurTwinTranslatableCases#4", "(\\w)(\\w)", "ab", "-", "find"},
        {"jurTwinTranslatableCases#5", "(cat|dog|bird)", "dog", "-", "find"},
        {"jurTwinTranslatableCases#6", "((a)(b))*", "abab", "-", "find"},
        {"jurTwinTranslatableCases#7", "(a(b(c)d)e)", "abcde", "-", "find"},
        {"jurTwinTranslatableCases#8", "(a)|(b)", "b", "-", "find"},
        {"jurTwinTranslatableCases#9", "(a)(?<x>b)(c)", "abc", "-", "find"},
        {"jurTwinTranslatableCases#10", "(?<x>a)(?<x>b)", "", "-", "reject"}, // duplicate names: both reject
        {"jurTwinTranslatableCases#11", "(?<g>a|b)*c", "ababc", "-", "find"},
        {"jurTwinTranslatableCases#12", "(a(?<inner>b)c)", "abc", "-", "find"},
        {"jurTwinTranslatableCases#13", "(a)(?P<x>b)(c)", "", "-", "divAccept"},
        {"jurTwinTranslatableCases#14", "(?P<g>a|b)*c", "", "-", "divAccept"},
        {"jurTwinTranslatableCases#15", "(a(?P<inner>b)c)", "", "-", "divAccept"},};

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

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void multipleGroups(RegexEngineFactory factory) {
        int[] r = re2jFind("(a)(b)(c)", "abc");
        int[] t = tdfaFind("(a)(b)(c)", "abc", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void nestedGroups(RegexEngineFactory factory) {
        int[] r = re2jFind("(a(b)c)", "abc");
        int[] t = tdfaFind("(a(b)c)", "abc", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void groupUnderStar(RegexEngineFactory factory) {
        int[] r = re2jFind("(a|b)*c", "ababc");
        int[] t = tdfaFind("(a|b)*c", "ababc", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void repeatedGroupCapture(RegexEngineFactory factory) {
        int[] r = re2jFind("(\\w)(\\w)", "ab");
        int[] t = tdfaFind("(\\w)(\\w)", "ab", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void groupWithAlternation(RegexEngineFactory factory) {
        int[] r = re2jFind("(cat|dog|bird)", "dog");
        int[] t = tdfaFind("(cat|dog|bird)", "dog", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void nestedCaptureUnderRepetition(RegexEngineFactory factory) {
        int[] r = re2jFind("((a)(b))*", "abab");
        int[] t = tdfaFind("((a)(b))*", "abab", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void deeplyNestedGroups(RegexEngineFactory factory) {
        int[] r = re2jFind("(a(b(c)d)e)", "abcde");
        int[] t = tdfaFind("(a(b(c)d)e)", "abcde", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void alternationWithGroups(RegexEngineFactory factory) {
        int[] r = re2jFind("(a)|(b)", "b");
        int[] t = tdfaFind("(a)|(b)", "b", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void nonParticipatingGroup(RegexEngineFactory factory) {
        int[] r = re2jFind("(a)|(b)", "b");
        int[] t = tdfaFind("(a)|(b)", "b", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void namedGroupWithOtherGroups(RegexEngineFactory factory) {
        int[] r = re2jFind("(a)(?P<x>b)(c)", "abc");
        int[] t = tdfaFind("(a)(?P<x>b)(c)", "abc", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void namedGroupQuery(RegexEngineFactory factory) {
        var r = com.google.re2j.Pattern.compile("(?<word>\\w+)").matcher("hello");
        var t = io.github.jemmix.tdfa.Pattern.compile("(?<word>\\w+)", 0, factory).matcher("hello");
        r.find();
        t.find();
        assertThat(t.group("word")).isEqualTo(r.group("word"));
        assertThat(t.start("word")).isEqualTo(r.start("word"));
        assertThat(t.end("word")).isEqualTo(r.end("word"));
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void namedGroupMixedWithNumbered(RegexEngineFactory factory) {
        var r = com.google.re2j.Pattern.compile("(a)(?P<x>b)(c)").matcher("abc");
        var t = io.github.jemmix.tdfa.Pattern.compile("(a)(?P<x>b)(c)", 0, factory).matcher("abc");
        r.find();
        t.find();
        assertThat(t.group("x")).isEqualTo(r.group("x"));
        assertThat(t.group(1)).isEqualTo(r.group(1));
        assertThat(t.group(3)).isEqualTo(r.group(3));
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void namedGroupsMap(RegexEngineFactory factory) {
        var rp = com.google.re2j.Pattern.compile("(?<a>x)(?<b>y)");
        var tp = io.github.jemmix.tdfa.Pattern.compile("(?<a>x)(?<b>y)", 0, factory);
        assertThat(tp.namedGroups()).isEqualTo(rp.namedGroups());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void namedGroupUnderStar(RegexEngineFactory factory) {
        int[] r = re2jFind("(?P<g>a|b)*c", "ababc");
        int[] t = tdfaFind("(?P<g>a|b)*c", "ababc", factory);
        assertThat(t).isEqualTo(r);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void namedGroupNested(RegexEngineFactory factory) {
        int[] r = re2jFind("(a(?P<inner>b)c)", "abc");
        int[] t = tdfaFind("(a(?P<inner>b)c)", "abc", factory);
        assertThat(t).isEqualTo(r);
    }

    /** Jur twin of the named-group query: group/start/end by name vs the live JDK. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void jurTwinNamedGroupQuery(RegexEngineFactory factory) {
        var t = io.github.jemmix.tdfa.Pattern.compile("(?<word>\\w+)", 0, factory).matcher("hello");
        var r = java.util.regex.Pattern.compile("(?<word>\\w+)").matcher("hello");
        r.find();
        t.find();
        assertThat(t.group("word")).isEqualTo(r.group("word"));
        assertThat(t.start("word")).isEqualTo(r.start("word"));
        assertThat(t.end("word")).isEqualTo(r.end("word"));
        var t2 = io.github.jemmix.tdfa.Pattern.compile("(a)(?<x>b)(c)", 0, factory).matcher("abc");
        var r2 = java.util.regex.Pattern.compile("(a)(?<x>b)(c)").matcher("abc");
        r2.find();
        t2.find();
        assertThat(t2.group("x")).isEqualTo(r2.group("x"));
        assertThat(t2.group(1)).isEqualTo(r2.group(1));
        assertThat(t2.group(3)).isEqualTo(r2.group(3));
        // (the JDK's namedGroups() accessor is not public API — the
        // facade-vs-re2j namedGroupsMap test above stays the map pin)
    }
}
