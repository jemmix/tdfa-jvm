package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.engine.Matcher;
import io.github.jemmix.tdfa.core.unicode.CaseFoldTable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Case-insensitive matching: literal char folding, character-class folding,
 * and range folding under {@code (?i)} / {@code (?iu)}.
 *
 * <p>Problem areas:
 * <ul>
 *   <li><b>Literal fold</b> — {@code (?iu)s} matches {@code ſ} (U+017F) via
 *       {@link CaseFoldTable}. Without {@code (?u)}, folding is ASCII-only.</li>
 *   <li><b>Char-class range fold</b> — {@code (?iu)[r-t]} includes
 *       {@code ſ} (fold-equivalent of {@code s} which is in the range) via
 *       {@code CaseFoldTable} expansion of every member codepoint.</li>
 *   <li><b>Negated class fold</b> — {@code (?iu)[^s]} excludes
 *       {@code ſ} (fold members are added to the positive set before
 *       negation applies).</li>
 * </ul>
 */
class CaseInsensitiveTest {

    private static Matcher match(String pattern, String input, RegexEngineFactory f) {
        // re2j surface: this file pins the re2j fold contract — full Unicode
        // simple folding under plain (?i) — the surface's baked-in lane; the
        // facade default folds ASCII only (pinned in PivotLanesTest against
        // the live java.util.regex oracle).
        Matcher m = io.github.jemmix.tdfa.re2j.Pattern.compile(pattern, 0, f).matcher(input);
        return m.find() ? m : null;
    }

    // ===== CaseFoldTable unit tests =====

    @Test
    void foldTableGroupForS() {
        int[] r = CaseFoldTable.foldRanges('s');
        assertThat(r).isNotNull();
        assertThat(containsCp(r, 's')).isTrue();
        assertThat(containsCp(r, 'S')).isTrue();
        assertThat(containsCp(r, 0x017F)).as("ſ (U+017F)").isTrue();
    }

    @Test
    void foldTableGroupForK() {
        int[] r = CaseFoldTable.foldRanges('k');
        assertThat(r).isNotNull();
        assertThat(containsCp(r, 0x212A)).as("K (U+212A Kelvin)").isTrue();
    }

    @Test
    void foldTableGroupForOmega() {
        int[] r = CaseFoldTable.foldRanges(0x03A9);
        assertThat(r).isNotNull();
        assertThat(containsCp(r, 0x03C9)).as("ω").isTrue();
        assertThat(containsCp(r, 0x2126)).as("Ω (U+2126 Ohm)").isTrue();
    }

    @Test
    void foldTableNullForNonLetter() {
        assertThat(CaseFoldTable.foldRanges('5')).isNull();
        assertThat(CaseFoldTable.foldRanges('!')).isNull();
    }

    @Test
    void foldTableSymmetric() {
        int[] a = CaseFoldTable.foldRanges('s');
        assertThat(a).isEqualTo(CaseFoldTable.foldRanges('S'));
        assertThat(a).isEqualTo(CaseFoldTable.foldRanges(0x017F));
    }

    /** Simple case folding keeps the Turkic İ/ı pair out of the i-orbit;
     *  re2j and Go agree. JDK case mapping alone would merge
     *  {I, i, İ, ı} — the fold table pins the pair inert. */
    @Test
    void foldTableTurkicIPairInert() {
        assertThat(CaseFoldTable.foldRanges(0x0130)).as("İ (U+0130)").isNull();
        assertThat(CaseFoldTable.foldRanges(0x0131)).as("ı (U+0131)").isNull();
        int[] i = CaseFoldTable.foldRanges('i');
        assertThat(i).isNotNull();
        assertThat(containsCp(i, 'i')).isTrue();
        assertThat(containsCp(i, 'I')).isTrue();
        assertThat(containsCp(i, 0x0130)).as("i-orbit must not contain İ").isFalse();
        assertThat(containsCp(i, 0x0131)).as("i-orbit must not contain ı").isFalse();
    }

