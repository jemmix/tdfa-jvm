package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * Anchor parity: ^ $ \A \z \b \B, multiline behavior.
 *
 * <p>Jur twin below: every case in this suite translates, so the default
 * (JUR) lane is pinned against the live {@code java.util.regex} oracle on
 * the same cases (WBS item 7).
 */
class AnchorParityTest {

    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
     *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
     *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"startAnchor", "^abc", "abc", "find"},
        {"startAnchorNoMatch", "^abc", "xabc", "find"}, {"endAnchor", "abc$", "abc", "find"},
        {"endAnchorNoMatch", "abc$", "abcd", "find"}, {"bothAnchors", "^abc$", "abc", "find"},
        {"bothAnchorsNoMatch", "^abc$", "abcd", "find"}, {"startAnchorLiteral", "\\Aabc", "abc", "find"},
        {"endAnchorLiteral", "abc\\z", "abc", "find"}, {"startAnchorInGroup", "(^abc)", "abc", "find"},
        {"anchorUnderStar", "(^)?abc", "abc", "find"}, {"wordBoundary", "\\bword\\b", "a word here", "find"},
        {"wordBoundaryStart", "\\bword", "word here", "find"}, {"wordBoundaryEnd", "word\\b", "the word", "find"},
        {"wordBoundaryNoMatch", "\\bword\\b", "xwordx", "find"}, {"noWordBoundary", "\\Bword", "xword", "find"},
        {"noWordBoundaryNoMatch", "\\Bword", " word", "find"}, {"findAllAnchored", "^a", "aaa", "all"},
        {"multilineStartAnchor", "(?m)^abc", "def\nabc", "find"},
        {"multilineEndAnchor", "(?m)abc$", "abc\ndef", "find"},
        {"multilineMultipleLines", "(?m)^.", "ab\ncd\nef", "all"},
        {"multilineEndAnchorNewline", "(?m)abc$", "abc\ndef", "find", "-"},
        // ---- Edge cases ----
        {"dollarBeforeTrailingNewline", "abc$", "abc\n", "find"},
        {"dollarBeforeTrailingNewlineNone", "abc$", "abc", "find"}, {"multilineCRLF", "(?m)^abc", "def\r\nabc", "find"},
        {"multilineCRLFEnd", "(?m)abc$", "abc\r\ndef", "find"},
        {"anchoredAUnaffectedByMultiline", "(?m)\\Aabc", "def\nabc", "find"},
        {"anchoredZUnaffectedByMultiline", "(?m)abc\\z", "abc\ndef", "find"},
        {"findAllMultilineLines", "(?m)^\\w+", "ab\ncd\nef", "all"},
        // ---- \A/\z positive matches under (?m) ----
        {"multilineAnchoredAMatches", "(?m)\\Aabc", "abc", "find"},
        {"multilineAnchoredZMatches", "(?m)abc\\z", "abc", "find"},
        {"multilineAnchoredASingleLine", "(?m)\\Aabc", "abc\ndef", "find"},
        {"multilineAnchoredZSingleLine", "(?m)abc\\z", "def\nabc", "find"},
        // ---- Anchor-only patterns ----
        {"emptyStringMatch", "^$", "", "find"}, {"absoluteAnchorsEmpty", "\\A\\z", "", "find"},
        {"absoluteAnchorsNonEmpty", "\\A\\z", "a", "find"}, {"startEndAnchorOnNewline", "^$", "\n", "find"},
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