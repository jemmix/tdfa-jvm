package io.github.jemmix.tdfa.fuzz;

import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The four grapheme bugs the vendored oracle patches (vendor/jdk-regex-jemmix/,
 * patches 0002–0005; docs/jdk-grapheme-bugs.md), pinned on the STOCK JDK
 * this suite runs on: every canonical case must still show the bug. The
 * assertions on the JDK FAIL ON PURPOSE the day the test JDK ships a fix —
 * the retirement signal, the contract of {@link JurOracleLeakProbeTest}.
 * Delete the case then, and the oracle's patch with it once the vendored
 * archive moves past that JDK (until then build-patched.sh's probe keeps
 * the patch honest).
 *
 * <p>The engine's side of each case — it answered the patched way all
 * along — is the battery's: {@code JurApiParityTest}, in
 * {@code graphemeBoundaryMirrorsTheJdk} and
 * {@code regionsCuttingSurrogatePairsMirrorTheOracle}.
 */
class JurOracleGraphemeBugsTest {

    /** 0002 / JDK-8396961: {@code \b{g}} scans from {@code matcher.last},
     *  the quantifier nodes' position scratch. */
    @Test
    void stockJdkGraphemeBoundaryReadsTheQuantifierScratch() {
        // the issue's own reproducer: false, where the unrolled reading is true
        assertThat(Pattern.matches(".?\\b{g}b", "ab"))
            .as("JDK-8396961: .?\\b{g}b on \"ab\" must answer false on the stock JDK").isFalse();
        // under a loop the boundary anchors at the iteration position
        Matcher loop = Pattern.compile("(?:\\b{g}a)+").matcher("aa");
        assertThat(loop.find()).isTrue();
        assertThat(loop.group()).as("JDK-8396961: [0,1) where \\b{g}a\\b{g}a gives \"aa\"").isEqualTo("a");
    }

    /** 0002 / JDK-8396961, one step further: a stale origin equal to the
     *  text length is read before it is compared with the limit. */
    @Test
    void stockJdkGraphemeBoundaryThrowsAtTheTextEnd() {
        assertThatThrownBy(() -> Pattern.compile("\\X*\\b{g}9").matcher("a9").find())
            .as("JDK-8396961: the scan origin is the text length").isInstanceOf(StringIndexOutOfBoundsException.class);
        assertThatThrownBy(() -> Pattern.compile("\\b{g}\\X*z").matcher("aa").find())
            .as("JDK-8396961: the boundary before the quantified \\X")
            .isInstanceOf(StringIndexOutOfBoundsException.class);
    }

    /** 0003 / JDK-8394801: U+11720 and U+11721 (Ahom vowel signs A, AA) are
     *  {@code SpacingMark} to the JDK's classifier and {@code Other} to
     *  GraphemeBreakProperty. U+11720 is {@code \uD805\uDF20}. */
    @Test
    void stockJdkJoinsAhomVowelSigns() {
        Matcher m = Pattern.compile("\\X").matcher("a\uD805\uDF20");
        assertThat(m.find()).isTrue();
        assertThat(m.group()).as("JDK-8394801: \"a\" + U+11720 joined into one cluster").isEqualTo("a\uD805\uDF20");
        assertThat(Pattern.compile("\\X\\X").matcher("a\uD805\uDF20").find())
            .as("JDK-8394801: two \\X find nothing in one cluster").isFalse();
    }

    /** 0004 / JDK-8394894: the cluster atom hands a position past the
     *  region end on to the next node when the region cuts its last code
     *  point. */
    @Test
    void stockJdkClusterAtomMatchesPastTheRegionEnd() {
        Matcher m = Pattern.compile("\\X").matcher("\uD83D\uDE00x").region(0, 1);
        assertThat(m.find()).as("JDK-8394894: \\X at a region end cutting the pair").isTrue();
        assertThat(m.end()).as("JDK-8394894: the match ends past to = 1").isEqualTo(2);
    }

    /** 0004 / JDK-8394894, the greedy half: the greedy loop over a bare
     *  character property consumes a cut high surrogate as one unit, where
     *  the same property unquantified reads the whole code point and
     *  stops. */
    @Test
    void stockJdkGreedyLoopConsumesACutHighSurrogate() {
        String in = "ab\uD835\uDD04cd";
        assertThat(Pattern.compile("[^x]").matcher(in).region(2, 3).find())
            .as("the unquantified property: the cut code point does not fit").isFalse();
        assertThat(Pattern.compile("[^x]+").matcher(in).region(2, 3).find())
            .as("JDK-8394894: the greedy loop reads the lone high half as a unit").isTrue();
    }

    /** 0005 / JDK-8393247: the GB11 state in {@code nextBoundary} never
     *  updates, so a ZWJ joins the pictograph after it whatever precedes —
     *  fixed upstream for 28. U+1F44D is {@code \uD83D\uDC4D}, U+09BE a
     *  spacing mark. */
    @Test
    void stockJdkJoinsAZwjAfterANonPictograph() {
        Matcher zwj = Pattern.compile("\\X").matcher("\uD83D\uDC4D\u200D\u200D\uD83D\uDC4D");
        assertThat(zwj.find()).isTrue();
        assertThat(zwj.group()).as("JDK-8393247: pict ZWJ ZWJ pict joined into one cluster")
            .isEqualTo("\uD83D\uDC4D\u200D\u200D\uD83D\uDC4D");
        Matcher mark = Pattern.compile("\\X").matcher("\uD83D\uDC4D\u09BE\u200D\uD83D\uDC4D");
        assertThat(mark.find()).isTrue();
        assertThat(mark.group()).as("JDK-8393247: pict U+09BE ZWJ pict joined into one cluster")
            .isEqualTo("\uD83D\uDC4D\u09BE\u200D\uD83D\uDC4D");
    }
}
