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
 * The {@code \p{…}} names java.util.regex answers, resolved the way it
 * resolves them (docs/jdk-suite-triage.md, A1 — the POSIX family, the
 * {@code Is}/{@code In} prefixes, the {@code javaXxx} classes, the
 * {@code prop=value} forms): every name is asked of a live JDK matcher
 * and of ours, over a spread of code points, on both tiers; and the names
 * java rejects reject here too. The one engine extension, {@code \p{Any}},
 * is pinned as such.
 */
class PropertyNamesTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** A code point spread: ASCII edges, Latin-1, titlecase digraphs, marks,
     *  CJK, a surrogate pair, emoji, the space set, noncharacters. */
    private static final int[] PROBES =
        {0x00, 0x09, 0x0A, 0x1C, 0x1F, 0x20, 0x30, 0x39, 0x41, 0x5A, 0x5F, 0x61, 0x7A, 0x7E, 0x7F, 0x85, 0xA0, 0xA1,
            0xAB, 0xC0, 0xE9, 0x100, 0x1C5, 0x1C6, 0x300, 0x364, 0x37E, 0x400, 0x660, 0x2018, 0x2028, 0x200C, 0x200D,
            0x24B6, 0x3042, 0xD800, 0xDC00, 0x10400, 0xFDD0, 0xFF21, 0xFFFE, 0x1F600, 0x1F3FE, 0x1F1E6, 0x10FFFF};

    static final String[] NAMES = {"Lower", "Upper", "ASCII", "Alnum", "Alpha", "Digit", "Punct", "Graph", "Blank",
        "Print", "Cntrl", "XDigit", "Space", "L1", "LC", "Lu", "Ll", "Lt", "Mn", "Nd", "Cs", "L", "P", "C", "Zs",
        "IsL1", "IsLC", "IsLu", "IsLl", "IsLt", "IsM", "IsSo", "IsCs", "IsZs", "IsCn", "IsCo", "InGreek", "IsGreek",
        "IsGrek", "IsLatin", "InHIGH_SURROGATES", "InDeseret", "InBasicLatin", "InBASIC_LATIN", "blk=High_Surrogates",
        "Block=Deseret", "sc=Old_South_Arabian", "Script=Greek", "script=Latin", "gc=Lt", "general_category=Lu",
        "gc=Cn", "IsAlphabetic", "IsLetter", "IsControl", "IsCntrl", "IsWhitespace", "IsWhiteSpace", "IsWhite_Space",
        "IsLowercase", "IsUpperCase", "IsLowerCase", "IsTitlecase", "IsTitleCase", "IsAssigned", "IsIdeographic",
        "IsJoinControl", "IsJoin_Control", "IsHex_Digit", "IsHexDigit", "IsNoncharacterCodePoint",
        "IsNoncharacter_Code_Point", "IsEmoji", "IsEmoji_Presentation", "IsEmoji_Modifier", "IsEmoji_Modifier_Base",
        "IsEmoji_Component", "IsExtended_Pictographic", "IsLower", "IsUpper", "IsAlnum", "IsAlpha", "IsPunct",
        "IsPrint", "IsGraph", "IsDigit", "IsXDigit", "IsSpace", "IsBlank", "IsCntrl", "IsASCII", "IsSPACE",
        "javaLowerCase", "javaUpperCase", "javaTitleCase", "javaDigit", "javaDefined", "javaLetter",
        "javaLetterOrDigit", "javaJavaIdentifierStart", "javaJavaIdentifierPart", "javaUnicodeIdentifierStart",
        "javaUnicodeIdentifierPart", "javaIdentifierIgnorable", "javaSpaceChar", "javaWhitespace", "javaMirrored",
        "javaISOControl", "javaAlphabetic", "javaIdeographic"};

    /** Names java rejects: misspelled POSIX, unprefixed scripts and binary
     *  properties, non-property Character methods. */
    static final String[] REJECTED =
        {"lower", "LOWER", "lu", "Uppercase_Letter", "greek", "High_Surrogates", "Alphabetic", "Letter", "Whitespace",
            "JoinControl", "IsAny", "IsMath", "IsDash", "IsCased", "javaEmoji", "javaBmpCodePoint", "InLatin", "gc=lu",
            "general_category=Lowercase_Letter", "Foo", "IsFoo", "InFoo", "InL1", "InGrek"};

    static Stream<Arguments> names() {
        List<Arguments> out = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (String name : NAMES) {
                out.add(Arguments.of(name, factory));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "p({0}) [{1}]")
    @MethodSource("names")
    void answersAsJavaDoes(String name, RegexEngineFactory factory) {
        java.util.regex.Pattern oracle = java.util.regex.Pattern.compile("\\p{" + name + "}");
        io.github.jemmix.tdfa.Pattern ours = Pattern.compile("\\p{" + name + "}", 0, factory);
        for (int cp : PROBES) {
            String in = new String(Character.toChars(cp));
            assertThat(ours.matcher(in).find()).as("\\p{%s} on U+%04X", name, cp).isEqualTo(oracle.matcher(in).find());
        }
    }

    @ParameterizedTest(name = "p({0}) rejects [{1}]")
    @org.junit.jupiter.params.provider.MethodSource("io.github.jemmix.tdfa.PropertyNamesTest#rejected")
    void rejectsWhatJavaRejects(String name, RegexEngineFactory factory) {
        assertThatThrownBy(() -> java.util.regex.Pattern.compile("\\p{" + name + "}"))
            .isInstanceOf(java.util.regex.PatternSyntaxException.class);
        assertThatThrownBy(() -> Pattern.compile("\\p{" + name + "}", 0, factory))
            .isInstanceOf(PatternSyntaxException.class);
    }

    static Stream<Arguments> rejected() {
        List<Arguments> out = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (String name : REJECTED) {
                out.add(Arguments.of(name, factory));
            }
        }
        return out.stream();
    }

    /** And the other: a bare script name ({@code \p{Greek}}, {@code \p{Latin}})
     *  — the re2j-lineage spelling, exact-case. java needs {@code IsGreek}. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void bareScriptNamesAreTheEnginesOwn(RegexEngineFactory factory) {
        assertThatThrownBy(() -> java.util.regex.Pattern.compile("\\p{Greek}"))
            .isInstanceOf(java.util.regex.PatternSyntaxException.class);
        assertThat(((TDFAPattern) Pattern.compile("\\p{Greek}", 0, factory)).matcher("\u03B1").find()).isTrue();
        assertThatThrownBy(() -> Pattern.compile("\\p{greek}", 0, factory)).isInstanceOf(PatternSyntaxException.class);
        // a bare block name is not: blocks need In
        assertThatThrownBy(() -> Pattern.compile("\\p{Basic_Latin}", 0, factory))
            .isInstanceOf(PatternSyntaxException.class);
    }

    /** The one engine extension: {@code \p{Any}} is this engine's (the re2j
     *  lineage's spelling); java has no such name. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void anyIsTheEnginesOwnName(RegexEngineFactory factory) {
        assertThatThrownBy(() -> java.util.regex.Pattern.compile("\\p{Any}"))
            .isInstanceOf(java.util.regex.PatternSyntaxException.class);
        assertThat(((TDFAPattern) Pattern.compile("\\p{Any}", 0, factory)).matcher("\u0100").find()).isTrue();
    }
}
