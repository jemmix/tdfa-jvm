package io.github.jemmix.tdfa.core.unicode;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * The UAX #29 break classes as {@code java.util.regex} reads them on this
 * JVM — the reading the jur facade's {@code \X} and {@code \b{g}} follow
 * ({@link JdkUnicodeDataProvider} serves it for the {@code gcb.*} names;
 * the pinned-table providers keep the normative snapshot). One classifier
 * for both consumers: the {@code \X} translation and the {@code \b{g}}
 * scanner read the same class sets.
 *
 * <p><b>The reading.</b> {@code java.util.regex} does not consult
 * GraphemeBreakProperty.txt. It derives a code point's class from the
 * running JVM's general category and its Extended_Pictographic data, with
 * fixed exception lists (the Unicode data's SpacingMark exclusions and
 * Prepend sets among them). Three consequences differ from the normative
 * tables, each a recorded decision (docs/fuzz-jur-2026-11-25.md, F2):
 * <ul>
 *   <li>every unassigned code point but U+0378, and every surrogate — a
 *       lone one included — is {@code Control}, where the standard's data
 *       file says {@code Other};</li>
 *   <li>a {@code Spacing_Mark} is {@code SpacingMark} where the data file
 *       lists it as {@code Extend};</li>
 *   <li>U+11720 and U+11721 are {@code Other}, as the data file says.
 *       The JDK says {@code SpacingMark} (JDK-8394801; patched in the
 *       vendored oracle) — the one place this reading keeps the engine's
 *       own answer.</li>
 * </ul>
 *
 * <p><b>Provenance.</b> An independent implementation of that behaviour
 * from its specification — the category mapping and the exception lists,
 * which are Unicode data and observed {@code java.util.regex} semantics as
 * of 26.0.2 — not a copy of the JDK's source or comments: the engine is
 * Apache-2.0 and the vendored JDK sources are GPL. The live-JDK census
 * ({@code JdkGraphemeBreakCensusTest}) pins the two against each other
 * over every code point.
 *
 * <p><b>How it is built.</b> The class sets are computed once per JVM by
 * a census over all code points, the discipline of
 * {@link JdkUnicodeDataProvider}'s category tables, and so follow the
 * running JDK's Unicode data the way its {@code java.util.regex} does.
 * Extended_Pictographic comes from {@link Character#isExtendedPictographic}
 * where the JVM has it; core compiles against the Java 8 API, so the call
 * is resolved by lookup, and a JVM without the method falls back to the
 * baked snapshot ({@link GraphemeBreakTables}).
 */
final class JdkGraphemeBreak {

    // The classes by name; the numbering is this class's own.
    static final int OTHER = 0;
    static final int CR = 1;
    static final int LF = 2;
    static final int CONTROL = 3;
    static final int EXTEND = 4;
    static final int ZWJ = 5;
    static final int RI = 6;
    static final int PREPEND = 7;
    static final int SPACINGMARK = 8;
    static final int L = 9;
    static final int V = 10;
    static final int T = 11;
    static final int LV = 12;
    static final int LVT = 13;
    static final int EXT_PICT = 14;
    private static final int CLASS_COUNT = 15;

    /** {@code gcb.<name>} → class; {@code Other} has no table (it is the
     *  complement of the rest). */
    private static final Map<String, Integer> CLASSES = new HashMap<>();

    // The Hangul syllable block: 19 initials × (21 × 28) = 11 172.
    private static final int SYLLABLE_BASE = 0xAC00;
    private static final int SYLLABLE_TRAILS = 28;
    private static final int SYLLABLE_COUNT = 19 * 21 * SYLLABLE_TRAILS;

    /** {@code Character.isExtendedPictographic(int)} (a Java 26 API) resolved
     *  by lookup, or null where the JVM lacks it. */
    private static final MethodHandle EXT_PICTOGRAPHIC = lookupExtendedPictographic();

    /** The census: every code point once, classed by {@link #type}; maximal
     *  runs of one class become {@code [lo, hi]} pairs. Built on first use,
     *  held for the JVM. */
    private static final int[][] RANGES = census();

    static {
        CLASSES.put("gcb.CR", CR);
        CLASSES.put("gcb.LF", LF);
        CLASSES.put("gcb.Control", CONTROL);
        CLASSES.put("gcb.Extend", EXTEND);
        CLASSES.put("gcb.ZWJ", ZWJ);
        CLASSES.put("gcb.Regional_Indicator", RI);
        CLASSES.put("gcb.Prepend", PREPEND);
        CLASSES.put("gcb.SpacingMark", SPACINGMARK);
        CLASSES.put("gcb.L", L);
        CLASSES.put("gcb.V", V);
        CLASSES.put("gcb.T", T);
        CLASSES.put("gcb.LV", LV);
        CLASSES.put("gcb.LVT", LVT);
        CLASSES.put("gcb.ExtPict", EXT_PICT);
    }

    private JdkGraphemeBreak() {
    }

    /**
     * Flat {@code [lo, hi]} pairs (hi inclusive) for a {@code gcb.*} name
     * on the JDK's reading, or null for a name that is not a class —
     * including {@code Other}, the complement.
     */
    static int[] tableFor(String name) {
        Integer k = CLASSES.get(name);
        if (k == null) {
            return null;
        }
        int[] ranges = RANGES[k];
        return ranges.length == 0 ? null : ranges;
    }

    /** The class of one code point on the JDK's reading. */
    static int type(int cp) {
        if (cp < 0x7F) {
            if (cp >= 0x20) {
                return OTHER;
            }
            return cp == '\r' ? CR : cp == '\n' ? LF : CONTROL;
        }
        if (isExtendedPictographic(cp)) {
            return EXT_PICT;
        }
        switch (Character.getType(cp)) {
            case Character.UNASSIGNED :
                // Unassigned reads as Control — the one the conformance
                // test exercises, U+0378, is left Other.
                return cp == 0x0378 ? OTHER : CONTROL;
            case Character.CONTROL :
            case Character.LINE_SEPARATOR :
            case Character.PARAGRAPH_SEPARATOR :
            case Character.SURROGATE :
                return CONTROL;
            case Character.FORMAT :
                return format(cp);
            case Character.NON_SPACING_MARK :
            case Character.ENCLOSING_MARK :
                return EXTEND;
            case Character.COMBINING_SPACING_MARK :
                if (cp == 0x11720 || cp == 0x11721) {
                    return OTHER; // Grapheme_Cluster_Break = Other: the engine's own answer
                }
                return excludedSpacingMark(cp) ? OTHER : SPACINGMARK;
            case Character.OTHER_SYMBOL :
                return cp >= 0x1F1E6 && cp <= 0x1F1FF ? RI : OTHER;
            case Character.MODIFIER_LETTER :
            case Character.MODIFIER_SYMBOL :
                // The halfwidth voiced marks and the emoji skin tones.
                return cp == 0xFF9E || cp == 0xFF9F || cp >= 0x1F3FB && cp <= 0x1F3FF ? EXTEND : OTHER;
            case Character.OTHER_LETTER :
                return letter(cp);
            default :
                return OTHER;
        }
    }

    /** A {@code Format} code point: the joining controls, the tag characters,
     *  or one of the fixed prepend set; every other format reads as Control. */
    private static int format(int cp) {
        if (cp == 0x200C || cp >= 0xE0020 && cp <= 0xE007F) {
            return EXTEND;
        }
        if (cp == 0x200D) {
            return ZWJ;
        }
        return cp >= 0x0600 && cp <= 0x0605 || cp == 0x06DD || cp == 0x070F || cp == 0x0890 || cp == 0x0891
            || cp == 0x08E2 || cp == 0x110BD || cp == 0x110CD ? PREPEND : CONTROL;
    }

    /** The {@code Spacing_Mark} exceptions of UAX #29's SpacingMark
     *  definition — General_Category = Spacing_Mark, break class Other. */
    private static boolean excludedSpacingMark(int cp) {
        return cp == 0x102B || cp == 0x102C || cp == 0x1038 || cp >= 0x1062 && cp <= 0x1064
            || cp >= 0x1067 && cp <= 0x106D || cp == 0x1083 || cp >= 0x1087 && cp <= 0x108C || cp == 0x108F
            || cp >= 0x109A && cp <= 0x109C || cp == 0x1A61 || cp == 0x1A63 || cp == 0x1A64 || cp == 0xAA7B
            || cp == 0xAA7D;
    }

    /** An {@code Other_Letter}: the two spacing marks kept for canonical
     *  equivalence, the Hangul jamo and syllables, or a prepend letter. */
    private static int letter(int cp) {
        if (cp == 0x0E33 || cp == 0x0EB3) {
            return SPACINGMARK;
        }
        if (cp >= 0x1100 && cp <= 0x11FF) {
            return cp <= 0x115F ? L : cp <= 0x11A7 ? V : T;
        }
        int sindex = cp - SYLLABLE_BASE;
        if (sindex >= 0 && sindex < SYLLABLE_COUNT) {
            return sindex % SYLLABLE_TRAILS == 0 ? LV : LVT;
        }
        if (cp >= 0xA960 && cp <= 0xA97C) {
            return L;
        }
        if (cp >= 0xD7B0 && cp <= 0xD7C6 || cp == 0x16D63 || cp >= 0x16D67 && cp <= 0x16D6A) {
            return V;
        }
        if (cp >= 0xD7CB && cp <= 0xD7FB) {
            return T;
        }
        return cp == 0x0D4E || cp == 0x111C2 || cp == 0x111C3 || cp == 0x113D1 || cp == 0x1193F || cp == 0x11941
            || cp >= 0x11A84 && cp <= 0x11A89 || cp == 0x11D46 || cp == 0x11F02 ? PREPEND : OTHER;
    }

    private static boolean isExtendedPictographic(int cp) {
        if (EXT_PICTOGRAPHIC != null) {
            try {
                return (boolean) EXT_PICTOGRAPHIC.invokeExact(cp);
            } catch (Throwable e) {
                throw new IllegalStateException("Character.isExtendedPictographic failed", e);
            }
        }
        int[] snapshot = GraphemeBreakTables.tableFor("gcb.ExtPict");
        return snapshot != null && contains(snapshot, cp);
    }

    private static MethodHandle lookupExtendedPictographic() {
        try {
            return MethodHandles.publicLookup()
                .unreflect(Character.class.getMethod("isExtendedPictographic", int.class));
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static boolean contains(int[] ranges, int cp) {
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

    private static int[][] census() {
        int[][] ranges = new int[CLASS_COUNT][];
        int[] size = new int[CLASS_COUNT];
        int runClass = -1;
        int runStart = 0;
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            int k = type(cp);
            if (k != runClass) {
                if (runClass >= 0) {
                    ranges[runClass] = append(ranges[runClass], size[runClass], runStart, cp - 1);
                    size[runClass]++;
                }
                runClass = k;
                runStart = cp;
            }
        }
        ranges[runClass] = append(ranges[runClass], size[runClass], runStart, Character.MAX_CODE_POINT);
        size[runClass]++;
        for (int k = 0; k < CLASS_COUNT; k++) {
            ranges[k] = Arrays.copyOf(ranges[k], 2 * size[k]);
        }
        return ranges;
    }

    private static int[] append(int[] ranges, int pair, int lo, int hi) {
        if (ranges == null) {
            ranges = new int[64];
        } else if (2 * pair + 1 >= ranges.length) {
            ranges = Arrays.copyOf(ranges, ranges.length * 2);
        }
        ranges[2 * pair] = lo;
        ranges[2 * pair + 1] = hi;
        return ranges;
    }
}
