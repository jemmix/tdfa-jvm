package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static io.github.jemmix.tdfa.parity.Re2jOracle.assertSameCompileReject;
import static io.github.jemmix.tdfa.parity.Re2jOracle.assertSameCompileSuccess;
import static io.github.jemmix.tdfa.parity.Re2jOracle.assertSameFind;

/**
 * Parser-hardening parity: re2j arbitrates the exact semantics of the four
 * hardened areas —
 * 1. group-scoped inline flags (every ')' restores the flags saved at its
 *    '('; flag-only groups persist into the enclosing group),
 * 2. "missing argument to repetition operator" (quantifier at atom position),
 * 3. "invalid nested repetition operator" (quantifier after a quantifier —
 *    a*{2} must not silently parse as a* followed by literal "{2}"),
 * 4. repeat-count cap / ASCII-digit braces / group-name validity / hex
 *    overflow messages (clean errors, never a raw NumberFormatException
 *    or a silent Arabic-Indic-digit misparse).
 * All expectations verified against the vendored re2j oracle.
 *
 * <p>Jur twins: the scoped-flag semantics and most malformed rejections
 * are shared with the JDK; the documented divergences pin as such — the
 * JDK compiles quantifier-on-quantifier chains ({@code a*{2}},
 * {@code a{2}{3}}) and possessives, has no 1000 repeat cap, and rejects
 * the bare-brace spellings we read as literals plus digit-first group
 * names we accept.
 */
class ParserHardeningParityTest {
    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
    *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
    *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {
        // ---- 1. group-scoped inline flags ----
        {"scopedIInsideGroupFoldsOnlyGroup", "((?i)a)b", "Ab", "find", "-"}, // b NOT folded
        {"scopedIInsideGroupDoesNotFoldAfter", "((?i)a)b", "AB", "find", "-"}, // no match
        {"scopedIInNonCapturingGroup", "(?:(?i)a)b", "AB", "find", "-"},
        {"flagFormColonStillScopes", "(?i:a)b", "AB", "find", "-"},
        {"nestedThreeDeep", "(((?i)a))b", "AB", "find", "-"},
        {"flagOutsideGroupPersists", "(?i)(a)b", "AB", "find", "-"}, // set before group: applies after too
        {"negatedFlagInsideGroupRestores#1", "(?i)((?-i)a)b", "Ab", "find", "-"},
        {"negatedFlagInsideGroupRestores#2", "(?i)((?-i)a)b", "aB", "find", "-"}, // b still folded (outer i)
        {"scopedMultilineDollar#1", "((?m)a)b$", "ab\n", "find", "-"}, // $ absolute: no match
        {"scopedMultilineDollar#2", "(?m:(a)b)$", "ab\ncd", "find", "-"}, // $ line-flavored inside
        {"scopedDotall#1", "((?s).)x", "\nx", "find", "-"}, {"scopedDotall#2", "((?s)\\w)x", "\nx", "find", "-"}, // \w unaffected by s; \n can't match
        // ---- 2. missing argument to repetition operator ----
        {"leadingStarRejected", "*a", "", "reject", "-"}, {"leadingPlusRejected", "+a", "", "reject", "-"},
        {"leadingQuestionRejected", "?a", "", "reject", "-"}, {"afterOpenParenRejected", "(+a)", "", "reject", "-"},
        {"afterAltRejected", "a|*b", "", "reject", "-"}, {"leadingBraceQuantRejected", "{2}a", "", "reject", "-"},
        {"invalidBraceStaysLiteral#1", "a{,2}", "a{,2}", "find", "-"}, // not a quantifier: literal
        {"invalidBraceStaysLiteral#2", "a{", "a{", "find", "-"},
        {"emptyGroupStillQuantifiable#1", "()*", "", "find", "-"},
        {"emptyGroupStillQuantifiable#2", "(?:)*", "", "find", "-"},
        // ---- 3. invalid nested repetition operator ----
        {"doubleStarRejected", "a**", "", "reject", "-"}, {"starBraceRejectedNotLiteral", "a*{2}", "", "reject", "-"},
        {"braceBraceRejected", "a{2}{3}", "", "reject", "-"}, {"possessivePlusRejected", "a*+", "", "reject", "-"},
        {"doublePossessiveRejected", "a++", "", "reject", "-"}, {"tripleQuestionRejected", "a???", "", "reject", "-"},
        {"quantThenStarRejected", "a?*", "", "reject", "-"}, {"lazyStillLegal#1", "ab??", "ab", "find", "-"},
        {"lazyStillLegal#2", "a{2,4}?", "aaaa", "find", "-"},
        // ---- 4. repeat-count cap, digit/brace/named-capture/hex hygiene ----
        {"repeatCapAt1000Accepted", "a{1000}", "", "ok", "-"},
        {"repeatCapOpenUpperAccepted", "a{1000,}", "", "ok", "-"},
        {"repeatCap1001Rejected", "a{1001}", "", "reject", "-"},
        {"repeatCapMaxRejected", "a{0,1001}", "", "reject", "-"},
        {"repeatOverflowTextRejected", "a{2147483648}", "", "reject", "-"},
        // re2j: {٥} is not a quantifier (ASCII digits only) — matches literally
        {"nonAsciiDigitsAreLiteral#1", "a{٥}", "a{٥}", "find", "-"},
        {"nonAsciiDigitsAreLiteral#2", "a{٥}", "aaaaa", "find", "-"},
        {"groupNameSpaceRejected", "(?<a b>x)", "", "reject", "-"},
        {"groupNameDashRejected", "(?<a-b>x)", "", "reject", "-"},
        {"groupNameEmptyRejected", "(?<>x)", "", "reject", "-"},
        {"groupNameDigitFirstAccepted", "(?<1a>x)y", "xy", "find", "-"},
        {"hexAboveCodepointRejected", "\\x{110000}", "", "reject", "-"},
        {"hexOverflowRejected", "\\x{1100000}", "", "reject", "-"},
        {"hexMaxCodepointAccepted", "\\x{10FFFF}", "", "ok", "-"},};

