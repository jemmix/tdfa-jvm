package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static io.github.jemmix.tdfa.parity.Re2jOracle.assertSameFind;

/**
 * Character class parity: [abc], [a-z], [^...], POSIX classes, Unicode \p{},
 * shorthand \d\w\s inside classes, leading-] edge cases.
 *
 * <p>Jur twin below — classes, ranges, negation, Unicode general
 * categories and edges translate whole. RE2-lane-pinned (documented
 * divergences, no jur comparison): the POSIX bracket spellings
 * {@code [[:alpha:]]} (the JDK parses them as a plain class + literal
 * tail, not a POSIX class), the bare Unicode script names
 * {@code \p{Greek}}/{@code \p{Latin}}/... (the JDK needs
 * {@code \p{IsGreek}}), {@code \p{Any}} and {@code \p{^Nd}} (RE2-lineage
 * spellings the JDK rejects — pinned as divergent-accept).
 */
class CharClassParityTest {
    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
    *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
    *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"basicClass", "[abc]", "a", "find"}, {"basicClass2", "[abc]", "d", "find"},
        {"classRange", "[a-z]", "f", "find"}, {"classRangeUpper", "[A-Z]", "G", "find"},
        {"negatedClass", "[^abc]", "d", "find"}, {"negatedClassNoMatch", "[^abc]", "a", "find"},
        {"negatedClassRange", "[^0-9]", "x", "find"}, {"classWithDigit", "[\\d]", "5", "find"},
        {"classWithWord", "[\\w]", "_", "find"}, {"classWithSpace", "[\\s]", " ", "find"},
        {"classMultipleRanges", "[a-zA-Z0-9_]", "Z", "find"}, {"leadingCloseBracket", "[]]", "]", "find"},
        {"leadingCloseBracketWithChars", "[]a]", "]", "find"}, {"leadingCloseBracketNegated", "[^]]", "a", "find"},
        {"posixAlpha", "[[:alpha:]]", "g", "find", "-"}, {"posixDigit", "[[:digit:]]", "7", "find", "-"},
        {"posixDigitNoMatch", "[[:digit:]]", "x", "find", "-"}, {"posixSpace", "[[:space:]]", "\t", "find", "-"},
        {"posixSpaceV", "[[:space:]]", "\u000B", "find", "-"}, {"posixUpper", "[[:upper:]]", "H", "find", "-"},
        {"posixLower", "[[:lower:]]", "h", "find", "-"}, {"posixAlnum", "[[:alnum:]]", "9", "find", "-"},
        {"posixPunct", "[[:punct:]]", "!", "find", "-"}, {"posixXdigit", "[[:xdigit:]]", "f", "find", "-"},
        {"posixBlank", "[[:blank:]]", "\t", "find", "-"}, {"posixCntrl", "[[:cntrl:]]", "\u0001", "find", "-"},
        {"posixGraph", "[[:graph:]]", "A", "find", "-"}, {"posixPrint", "[[:print:]]", " ", "find", "-"},
        {"unicodeCategoryL", "\\p{L}", "A", "find"}, {"unicodeCategoryLu", "\\p{Lu}", "A", "find"},
        {"unicodeCategoryLl", "\\p{Ll}", "a", "find"}, {"unicodeCategoryNd", "\\p{Nd}", "5", "find"},
        {"unicodeScriptGreek", "\\p{Greek}", "\u03B1", "find", "divAccept"}, {"unicodeNegated", "\\P{Nd}", "x", "find"},
        {"unicodeSingleLetter", "\\pL", "A", "find"}, {"unicodeAny", "\\p{Any}", "x", "find", "divAccept"},
        {"negatedClassWithInput", "[^a-z]", "A", "find"}, {"negatedWithSpecial", "[^.]", "x", "find"},
        {"classWithDashAtEnd", "[a-]", "-", "find"}, {"classWithDashAtStart", "[-a]", "-", "find"},
        {"findAllWithClass", "[aeiou]", "hello world", "all"}, {"findAllNegated", "[^aeiou ]", "hello world", "all"},
        // ---- POSIX classes: ascii/word + [:^name:] negation ----
        {"posixAscii", "[[:ascii:]]", "A", "find", "-"}, {"posixAsciiNoMatch", "[[:ascii:]]", "\u00E9", "find", "-"},
        {"posixWord", "[[:word:]]", "_", "find", "-"}, {"posixWordNoMatch", "[[:word:]]", "!", "find", "-"},
        {"posixNegatedAlpha", "[[:^alpha:]]", "5", "find", "-"},
        {"posixNegatedAlphaMatch", "[[:^alpha:]]", "A", "find", "-"},
        {"posixNegatedDigit", "[[:^digit:]]", "x", "find", "-"},
        {"posixNegatedDigitNoMatch", "[[:^digit:]]", "5", "find", "-"},
        {"posixNegatedSpace", "[[:^space:]]", "x", "find", "-"},
        {"posixNegatedUpper", "[[:^upper:]]", "a", "find", "-"},
        {"posixNegatedLower", "[[:^lower:]]", "A", "find", "-"},
        {"posixNegatedCntrl", "[[:^cntrl:]]", "A", "find", "-"},
        {"posixNegatedPunct", "[[:^punct:]]", "A", "find", "-"},
        {"posixNegatedXdigit", "[[:^xdigit:]]", "z", "find", "-"},
        {"posixNegatedBlank", "[[:^blank:]]", "x", "find", "-"},
        {"posixNegatedGraph", "[[:^graph:]]", " ", "find", "-"},
        {"posixNegatedPrint", "[[:^print:]]", "\u0001", "find", "-"},
        {"posixNegatedAlnum", "[[:^alnum:]]", "!", "find", "-"},
        {"posixNegatedAscii", "[[:^ascii:]]", "\u00E9", "find", "-"},
        {"posixNegatedAsciiMatch", "[[:^ascii:]]", "A", "find", "-"},
        {"posixNegatedWord", "[[:^word:]]", "!", "find", "-"},
        {"posixNegatedWordMatch", "[[:^word:]]", "_", "find", "-"},
        // ---- Unicode general categories ----
        {"unicodeN", "\\p{N}", "5", "find"}, {"unicodeNl", "\\p{Nl}", "\u2160", "find"}, // Roman numeral I
        {"unicodeNo", "\\p{No}", "\u00BD", "find"}, // ½
        {"unicodeM", "\\p{M}", "\u0300", "find"}, // combining grave
        {"unicodeMn", "\\p{Mn}", "\u0300", "find"}, {"unicodeS", "\\p{S}", "+", "find"},
        {"unicodeSm", "\\p{Sm}", "+", "find"}, {"unicodeSc", "\\p{Sc}", "$", "find"},
        {"unicodeSk", "\\p{Sk}", "\u005E", "find"}, // circumflex
        {"unicodeP", "\\p{P}", ".", "find"}, {"unicodePd", "\\p{Pd}", "-", "find"}, // dash punctuation
        {"unicodePc", "\\p{Pc}", "_", "find"}, // connector punctuation
        {"unicodeZ", "\\p{Z}", " ", "find"}, {"unicodeZs", "\\p{Zs}", " ", "find"},
        {"unicodeC", "\\p{C}", "\u0000", "find"}, {"unicodeCf", "\\p{Cf}", "\u200B", "find"}, // zero-width space
        {"unicodeCc", "\\p{Cc}", "\u0001", "find"},
        // ---- Unicode scripts ----
        {"unicodeScriptLatin", "\\p{Latin}", "A", "find", "divAccept"},
        {"unicodeScriptCyrillic", "\\p{Cyrillic}", "\u0410", "find", "divAccept"},
        {"unicodeScriptHan", "\\p{Han}", "\u4E00", "find", "divAccept"},
        {"unicodeScriptHiragana", "\\p{Hiragana}", "\u3042", "find", "divAccept"},
        {"unicodeScriptKatakana", "\\p{Katakana}", "\u30A2", "find", "divAccept"},
        {"unicodeScriptArabic", "\\p{Arabic}", "\u0627", "find", "divAccept"},
        {"unicodeScriptHebrew", "\\p{Hebrew}", "\u05D0", "find", "divAccept"},
        // ---- Internal negation syntax \p{^X} ----
        {"unicodeInternalNegation", "\\p{^Nd}", "x", "find", "divAccept"},
        {"unicodeInternalNegationMatch", "\\p{^Nd}", "5", "find", "-"},
        // ---- Edge cases ----
        {"nullByteInClass", "[\\x00]", "\u0000", "find"}, {"literalDotInClass", "[.]", ".", "find"},
        {"literalPlusInClass", "[+]", "+", "find"}, {"literalPipeInClass", "[|]", "|", "find"},
        {"literalParenInClass", "[(]", "(", "find"}, {"nestedPosixInClass", "[a-z[:digit:]]", "5", "find", "-"},
        // ---- Additional Unicode sub-categories ----
        {"unicodeLo", "\\p{Lo}", "\u4E00", "find"}, // CJK ideograph
        {"unicodeLm", "\\p{Lm}", "\u02B0", "find"}, // modifier letter
        {"unicodeLt", "\\p{Lt}", "\u01C5", "find"}, // titlecase letter (DZ)
        {"unicodePs", "\\p{Ps}", "(", "find"}, // open punctuation
        {"unicodePe", "\\p{Pe}", ")", "find"}, // close punctuation
        {"unicodePi", "\\p{Pi}", "\u201C", "find"}, // initial quote "
        {"unicodePf", "\\p{Pf}", "\u201D", "find"}, // final quote "
        {"unicodePo", "\\p{Po}", ".", "find"}, // other punctuation
        {"unicodeMc", "\\p{Mc}", "\u0903", "find"}, // spacing combining mark
        {"unicodeMe", "\\p{Me}", "\u0488", "find"}, // enclosing mark
        {"unicodeSo", "\\p{So}", "\u263A", "find"}, // other symbol ☺
        {"unicodeZl", "\\p{Zl}", "\u2028", "find"}, // line separator
        {"unicodeZp", "\\p{Zp}", "\u2029", "find"}, // paragraph separator
        {"unicodeCo", "\\p{Co}", "\uE000", "find"}, // private use
        // ---- [\b] rejection (re2j rejects too) ----
        {"backspaceInClassRejects", "[\\b]", "", "reject"}, // backspace-in-class: both reject
        // ---- \N{...} rejection (re2j rejects) ----
        {"namedEscapeRejects", "\\N{LATIN SMALL LETTER A}", "", "reject", "-"},
        // ---- \777 overflow: re2j accepts (wraps to 0xFF) ----
        {"octalOverflow", "\\777", "\u00FF", "find", "divReject"},
        // ---- \x{D800} lone surrogate: re2j accepts ----
        {"hexSurrogate", "\\x{D800}", "", "ok"}, // lone surrogate in pattern: both OK
        // ---- jur-lane-only cells ----
        {"hexSurrogate+jur", "\\x{D800}", "\uD800", "-", "find"},
        // \N{...} landed with the ESCAPES_RE2 axis: JDK parity
        {"namedEscapeRejects+jur", "\\N{LATIN SMALL LETTER A}", "a", "-", "find"},
        {"namedEscapeInClass", "[\\N{LATIN SMALL LETTER A}]", "a", "-", "find"},};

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
    void unicodeNonBmpCodepoint(RegexEngineFactory factory) {
        assertSameFind("\\x{10000}", new String(Character.toChars(0x10000)), factory);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void supplementaryPlaneInput(RegexEngineFactory factory) {
        String s = new String(Character.toChars(0x1F600));
        assertSameFind("\\p{So}", s, factory);
    }

    // ---- Long input ----

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void longInputFind(RegexEngineFactory factory) {
        String in = "a".repeat(10000) + "b";
        assertSameFind("a+b", in, factory);
    }

    /** Jur twin: the translatable cases against the live java.util.regex oracle. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void jurTwinTranslatableCases(RegexEngineFactory factory) {
        JurOracle.assertSameFind("\\x{10000}", new String(Character.toChars(0x10000)), factory);
        JurOracle.assertSameFind("\\p{So}", new String(Character.toChars(0x1F600)), factory); // supplementary
        String in = "a".repeat(10000) + "b";
        JurOracle.assertSameFind("a+b", in, factory);
    }

}
