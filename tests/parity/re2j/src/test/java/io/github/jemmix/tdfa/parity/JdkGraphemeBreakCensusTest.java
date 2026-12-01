package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.unicode.UnicodeDataProvider;
import io.github.jemmix.tdfa.core.unicode.UnicodeProviders;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The census: over every code point, the break classes the jur facade's
 * {@code \X} and {@code \b{g}} read — the default provider's {@code gcb.*}
 * tables, the JDK's reading — against the JDK's own classifier
 * ({@code jdk.internal.util.regex.Grapheme.getType}, the test JVM's). The
 * triage's F2 recorded the gap between the normative tables and that
 * classifier (docs/fuzz-jur-2026-11-25.md); this pins the port closed.
 *
 * <p>Exactly two code points may differ, by decision: U+11720 and U+11721
 * are {@code Other} here, as GraphemeBreakProperty.txt says, where the JDK
 * says {@code SpacingMark} (JDK-8394801 — patched in the vendored oracle
 * with 0003). The test asserts those two ARE the difference, so a run that
 * silently compared nothing cannot pass.
 *
 * <p>Reaching the JDK's classifier needs the package opened to the unnamed
 * module (the test task's {@code --add-opens}); on a JVM where it is not
 * reachable the test is skipped, not passed.
 */
class JdkGraphemeBreakCensusTest {

    /** {@code gcb.*} table name → the JDK's class id. */
    private static final String[][] CLASSES =
        {{"gcb.CR", "1"}, {"gcb.LF", "2"}, {"gcb.Control", "3"}, {"gcb.Extend", "4"}, {"gcb.ZWJ", "5"},
            {"gcb.Regional_Indicator", "6"}, {"gcb.Prepend", "7"}, {"gcb.SpacingMark", "8"}, {"gcb.L", "9"},
            {"gcb.V", "10"}, {"gcb.T", "11"}, {"gcb.LV", "12"}, {"gcb.LVT", "13"}, {"gcb.ExtPict", "14"}};

    private static final int JDK_OTHER = 0;
    private static final int JDK_SPACINGMARK = 8;

    @Test
    void everyCodePointReadsAsTheJdkReadsIt() throws Exception {
        Method jdkType;
        try {
            Class<?> grapheme = Class.forName("jdk.internal.util.regex.Grapheme");
            jdkType = grapheme.getDeclaredMethod("getType", int.class);
            jdkType.setAccessible(true);
        } catch (ReflectiveOperationException | RuntimeException e) {
            assumeTrue(false, "the JDK's Grapheme.getType is not reachable on this JVM: " + e);
            return;
        }
        UnicodeDataProvider provider = UnicodeProviders.get();
        String[] names = new String[CLASSES.length];
        int[][] tables = new int[CLASSES.length][];
        int[] jdkIds = new int[CLASSES.length];
        for (int i = 0; i < CLASSES.length; i++) {
            names[i] = CLASSES[i][0];
            jdkIds[i] = Integer.parseInt(CLASSES[i][1]);
            tables[i] = provider.tableFor(names[i]);
            assertThat(tables[i]).as("%s is served on the JDK's reading", names[i]).isNotNull();
        }
        int differing = 0;
        int keptOwn = 0;
        int doubles = 0;
        List<String> examples = new ArrayList<>();
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            int mine = -1;
            for (int i = 0; i < tables.length; i++) {
                if (in(tables[i], cp)) {
                    if (mine >= 0) {
                        doubles++;
                        if (examples.size() < 16) {
                            examples.add(String.format("U+%04X sits in both %s and %s", cp, names[mine], names[i]));
                        }
                    }
                    mine = i;
                }
            }
            int jdk = (Integer) jdkType.invoke(null, cp);
            boolean agree = jdk == JDK_OTHER ? mine < 0 : mine >= 0 && jdkIds[mine] == jdk;
            if (!agree && mine < 0 && jdk == JDK_SPACINGMARK && (cp == 0x11720 || cp == 0x11721)) {
                keptOwn++;
            } else if (!agree) {
                differing++;
                if (examples.size() < 16) {
                    examples.add(String.format("U+%04X: jdk=%d, engine=%s", cp, jdk, mine < 0 ? "Other" : names[mine]));
                }
            }
        }
        assertThat(doubles).as("code points in two classes: %s", examples).isZero();
        assertThat(differing).as("code points the engine and the JDK classify differently: %s", examples).isZero();
        assertThat(keptOwn).as("U+11720 and U+11721: Other here, SpacingMark in the JDK (JDK-8394801)").isEqualTo(2);
    }

    private static boolean in(int[] ranges, int cp) {
        int lo = 0;
        int hi = ranges.length / 2 - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (cp < ranges[2 * mid]) {
                hi = mid - 1;
            } else if (cp > ranges[2 * mid + 1]) {
                lo = mid + 1;
            } else {
                return true;
            }
        }
        return false;
    }
}