    /** Every {@link #CELLS} row pinned on the re2j lane, each on both engine factories. */
    static Stream<Arguments> re2jCells() {
        return ParityCells.grid(CELLS, false);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("re2jCells")
    void re2jLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        ParityCells.check(false, kind, pattern, input, factory);
    }

    // ---- 5. deep nesting: the iterative parser accepts what re2j accepts ----
    // (re2j's own parser is iterative and applies no nesting cap; so does
    // ours — depth is bounded only by the compile RAM budget)

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void deepNonCapturingNestingParity(RegexEngineFactory factory) {
        int depth = 1000;
        assertSameFind("(?:".repeat(depth) + "a" + ")".repeat(depth), "a", factory);
        assertSameFind("(?:".repeat(depth) + "a" + ")".repeat(depth) + "b", "b", factory);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void deepCapturingNestingAllGroupSpansParity(RegexEngineFactory factory) {
        // assertSameFind compares the FULL capture array — all 400 group spans
        // must agree with the oracle, proving tag numbering survived the
        // explicit-stack rewrite (open-paren order) at depth
        int depth = 400;
        assertSameFind("(".repeat(depth) + "a" + ")".repeat(depth), "a", factory);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void deepNestingWithQuantifiersParity(RegexEngineFactory factory) {
        assertSameFind("(?:" + "(".repeat(300) + "a" + ")".repeat(300) + ")+", "aaa", factory);
    }

    /** Jur twin: shared rejections/semantics + the documented divergences. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void jurTwin(RegexEngineFactory factory) {
        // scoped inline flags: the JDK restores at ')' exactly the same way
        JurOracle.assertSameFind("((?i)a)b", "Ab", factory); // b NOT folded
        JurOracle.assertSameFind("((?i)a)b", "AB", factory); // no match
        JurOracle.assertSameFind("(?:(?i)a)b", "AB", factory);
        JurOracle.assertSameFind("(?i:a)b", "AB", factory);
        JurOracle.assertSameFind("(((?i)a))b", "AB", factory);
        JurOracle.assertSameFind("(?i)(a)b", "AB", factory); // set before group: applies after too
        JurOracle.assertSameFind("(?i)((?-i)a)b", "Ab", factory);
        JurOracle.assertSameFind("(?i)((?-i)a)b", "aB", factory); // b still folded (outer i)
        JurOracle.assertSameFind("((?m)a)b$", "ab\n", factory); // $ absolute: no match
        JurOracle.assertSameFind("(?m:(a)b)$", "ab\ncd", factory); // $ line-flavored inside
        JurOracle.assertSameFind("((?s).)x", "\nx", factory);
        JurOracle.assertSameFind("((?s)\\w)x", "\nx", factory); // \w unaffected by s
        // missing argument to repetition: shared rejections
        JurOracle.assertSameCompileReject("*a", factory);
        JurOracle.assertSameCompileReject("+a", factory);
        JurOracle.assertSameCompileReject("?a", factory);
        JurOracle.assertSameCompileReject("(+a)", factory);
        JurOracle.assertSameCompileReject("a|*b", factory);
        // java's brace grammar: a quantifier-shaped brace with nothing to
        // repeat quantifies the empty atom, and any other brace is an error
        JurOracle.assertSameFind("{2}a", "a", factory);
        JurOracle.assertSameCompileReject("a{", factory);
        JurOracle.assertSameCompileReject(".{}", factory);
        JurOracle.assertSameCompileReject(".{x}", factory);
        JurOracle.assertSameCompileReject("a{^InGreek}", factory);
        JurOracle.assertSameCompileReject("(?x)+", factory); // a quantifier after a flags-only group
        JurOracle.assertSameCompileReject("a{2}?+", factory); // lazy, then a dangling '+'
        JurOracle.assertSameFind("()*", "", factory);
        JurOracle.assertSameFind("(?:)*", "", factory);
        // nested repetition: shared rejections + the JDK-side chains
        JurOracle.assertSameCompileReject("a**", factory);
        JurOracle.assertSameCompileReject("a???", factory);
        JurOracle.assertSameCompileReject("a?*", factory);
        // java's stacked quantifier: the second closure quantifies an EMPTY
        // atom (a{2}{3} is a{2}(?:){3}, which matches "aa")
        JurOracle.assertSameFind("a*{2}", "aa", factory);
        JurOracle.assertSameFind("a{2}{3}", "aa", factory);
        JurOracle.assertSameFind("a{2}{3}", "aaaaaa", factory);
        JurOracle.assertSameCompileReject("a{2}{x}", factory);
        JurOracle.assertSameCompileReject("{2&}", factory);
        JurOracle.assertSameCompileReject("[˜\\H +F&&]", factory); // java's bad-intersection shape
        JurOracle.assertSameFind("[a&&b]", "b", factory);
        JurOracle.assertSameFind("[]-x]", "a", factory); // the leading ']' opens a range
        JurOracle.assertSameFind("ab??", "ab", factory);
        JurOracle.assertSameFind("a{2,4}?", "aaaa", factory);
        // repeat-cap: our 1000 budget vs the JDK's none
        JurOracle.assertSameCompileSuccess("a{1000}", factory);
        JurOracle.assertSameCompileSuccess("a{1000,}", factory);
        JurOracle.assertDivergentReject("a{1001}", factory); // budget cap: JDK compiles
        JurOracle.assertDivergentReject("a{0,1001}", factory);
        JurOracle.assertSameCompileReject("a{2147483648}", factory); // int overflow: both reject
        JurOracle.assertSameCompileReject("a{٥}", factory); // non-ASCII digits: not a quantifier, an error
        // group-name validity: shared rejections + our digit-first extension
        JurOracle.assertSameCompileReject("(?<a b>x)", factory);
        JurOracle.assertSameCompileReject("(?<a-b>x)", factory);
        JurOracle.assertSameCompileReject("(?<>x)", factory);
        JurOracle.assertDivergentAccept("(?<1a>x)", factory); // JDK requires letter-first
        // hex hygiene: shared
        JurOracle.assertSameCompileReject("\\x{110000}", factory);
        JurOracle.assertSameCompileReject("\\x{1100000}", factory);
        JurOracle.assertSameCompileSuccess("\\x{10FFFF}", factory);
        // deep nesting stays RE2-lane-pinned: the JDK's recursive parser
        // overflows its thread stack at a few hundred groups (it converts
        // the StackOverflowError to a PatternSyntaxException — observed on
        // CI runners), so depth is environment-dependent, not an oracle cell
    }
}
