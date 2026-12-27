package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * Shorthand class parity: \d \D \w \W \s \S inside and outside character classes,
 * as atoms and under quantifiers.
 *
 * <p>Jur twin below — the whole suite translates: the JDK's bare
 * {@code \d \w \s} defaults are ASCII exactly like the JUR lane's (the
 * {@code (?u)} divergences live in UnicodeBoundaryParityTest).
 */
class ShorthandParityTest {

    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
     *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
     *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"digitAtom", "\\d", "5", "find"}, {"digitNoMatch", "\\d", "x", "find"},
        {"notDigitAtom", "\\D", "x", "find"}, {"notDigitNoMatch", "\\D", "5", "find"}, {"wordAtom", "\\w", "a", "find"},
        {"wordUnderscore", "\\w", "_", "find"}, {"wordNoMatch", "\\w", "!", "find"},
        {"notWordAtom", "\\W", "!", "find"}, {"spaceAtom", "\\s", " ", "find"}, {"spaceTab", "\\s", "\t", "find"},
        {"spaceNewline", "\\s", "\n", "find"}, {"notSpaceAtom", "\\S", "x", "find"},
        {"digitInClass", "[\\d]", "7", "find"}, {"wordInClass", "[\\w]", "z", "find"},
        {"spaceInClass", "[\\s]", "\t", "find"}, {"mixedClassWithShorthand", "[\\w\\s]", " ", "find"},
        {"mixedClassDigitWord", "[\\d\\w]", "a", "find"}, {"negatedClassWithShorthand", "[^\\d]", "a", "find"},
        {"digitPlus", "\\d+", "12345", "find"}, {"wordStar", "\\w*", "hello_world", "find"},
        {"spacePlus", "\\s+", "   ", "find"}, {"findAllDigits", "\\d", "a1b2c3", "all"},
        {"findAllWords", "\\w+", "hello world foo", "all"},
        {"complexPattern", "(\\w+)@(\\w+)\\.(\\w+)", "user@host.com", "find"},
        {"ipPattern", "(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)", "192.168.1.1", "find"},
        // ---- Full whitespace coverage ----
        {"spaceCarriageReturn", "\\s", "\r", "find"}, {"spaceFormFeed", "\\s", "\f", "find"},
        {"spaceVerticalTab", "\\s", "\u000B", "find"},
        // ---- Non-ASCII divergence checks (re2j \w \d are ASCII-only) ----
        {"wordNonAsciiLetter", "\\w", "\u00E9", "find"}, // é: ASCII \w in both lanes
        {"wordNonAsciiDigit", "\\w", "\u0660", "find"}, // Arabic-Indic zero
        {"digitNonAscii", "\\d", "\u0660", "find"}, {"notWordNonAscii", "\\W", "\u00E9", "find"},
        // ---- Unicode whitespace divergence check ----
        // re2j \s is ASCII-only: [\t\n\f\r ] — Unicode whitespace like
        // U+00A0, U+2028 etc. should NOT match \s in either engine.
        {"spaceNbsp", "\\s", "\u00A0", "find"}, {"spaceLineSep", "\\s", "\u2028", "find"},
        {"spaceParaSep", "\\s", "\u2029", "find"}, {"spaceNextLine", "\\s", "\u0085", "find"},
        {"spaceBom", "\\s", "\uFEFF", "find"},
        /** Jur twin: the whole suite against the live java.util.regex oracle. */
    };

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