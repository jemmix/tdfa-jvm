package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * Escape sequence parity: control chars, octal, hex, \C, \Q...\E, special chars.
 *
 * <p>Jur twin below — the standard escapes, hex and quoting translate
 * whole; {\v}'s tested cell agrees though the JDK's {@code \v} is the
 * broader vertical-whitespace class (a semantic divergence outside this
 * cell); the escape-rejection roster splits three ways: shared malformed
 * spellings ({@code \E}, {@code \K}, {@code \C}, hex errors), JDK-only
 * syntax we reject (bare backrefs; {@code \R}/{@code \e} landed with
 * the ESCAPES_RE2 axis), and our
 * re2j-lineage octal reading the JDK (26+) rejects ({@code \0}).
 */
class EscapeParityTest {

    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
     *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
     *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"newline", "\\n", "\n", "find"}, {"tab", "\\t", "\t", "find"},
        {"carriageReturn", "\\r", "\r", "find"}, {"formFeed", "\\f", "\f", "find"}, {"alarm", "\\a", "\u0007", "find"},
        {"verticalTab", "\\v", "\u000B", "find"}, // shared cell; JDK \v = vertical whitespace class
        {"backslash", "\\\\", "\\", "find"}, {"hexEscape", "\\x41", "A", "find"}, {"hexBraced", "\\x{41}", "A", "find"},
        {"hexBracedUnicode", "\\x{3B1}", "\u03B1", "find"}, {"octalTwoDigit", "\\12", "\n", "find", "divReject"},
        {"octalThreeDigit", "\\101", "A", "find", "divReject"}, {"escapeDot", "\\.", ".", "find"},
        {"escapeStar", "\\*", "*", "find"}, {"escapePlus", "\\+", "+", "find"}, {"escapeQuestion", "\\?", "?", "find"},
        {"escapeParen", "\\(\\)", "()", "find"}, {"escapeBracket", "\\[", "[", "find"},
        {"escapeBrace", "\\{", "{", "find"}, {"escapePipe", "\\|", "|", "find"}, {"escapeDollar", "\\$", "$", "find"},
        {"escapeCaret", "\\^", "^", "find"}, {"cEscape", "\\C", "", "reject"},
        {"quoteLiteral", "\\Qa.b*c\\E", "a.b*c", "find"}, {"quoteLiteralNoClose", "\\Qabc", "abc", "find"},
        {"quoteLiteralPartial", "x\\Qa.b\\Ey", "xa.by", "find"},
        {"quoteLiteralWithSpecial", "\\Q[()]\\E", "[()]", "find"}, {"octalOneDigit", "\\1", "", "reject", "divReject"}, // bare backref, no groups
        // ---- Edge cases ----
        {"octalNull", "\\0", "\u0000", "find", "reject"}, {"octalLeadingZero", "\\012", "\n", "find"},
        {"hexEmpty", "\\x{}", "", "reject"}, {"hexNoDigits", "\\x", "", "reject"},
        {"hexOverflow", "\\x{FFFFFFFF}", "", "reject"}, {"quoteEmpty", "\\Q\\E", "", "find"},
        {"quoteFollowedByQuote", "\\Qa\\E\\Qb\\E", "ab", "find"},
        // ---- Unknown alphanumeric escape rejection (re2j rejects) ----
        {"standaloneERejects", "\\E", "", "reject"}, {"escapeKRejects", "\\K", "", "reject"},
        {"escapeRRejects", "\\R", "", "reject", "-"}, {"escapeERejects", "\\e", "", "reject", "-"},
        // ---- jur-lane-only cells ----
        /** Jur twin: the translatable cells + the documented escape divergences. */
        // \R / \e landed with the ESCAPES_RE2 axis: full parity with the
        // JDK's readings (any-linebreak / ESC), and bare \0 rejects on the
        // jur lane exactly like the JDK 26+ parser
        {"escapeRRejects+jur", "\\R", "a\r\nb", "-", "find"}, {"escapeRRejects+jur", "\\R", "\u0085", "-", "find"},
        {"escapeERejects+jur", "\\e", "\u001B", "-", "find"},};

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
}