    /** The java.util.regex reading of the same universe (the jur surface's
     *  default fold universe since the evidence re-base): under full fold
     *  the JDK's locale-independent case mappings merge the Turkic pair
     *  into the i-orbit — live-verified against
     *  CASE_INSENSITIVE|UNICODE_CASE. */
    @Test
    void foldTableJavaReadingMergesTurkicIPair() {
        assertThat(CaseFoldTable.foldRangesJava(0x0130)).as("İ folds under the java reading").isNotNull();
        assertThat(CaseFoldTable.foldRangesJava(0x0131)).as("ı folds under the java reading").isNotNull();
        int[] i = CaseFoldTable.foldRangesJava('i');
        assertThat(i).isNotNull();
        assertThat(containsCp(i, 'i')).isTrue();
        assertThat(containsCp(i, 'I')).isTrue();
        assertThat(containsCp(i, 0x0130)).as("java reading: i-orbit contains İ").isTrue();
        assertThat(containsCp(i, 0x0131)).as("java reading: i-orbit contains ı").isTrue();
        assertThat(containsCp(CaseFoldTable.foldRangesJava(0x0130), 'i')).as("İ's orbit contains i").isTrue();
        // every other orbit is reading-independent (the pin is the only delta)
        for (int cp : new int[]{'s', 'S', 0x017F, 'k', 'K', 0x212A, 0x03A9, 0x03C9, 0x0442, 0x1C80, '5', '!'}) {
            int[] re2 = CaseFoldTable.foldRanges(cp);
            int[] jdk = CaseFoldTable.foldRangesJava(cp);
            assertThat(jdk).as("reading of U+%04X", cp).isEqualTo(re2);
        }
    }

    /** Cyrillic historic letters (U+1C80..U+1C88, Unicode 9.0) fold onto
     *  their partner letters — full modern orbits, both directions. */
    @Test
    void foldTableHistoricCyrillicOrbits() {
        int[] ve = CaseFoldTable.foldRanges(0x1C80); // Ꚁ ↔ В/в
        assertThat(containsCp(ve, 0x0412)).as("В").isTrue();
        assertThat(containsCp(ve, 0x0432)).as("в").isTrue();
        assertThat(CaseFoldTable.foldRanges(0x0432)).isEqualTo(ve);
        int[] te = CaseFoldTable.foldRanges(0x0442); // т ↔ Т/Ꚅ/ꚅ (4-member)
        assertThat(containsCp(te, 0x0422)).as("Т").isTrue();
        assertThat(containsCp(te, 0x1C84)).as("Ꚅ").isTrue();
        assertThat(containsCp(te, 0x1C85)).as("ꚅ").isTrue();
        assertThat(CaseFoldTable.foldRanges(0x1C85)).isEqualTo(te);
    }

    /** The re2j surface's fold verdict on both tiers: the pattern finds (or, for {@code foldsNot}, does not find) the input. */
    private static void folds(String what, String pattern, String input, RegexEngineFactory f) {
        assertThat(match(pattern, input, f)).as(what).isNotNull();
    }

    private static void foldsNot(String what, String pattern, String input, RegexEngineFactory f) {
        assertThat(match(pattern, input, f)).as(what).isNull();
    }

    private static void foldsNot(String pattern, String input, RegexEngineFactory f) {
        assertThat(match(pattern, input, f)).as("%s on %s", pattern, input).isNull();
    }

    private static void folds(String pattern, String input, RegexEngineFactory f) {
        assertThat(match(pattern, input, f)).as("%s on %s", pattern, input).isNotNull();
    }

    private static boolean containsCp(int[] ranges, int cp) {
        for (int i = 0; i + 1 < ranges.length; i += 2) {
            if (cp >= ranges[i] && cp <= ranges[i + 1]) {
                return true;
            }
        }
        return false;
    }

    // ===== (?iu) literal fold =====

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldLiteralS(RegexEngineFactory f) {
        folds("(?iu)s → ſ", "(?iu)s", "\u017F", f);
        folds("(?iu)S → ſ", "(?iu)S", "\u017F", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldLiteralK(RegexEngineFactory f) {
        folds("(?iu)k → K", "(?iu)k", "\u212A", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldLiteralOmega(RegexEngineFactory f) {
        folds("(?iu)Ω → ω", "(?iu)\u03A9", "\u03C9", f);
    }

    /** Plain (?i) folds FULL Unicode simple folding (re2j parity — verified
     *  against re2j: (?i)s matches ſ, (?i)k matches K). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void plainIFoldMatchesLongS(RegexEngineFactory f) {
        folds("(?i)s → ſ", "(?i)s", "\u017F", f);
    }

    /** Turkic İ/ı stay out of the i-orbit under plain (?i) — simple-fold
     *  semantics, re2j and Go parity (they match themselves, nothing else). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void plainIFoldKeepsTurkicIPairInert(RegexEngineFactory f) {
        folds("(?i)i", "i", f);
        folds("(?i)i", "I", f);
        foldsNot("(?i)i must not match İ", "(?i)i", "\u0130", f);
        foldsNot("(?i)i must not match ı", "(?i)i", "\u0131", f);
        foldsNot("(?i)İ must not match i", "(?i)\u0130", "i", f);
        foldsNot("(?i)İ must not match ı", "(?i)\u0130", "\u0131", f);
        folds("(?i)ı matches itself", "(?i)\u0131", "\u0131", f);
        folds("(?i)[i\u0131]", "\u0131", f);
        foldsNot("class fold must not pull in İ", "(?i)[i\u0131]", "\u0130", f);
    }

    /** Cyrillic historic letters fold with their partners under plain (?i),
     *  both directions — the DEFAULT (JDK-derived, modern) fold universe,
     *  matching java.util.regex on contemporary JDKs. No oracle folds
     *  them: re2j's 6.0-era table predates them, and upstream #213 declines
     *  the asymmetric mappings, making them fold-inert there. Oracle-parity
     *  lane: FoldCaseParityTest (bridge folds with the oracle by
     *  construction). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void plainIFoldHistoricCyrillic(RegexEngineFactory f) {
        folds("(?i)т → Ꚅ", "(?i)\u0442", "\u1C84", f);
        folds("(?i)т → ꚅ", "(?i)\u0442", "\u1C85", f);
        folds("(?i)ꚅ → т", "(?i)\u1C85", "\u0442", f);
        folds("(?i)Ꚁ → в", "(?i)\u1C80", "\u0432", f);
        folds("(?i)Ꚁ → В", "(?i)\u1C80", "\u0412", f);
        folds("(?i)в → Ꚁ", "(?i)\u0432", "\u1C80", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldMultiCharLiteral(RegexEngineFactory f) {
        folds("(?iu)ss", "\u017Fs", f);
        folds("(?iu)ss", "s\u017F", f);
        folds("(?iu)ss", "\u017F\u017F", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldQuotedLiteral(RegexEngineFactory f) {
        folds("(?iu)\\Qs\\E", "\u017F", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldWithCapture(RegexEngineFactory f) {
        Matcher m = match("(?iu)(s)", "\u017F", f);
        assertThat(m).isNotNull();
        assertThat(m.start(1)).isEqualTo(0);
        assertThat(m.end(1)).isEqualTo(1);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldInAlternation(RegexEngineFactory f) {
        Matcher m = match("(?iu)(s|t)", "\u017F", f);
        assertThat(m).isNotNull();
        assertThat(m.start(1)).isEqualTo(0);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldNoFalseMatch(RegexEngineFactory f) {
        foldsNot("(?iu)s", "x", f);
        foldsNot("(?iu)s", "5", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodeFoldRepetition(RegexEngineFactory f) {
        Matcher m = match("(?iu)(s+)", "\u017F\u017F", f);
        assertThat(m).isNotNull();
        assertThat(m.start(1)).isEqualTo(0);
        assertThat(m.end(1)).isEqualTo(2);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void foldToggleOffMidPattern(RegexEngineFactory f) {
        folds("(?iu)s(?-i)s", "\u017Fs", f);
        foldsNot("(?iu)s(?-i)s", "\u017FS", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void foldWithDotall(RegexEngineFactory f) {
        Matcher m = match("(?isu)s.", "\u017F\nx", f);
        assertThat(m).isNotNull();
        assertThat(m.end(0)).isEqualTo(2);
    }

    // ===== Char-class range fold =====

    /**
     * {@code (?iu)[r-t]} includes {@code ſ} (U+017F) because
     * {@code s} is in the range [r,t] and {@code ſ} is fold-equivalent to
     * {@code s}. Currently {@code parseClass} only adds ASCII a-z/A-z
     * counterparts. java.util.regex matches ſ here; our engine does not.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void rangeClassShouldIncludeFoldEquivalent(RegexEngineFactory f) {
        Matcher m = match("(?iu)[r-t]", "\u017F", f);
        assertThat(m).as("(?iu)[r-t] should match ſ (fold-equiv of s in range) — BUG: returns null").isNotNull();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void rangeClassAsciiFold(RegexEngineFactory f) {
        folds("(?iu)[a-z]", "G", f);
        folds("(?iu)[A-Z]", "g", f);
    }

    // ===== Negated class fold =====

    /**
     * {@code (?iu)[^s]} must NOT match {@code ſ} (U+017F) because
     * {@code ſ} is fold-equivalent to {@code s}. The negated class should
     * exclude all fold-equivalents. java.util.regex returns null (no match);
     * our engine incorrectly matches.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void negatedClassShouldExcludeFoldEquivalent(RegexEngineFactory f) {
        Matcher m = match("(?iu)[^s]", "\u017F", f);
        assertThat(m).as("(?iu)[^s] should NOT match ſ — BUG: returns non-null").isNull();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void negatedClassExcludesAsciiFold(RegexEngineFactory f) {
        // (?i)[^s] on S — should NOT match (S is fold-equiv of s)
        foldsNot("(?i)[^s]", "S", f);
        // (?i)[^s] on x — SHOULD match
        folds("(?i)[^s]", "x", f);
    }

    // ===== ASCII char-class fold (works correctly) =====

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void asciiCharClassFold(RegexEngineFactory f) {
        folds("(?iu)[sx]", "S", f);
    }

    /** The shorthand fold — re2j's reading, kept on this surface by the
     *  SHORTHAND_FOLD axis (the JUR facade never folds a shorthand; #127's
     *  scoped {@code (?U:...)} family, pinned in
     *  {@code ShorthandFoldParityTest}). re2j folds the class tables
     *  themselves: the s-orbit of {@code a-z} pulls ſ into {@code \w}. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void shorthandFoldUnderCi(RegexEngineFactory f) {
        folds("(?i)\\w → ſ (re2j folds the table)", "(?i)\\w", "\u017F", f);
        folds("(?i)[\\w] → ſ", "(?i)[\\w]", "\u017F", f);
        folds("(?i)[a\\w] → ſ", "(?i)[a\\w]", "\u017F", f);
        foldsNot("(?i)\\W folds the positive set first: ſ excluded", "(?i)\\W", "\u017F", f);
        foldsNot("ı outside every ASCII-word orbit", "(?i)\\w", "\u0131", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void foldClassSingleChar(RegexEngineFactory f) {
        folds("(?i)a", "A", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void foldLiteralInConcat(RegexEngineFactory f) {
        folds("(?i)hello", "HeLLo", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void scopedCaseInsensitiveNoLeak(RegexEngineFactory f) {
        folds("a(?i:bc)d", "aBCd", f);
        folds("a(?i:bc)d", "abcd", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void negatedClassUnderCi(RegexEngineFactory f) {
        foldsNot("(?i)[^a-z]", "A", f);
        folds("(?i)[^a-z]", "5", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void unicodePropertyFold(RegexEngineFactory f) {
        folds("(?i)\\p{Ll}", "A", f);
        folds("(?i)\\p{Lu}", "a", f);
        folds("(?i)\\p{Greek}", "\u0391", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.OracleKit#tiers")
    void findAllFoldEquivalentsInStream(RegexEngineFactory f) {
        Pattern r = Pattern.compile("(?iu)s", 0, f);
        String input = "s S \u017F s";
        int count = 0;
        for (Matcher m = r.matcher(input); m.find();) {
            count++;
        }
        assertThat(count).isEqualTo(4);
    }
}
