package io.github.jemmix.tdfa.core.unicode;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;

/**
 * {@link UnicodeDataProvider} backed by the JDK's bundled Unicode database
 * via {@link java.lang.Character} ({@link Character#getType(int)} and
 * {@link Character.UnicodeScript#of(int)}). Tables are built lazily on first
 * access by scanning all codepoints 0..U+10FFFF; results are cached for the
 * lifetime of the JVM.
 *
 * <p><b>Caveat for strict re2j parity:</b> The JDK's Unicode version follows
 * the JVM and is typically much newer than re2j's frozen Unicode 6.0 tables.
 * This means script/category ranges will diverge from re2j for codepoints
 * assigned after Unicode 6.0 — codepoints that didn't exist then now exist,
 * scripts have been added/extended, etc.
 *
 * <p><b>Fold universe:</b> this provider supplies its own — the
 * {@code java.util.regex} reading ({@link CaseFoldTable#foldRangesJava}:
 * the Turkic İ/ı pair merged into the i-orbit, what a same-JVM
 * {@code java.util.regex} answers under CASE_INSENSITIVE|UNICODE_CASE),
 * for literal/class folds and the {@code \p{...}} fold twin alike. The
 * jur facade's default resolves here; the :re2j facade's default pins
 * the RE2/Go fold universe instead (the Turkic-inert reading,
 * {@link CaseFoldTable#foldRanges} — facade-owned as
 * {@code io.github.jemmix.tdfa.re2j.Re2FoldUniverse}).
 */
final class JdkUnicodeDataProvider implements UnicodeDataProvider {
    static final JdkUnicodeDataProvider INSTANCE = new JdkUnicodeDataProvider();
    private static final int[] ANY_TABLE = new int[]{0, Character.MAX_CODE_POINT};
    /** Join_Control = U+200C ZERO WIDTH NON-JOINER + U+200D ZERO WIDTH JOINER,
     *  frozen to exactly this pair by Unicode stability policy — hardcoded the
     *  same way {@code java.util.regex}'s UCC word predicate hardcodes it. */
    private static final int[] JOIN_CONTROL_TABLE = new int[]{0x200C, 0x200D};

    /** Maps each {@code byte} returned by {@link Character#getType(int)} to its
     *  two-letter Unicode general-category code; index is the byte value. */
    private static final String[] CATEGORY_NAMES = new String[31];

    static {
        CATEGORY_NAMES[Character.UPPERCASE_LETTER] = "Lu";
        CATEGORY_NAMES[Character.LOWERCASE_LETTER] = "Ll";
        CATEGORY_NAMES[Character.TITLECASE_LETTER] = "Lt";
        CATEGORY_NAMES[Character.MODIFIER_LETTER] = "Lm";
        CATEGORY_NAMES[Character.OTHER_LETTER] = "Lo";
        CATEGORY_NAMES[Character.NON_SPACING_MARK] = "Mn";
        CATEGORY_NAMES[Character.ENCLOSING_MARK] = "Me";
        CATEGORY_NAMES[Character.COMBINING_SPACING_MARK] = "Mc";
        CATEGORY_NAMES[Character.DECIMAL_DIGIT_NUMBER] = "Nd";
        CATEGORY_NAMES[Character.LETTER_NUMBER] = "Nl";
        CATEGORY_NAMES[Character.OTHER_NUMBER] = "No";
        CATEGORY_NAMES[Character.SPACE_SEPARATOR] = "Zs";
        CATEGORY_NAMES[Character.LINE_SEPARATOR] = "Zl";
        CATEGORY_NAMES[Character.PARAGRAPH_SEPARATOR] = "Zp";
        CATEGORY_NAMES[Character.CONTROL] = "Cc";
        CATEGORY_NAMES[Character.FORMAT] = "Cf";
        CATEGORY_NAMES[Character.PRIVATE_USE] = "Co";
        CATEGORY_NAMES[Character.SURROGATE] = "Cs";
        CATEGORY_NAMES[Character.DASH_PUNCTUATION] = "Pd";
        CATEGORY_NAMES[Character.START_PUNCTUATION] = "Ps";
        CATEGORY_NAMES[Character.END_PUNCTUATION] = "Pe";
        CATEGORY_NAMES[Character.CONNECTOR_PUNCTUATION] = "Pc";
        CATEGORY_NAMES[Character.OTHER_PUNCTUATION] = "Po";
        CATEGORY_NAMES[Character.MATH_SYMBOL] = "Sm";
        CATEGORY_NAMES[Character.CURRENCY_SYMBOL] = "Sc";
        CATEGORY_NAMES[Character.MODIFIER_SYMBOL] = "Sk";
        CATEGORY_NAMES[Character.OTHER_SYMBOL] = "So";
        CATEGORY_NAMES[Character.INITIAL_QUOTE_PUNCTUATION] = "Pi";
        CATEGORY_NAMES[Character.FINAL_QUOTE_PUNCTUATION] = "Pf";
        CATEGORY_NAMES[Character.UNASSIGNED] = "Cn";
    }

    /** Container categories (one-letter forms). Each maps to its sub-categories. */
    private static final Map<String, String[]> CONTAINERS = new HashMap<>();

    static {
        CONTAINERS.put("L", new String[]{"Lu", "Ll", "Lt", "Lm", "Lo"});
        CONTAINERS.put("M", new String[]{"Mn", "Me", "Mc"});
        CONTAINERS.put("N", new String[]{"Nd", "Nl", "No"});
        CONTAINERS.put("P", new String[]{"Pc", "Pd", "Ps", "Pe", "Pi", "Pf", "Po"});
        CONTAINERS.put("S", new String[]{"Sm", "Sc", "Sk", "So"});
        CONTAINERS.put("C", new String[]{"Cc", "Cf", "Co", "Cs", "Cn"});
        CONTAINERS.put("Z", new String[]{"Zs", "Zl", "Zp"});
        CONTAINERS.put("LC", new String[]{"Lu", "Ll", "Lt"}); // the cased-letter container
    }

    /** The {@code (?u)} word set's Alphabetic, by a key no pattern spells:
     *  {@code \p{Alpha}} is java's ASCII family. */
    private static final String ALPHABETIC_KEY = "#alphabetic"; // no pattern can spell it

    /** java.util.regex's ASCII family behind {@code \p{Lower}} and friends:
     *  the exact-case names, bare or behind {@code Is} (live-JDK probed: every
     *  other spelling rejects). */
    private static final Map<String, int[]> POSIX = new HashMap<>();

    /** java's {@code L1}: {@code [\x00-\xFF]}, the whole Latin-1 range
     *  (live-JDK probed — not the Latin_1_Supplement block, which starts at
     *  U+0080). */
    private static final int[] L1 = {0, 0xFF};

    /** java's {@code IsWhitespace} = its {@code IsWhite_Space} (live-JDK
     *  probed): U+0009-000D, U+0020, U+0085, U+00A0, U+1680, U+2000-200A,
     *  U+2028, U+2029, U+202F, U+205F, U+3000 — the Unicode property, which
     *  is neither {@link Character#isWhitespace} nor
     *  {@link Character#isSpaceChar} (those admit U+001C-001F, or miss
     *  U+0085). */
    private static final int[] JAVA_WHITESPACE = {0x09, 0x0D, 0x20, 0x20, 0x85, 0x85, 0xA0, 0xA0, 0x1680, 0x1680,
        0x2000, 0x200A, 0x2028, 0x2029, 0x202F, 0x202F, 0x205F, 0x205F, 0x3000, 0x3000};

    private static final Map<String, int[]> DERIVED_TABLES = new ConcurrentHashMap<>();
    /** The {@code javaXxx} classes: java's own {@link Character} predicates,
     *  exact names (the rest of {@code Character}'s {@code isXxx} methods are
     *  not property names there). Derived from this JVM's {@link Character}
     *  by reflection — the same methods java's own classes consult. */
    private static final Map<String, String> JAVA_CLASSES = new HashMap<>();

    private static final Map<String, Method> CHARACTER_IS_METHODS = new ConcurrentHashMap<>();

    static {
        POSIX.put("Lower", new int[]{'a', 'z'});
        POSIX.put("Upper", new int[]{'A', 'Z'});
        POSIX.put("ASCII", new int[]{0, 0x7F});
        POSIX.put("Alnum", new int[]{'0', '9', 'A', 'Z', 'a', 'z'});
        POSIX.put("Alpha", new int[]{'A', 'Z', 'a', 'z'});
        POSIX.put("Digit", new int[]{'0', '9'});
        POSIX.put("Graph", new int[]{0x21, 0x7E});
        POSIX.put("Blank", new int[]{'\t', '\t', ' ', ' '});
        POSIX.put("Print", new int[]{0x20, 0x7E});
        POSIX.put("Cntrl", new int[]{0, 0x1F, 0x7F, 0x7F});
        POSIX.put("XDigit", new int[]{'0', '9', 'A', 'F', 'a', 'f'});
        POSIX.put("Space", new int[]{'\t', '\r', ' ', ' '}); // \t\n\u000B\f\r and the space
        // java's PUNCT: the ASCII punctuation and symbols
        StringBuilder punct = new StringBuilder();
        for (int c = 0x21; c < 0x7F; c++) {
            if (!Character.isLetterOrDigit(c)) {
                punct.append((char) c);
            }
        }
        int[] pr = new int[punct.length() * 2];
        for (int i = 0; i < punct.length(); i++) {
            pr[2 * i] = pr[2 * i + 1] = punct.charAt(i);
        }
        POSIX.put("Punct", pr);
    }

    static {
        for (String suffix : new String[]{"LowerCase", "UpperCase", "TitleCase", "Digit", "Defined", "Letter",
            "LetterOrDigit", "JavaIdentifierStart", "JavaIdentifierPart", "UnicodeIdentifierStart",
            "UnicodeIdentifierPart", "IdentifierIgnorable", "SpaceChar", "Whitespace", "Mirrored", "ISOControl",
            "Alphabetic", "Ideographic"}) {
            JAVA_CLASSES.put("java" + suffix, suffix);
        }
    }

    private volatile Map<String, int[]> scripts;
    private volatile Map<String, int[]> categories;
    private volatile Map<String, int[]> foldTables;
    private volatile int[] alphabetic;
    /** The fold-closing sources discovered from the live oracle (see
     *  {@link #RANGE_FOLD_CLOSURE}), sorted; their matched inputs in
     *  parallel. Lazy one-time discovery. */
    private volatile int[] closingSrcs;
    private volatile int[][] closingExtras;
    private final Map<Character.UnicodeBlock, int[]> blocks = new ConcurrentHashMap<>();
    private volatile List<Character.UnicodeBlock> allBlocks;

    /** JDK 26's regex added the member-side image clause to CI ranges
     *  ({@code i} matching {@code [İ-İ9]}); older regexen test the input's
     *  images only. This provider BRIDGES the live oracle (its declared
     *  role), so the reading is probed once from THIS JVM's
     *  java.util.regex rather than hard-coded — the same-JVM contract the
     *  fold universe already follows. */
    private static final boolean RANGE_MEMBER_SIDE = probe("[\u0130-\u0139]", "i");

    /** JDK 26's regex also admits the {@code toLower(toUpper(c))} image
     *  (final sigma reaching {@code [σ-σ]}); older regexen stop at
     *  toUpper. Probed the same way. */
    private static final boolean RANGE_DOUBLE_MAP = probe("[\u03C3-\u03C3]", "\u03C2");

    /** JDK 26's regex closes CI ranges by their members' whole fold
     * ORBITS (the new CaseFolding.getClassRangeClosingCharacters clause):
     * CAPITAL OMEGA reaches a range containing OHM SIGN through the
     * Ω/ω/OHM fold group though neither image of Ω lands in it. Older
     * regexen test images only. Probed the same way. */
    private static final boolean RANGE_FOLD_CLOSURE = probe("[\u2126-\u2126]", "\u03A9");

    private JdkUnicodeDataProvider() {
    }

    private static boolean probe(String rangeClass, String input) {
        try {
            return Pattern.compile(rangeClass, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(input)
                .matches();
        } catch (RuntimeException e) {
            return false; // unprobeable shapes fall back to the classic reading
        }
    }

    @Override
    public int[] alphabeticTable() {
        return alphabetic();
    }

    @Override
    public int[] tableFor(String name) {
        if ("Any".equals(name)) {
            return ANY_TABLE;
        }
        if ("Join_Control".equals(name)) {
            return JOIN_CONTROL_TABLE;
        }
        // The (?u) word set's Alphabetic (a derived property, no spelling in
        // java): an internal key, so that the bare \p{Alpha} below can be
        // java's ASCII family.
        if (ALPHABETIC_KEY.equals(name)) {
            return alphabetic();
        }
        // The grapheme-break inputs (UAX #29). The break CLASSES are the
        // JDK's own reading (java.util.regex does not consult the property
        // data; JdkGraphemeBreak derives them from this JVM's Character
        // data, the parity contract of the jur facade's \X and \b{g}); the
        // Indic conjunct roles have no public Character surface, so core
        // carries the baked snapshot table for those.
        if (name.startsWith("gcb.")) {
            return JdkGraphemeBreak.tableFor(name);
        }
        if (name.startsWith("incb.")) {
            return GraphemeBreakTables.tableFor(name);
        }
        int[] posix = POSIX.get(name);
        if (posix != null) {
            return posix;
        }
        // Everything below is derived by sweeping the code point space
        // (Character predicates, blocks, scripts): computed once per name.
        int[] derived = DERIVED_TABLES.get(name);
        if (derived != null) {
            return derived;
        }
        derived = deriveTable(name);
        if (derived == null) {
            return null;
        }
        int[] computed = derived;
        return DERIVED_TABLES.computeIfAbsent(name, k -> computed); // the first writer's instance wins
    }

    private int[] deriveTable(String name) {
        Map<String, int[]> cats = categories();
        int[] t = cats.get(name);
        if (t != null) {
            return t;
        }
        // property = value: general_category / gc, Script / sc, Block / blk
        int eq = name.indexOf('=');
        if (eq > 0) {
            String prop = name.substring(0, eq), value = name.substring(eq + 1);
            // the property names are case-insensitive; the values are not
            switch (prop.toLowerCase(Locale.ROOT)) {
                case "general_category" :
                case "gc" :
                    return categories().get(value); // the two-letter codes, exact case
                case "script" :
                case "sc" :
                    return scriptFor(value);
                case "block" :
                case "blk" :
                    return blockFor(value);
                default :
                    return null;
            }
        }
        // \p{javaXxx}: java's own sixteen Character predicates, exact name
        String javaClass = JAVA_CLASSES.get(name);
        if (javaClass != null) {
            return javaPredicate(javaClass);
        }
        if (name.equals("L1")) {
            return L1;
        }
        if (name.length() <= 2) {
            return null;
        }
        // In<name>: a block. Is<name>: a POSIX-family name
        // (the Unicode reading where java has one), a category code, a script
        // or a binary property.
        String rest = name.substring(2);
        if (name.startsWith("In")) {
            return blockFor(rest); // blocks only (InGreek is the Greek block; InLatin is no name)
        }
        if (name.startsWith("Is")) {
            return isNamed(rest);
        }
        // The engine's own extension, kept from the re2j lineage (Go, PCRE
        // and ICU spell it so too): a bare script name, exact-case. java has
        // no such spelling — \p{Greek} rejects there.
        return scripts().get(name);
    }

    /** A script by name or four-letter code, any case and either separator
     *  spelling ({@link Character.UnicodeScript#forName}); null when there is
     *  no such script. */
    private int[] scriptFor(String value) {
        Character.UnicodeScript script;
        try {
            script = Character.UnicodeScript.forName(value.replace(' ', '_').replace('-', '_'));
        } catch (IllegalArgumentException e) {
            return null;
        }
        int[] t = scripts().get(toScriptName(script.name()));
        return t != null ? t : new int[0]; // a script with no code point assigned
    }

    /** Every block this JVM assigns a code point to, in code point order. */
    private List<Character.UnicodeBlock> allBlocks() {
        List<Character.UnicodeBlock> out = allBlocks;
        if (out == null) {
            synchronized (this) {
                out = allBlocks;
                if (out == null) {
                    Map<Character.UnicodeBlock, Boolean> seen = new LinkedHashMap<>();
                    for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
                        Character.UnicodeBlock b = Character.UnicodeBlock.of(cp);
                        if (b != null) {
                            seen.putIfAbsent(b, Boolean.TRUE);
                        }
                    }
                    out = new ArrayList<>(seen.keySet());
                    allBlocks = out;
                }
            }
        }
        return out;
    }

    /** A block by name, any case and either separator spelling; null when no
     *  block of that name exists. */
    private int[] blockFor(String value) {
        Character.UnicodeBlock block = null;
        try {
            block = Character.UnicodeBlock.forName(value); // throws on no such block
        } catch (IllegalArgumentException e) {
            block = null;
        }
        if (block == null) {
            // forName is case-sensitive on the enum name: match the name
            // with its separators squeezed out, over the blocks this JVM has
            String wanted = squeeze(value);
            for (Character.UnicodeBlock b : allBlocks()) {
                if (squeeze(b.toString()).equals(wanted)) {
                    block = b;
                    break;
                }
            }
        }
        return block == null ? null : blockOf(block);
    }

    /** A name with its separators gone, lowercased. */
    private static String squeeze(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c != '_' && c != '-' && c != ' ') {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    /** {@code Is<name>}: the names java answers, live-JDK probed. Where java
     *  has a Unicode reading of a POSIX name it is this one ({@code IsLower}
     *  is Unicode lowercase, {@code IsAlpha} Unicode alphabetic); the others
     *  stay the ASCII tables. */
    private int[] isNamed(String rest) {
        // Names behind Is are matched with their separators squeezed out and
        // in any case (live-JDK probed: IsSPACE, IsWhiteSpace and
        // IsNoncharacterCodePoint all resolve); the category codes keep
        // their case.
        switch (squeeze(rest)) {
            case "lower" :
            case "lowercase" :
                return rangesOf(Character::isLowerCase);
            case "upper" :
            case "uppercase" :
                return rangesOf(Character::isUpperCase);
            case "titlecase" :
                return categories().get("Lt");
            case "alnum" :
                return rangesOf(cp -> Character.isAlphabetic(cp) || Character.isDigit(cp));
            case "alpha" :
                return alphabetic();
            case "punct" :
                return rangesOf(JdkUnicodeDataProvider::isPunctuation);
            case "print" :
                return rangesOf(JdkUnicodeDataProvider::isPrint);
            case "graph" :
                return rangesOf(cp -> isPrint(cp) && Character.getType(cp) != Character.SPACE_SEPARATOR);
            case "cntrl" :
            case "control" :
                return categories().get("Cc");
            case "digit" :
                return rangesOf(Character::isDigit);
            case "xdigit" :
            case "hexdigit" :
                return rangesOf(JdkUnicodeDataProvider::isJavaHexDigit);
            case "space" :
            case "whitespace" :
                return JAVA_WHITESPACE;
            case "blank" :
                return rangesOf(cp -> Character.getType(cp) == Character.SPACE_SEPARATOR || cp == '\t');
            case "l1" :
                return L1;
            default :
                break;
        }
        int[] t = POSIX.get(rest); // ASCII: the exact-case name java kept ASCII-only
        if (t != null) {
            return t;
        }
        t = categories().get(rest);
        if (t != null) {
            return t;
        }
        t = scriptFor(rest);
        return t != null ? t : binaryProperty(rest);
    }

    private int[] blockOf(Character.UnicodeBlock block) {
        // of() is null off the assigned ranges: the block is the receiver.
        return blocks.computeIfAbsent(block, b -> rangesOf(cp -> b.equals(Character.UnicodeBlock.of(cp))));
    }

    /** {@link Character}'s static boolean {@code isXxx(int)} predicates,
     *  called by reflection (some postdate the Java 8 floor this module
     *  compiles at): the word set, the binary properties and the javaXxx
     *  classes all read them. */
    private int[] javaPredicate(String suffix) {
        return rangesOf(cp -> {
            try {
                return (boolean) CHARACTER_IS_METHODS.computeIfAbsent(suffix, key -> {
                    try {
                        Method m = Character.class.getMethod("is" + key, int.class);
                        if (m.getReturnType() != boolean.class || !Modifier.isStatic(m.getModifiers())) {
                            throw new IllegalStateException(
                                "Character.is" + key + " is not a static boolean predicate");
                        }
                        return m;
                    } catch (NoSuchMethodException e) {
                        throw new IllegalStateException("no Character.is" + key + "(int)", e);
                    }
                }).invoke(null, cp);
            } catch (InvocationTargetException | IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** The binary properties java names behind {@code Is} (live-JDK probed:
     *  the UCD names it accepts, plus Letter, Cntrl and Control). */
    private int[] binaryProperty(String name) {
        switch (squeeze(name)) { // java spells these with or without underscores
            case "alphabetic" :
                return alphabetic();
            case "letter" :
                return categories().get("L");
            case "cntrl" :
            case "control" :
                return categories().get("Cc");
            case "assigned" :
                return rangesOf(cp -> Character.getType(cp) != Character.UNASSIGNED);
            case "lowercase" :
                return rangesOf(Character::isLowerCase);
            case "uppercase" :
                return rangesOf(Character::isUpperCase);
            case "whitespace" :
                return JAVA_WHITESPACE;
            case "hexdigit" :
                return rangesOf(JdkUnicodeDataProvider::isJavaHexDigit);
            case "ideographic" :
                return rangesOf(Character::isIdeographic);
            case "joincontrol" :
                return JOIN_CONTROL_TABLE;
            case "noncharactercodepoint" :
                return rangesOf(cp -> (cp >= 0xFDD0 && cp <= 0xFDEF) || (cp & 0xFFFE) == 0xFFFE);
            case "emoji" :
                return javaPredicate("Emoji");
            case "emojipresentation" :
                return javaPredicate("EmojiPresentation");
            case "emojimodifier" :
                return javaPredicate("EmojiModifier");
            case "emojimodifierbase" :
                return javaPredicate("EmojiModifierBase");
            case "emojicomponent" :
                return javaPredicate("EmojiComponent");
            case "extendedpictographic" :
                return javaPredicate("ExtendedPictographic");
            default :
                return null;
        }
    }

    /** The general category P: DASH (20) through OTHER_PUNCTUATION (24), plus
     *  the two quote categories (29, 30), which sit outside that run. */
    private static boolean isPunctuation(int cp) {
        int type = Character.getType(cp);
        return (type >= Character.DASH_PUNCTUATION && type <= Character.OTHER_PUNCTUATION)
            || type == Character.INITIAL_QUOTE_PUNCTUATION || type == Character.FINAL_QUOTE_PUNCTUATION;
    }

    /** java's {@code IsPrint} (live-JDK probed): an assigned code point that
     *  is not a control, a surrogate, or a line/paragraph separator. */
    private static boolean isPrint(int cp) {
        int type = Character.getType(cp);
        return type != Character.CONTROL && type != Character.SURROGATE && type != Character.UNASSIGNED
            && type != Character.LINE_SEPARATOR && type != Character.PARAGRAPH_SEPARATOR;
    }

    /** java's {@code IsXDigit} / {@code IsHex_Digit} (live-JDK probed): the
     *  ASCII hex digits, the fullwidth digits and the fullwidth A-F/a-f. */
    private static boolean isJavaHexDigit(int cp) {
        return Character.isDigit(cp) || (cp >= 'A' && cp <= 'F') || (cp >= 'a' && cp <= 'f')
            || (cp >= 0xFF21 && cp <= 0xFF26) || (cp >= 0xFF41 && cp <= 0xFF46);
    }

    /** The runs of code points a predicate holds for, over the whole space. */
    private static int[] rangesOf(IntPredicate holds) {
        ArrayList<int[]> ranges = new ArrayList<>();
        int start = -1;
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            if (holds.test(cp)) {
                if (start < 0) {
                    start = cp;
                }
            } else if (start >= 0) {
                ranges.add(new int[]{start, cp - 1});
                start = -1;
            }
        }
        if (start >= 0) {
            ranges.add(new int[]{start, Character.MAX_CODE_POINT});
        }
        return flatten(ranges);
    }

    // ---- Alphabetic (derived property, not a general category) ----

    /** Lazily-built Unicode {@code Alphabetic} table (letters + letter
     *  numbers + Other_Alphabetic contributions, e.g. U+24B6). */
    private int[] alphabetic() {
        int[] t = alphabetic;
        if (t == null) {
            synchronized (this) {
                t = alphabetic;
                if (t == null) {
                    t = buildAlphabeticTable();
                    alphabetic = t;
                }
            }
        }
        return t;
    }

    /** Contiguous runs of {@link Character#isAlphabetic(int)} — the JDK's
     *  spelling of the Unicode Alphabetic property, so the default universe's
     *  {@code (?u)} word set matches a same-JVM {@code java.util.regex} UCC
     *  oracle by construction. */
    private static int[] buildAlphabeticTable() {
        ArrayList<int[]> ranges = new ArrayList<>();
        int start = -1;
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            if (Character.isAlphabetic(cp)) {
                if (start < 0) {
                    start = cp;
                }
            } else if (start >= 0) {
                ranges.add(new int[]{start, cp - 1});
                start = -1;
            }
        }
        if (start >= 0) {
            ranges.add(new int[]{start, Character.MAX_CODE_POINT});
        }
        return flatten(ranges);
    }

    @Override
    public boolean suppliesFoldUniverse() {
        return true;
    }

    @Override
    public int[] foldCounterparts(int cp) {
        return CaseFoldTable.foldRangesJava(cp);
    }

    /**
     * The java.util.regex RANGE reading (see
     * {@link CaseFoldTable#javaRangeFoldExtras}): java's case-insensitive
     * ranges test the INPUT's simple-case images against the raw member
     * range — NOT the member orbit closure the single/literal path uses —
     * so e.g. {@code [H-K]} rejects İ while {@code [I]} admits it
     * (live-JDK probed; the asymmetry is java.util.regex's own).
     */
    @Override
    public boolean suppliesRangeFoldSemantics() {
        return true;
    }

    @Override
    public int[] rangeFoldCounterparts(int lo, int hi) {
        int[] base = CaseFoldTable.javaRangeFoldExtras(lo, hi, RANGE_MEMBER_SIDE, RANGE_DOUBLE_MAP);
        if (!RANGE_FOLD_CLOSURE) {
            return base;
        }
        int[] closing = rangeClosingExtras(lo, hi);
        if (closing.length == 0) {
            return base;
        }
        int[] out = new int[base.length + closing.length];
        System.arraycopy(base, 0, out, 0, base.length);
        System.arraycopy(closing, 0, out, base.length, closing.length);
        return out; // duplicates fine: the class range-set merges
    }

    @Override
    public int[] foldTableFor(String name) {
        int[] table = tableFor(name);
        if (table == null) {
            return null;
        }
        // Per-map lock discipline: the map reference is volatile (safe
        // publication); the map itself is only ever read/written under
        // synchronized(ft) — a dedicated monitor, finer than the provider
        // singleton. First-creation double-checks under synchronized(this).
        Map<String, int[]> ft = foldTables;
        if (ft == null) {
            synchronized (this) {
                ft = foldTables;
                if (ft == null) {
                    ft = new HashMap<>();
                    foldTables = ft;
                }
            }
        }
        synchronized (ft) {
            int[] cached = ft.get(name);
            if (cached != null) {
                return cached.length == 0 ? null : cached;
            }
            int[] result = CaseFoldTable.expandByFold(table, CaseFoldTable::foldRangesJava);
            ft.put(name, result == null ? new int[0] : result);
            return result;
        }
    }

    /**
     * Build fold counterpart ranges for the given property table: codepoints NOT in
     * the table that are case-fold-equivalent (per {@code foldFn}'s reading)
     * to a codepoint that IS in the table. The fold relation is symmetric and
     * includes multi-member groups (s/S/ſ, k/K/K), so both directions are
     * covered: for {@code \p{Lu}} this adds the lowercase counterparts ('a'
     * for 'A'), for {@code \p{Ll}} the uppercase ones ('A' for 'a'), and for
     * either the extra group members (ſ for s/S).
     *
     * <p>BMP only, matching the other tables' fold scope.
     */

    // ---- category tables ----

    private Map<String, int[]> categories() {
        Map<String, int[]> m = categories;
        if (m == null) {
            synchronized (this) {
                m = categories;
                if (m == null) {
                    m = buildCategoryTables();
                    categories = m;
                }
            }
        }
        return m;
    }

    private static Map<String, int[]> buildCategoryTables() {
        // Bucket codepoints by category.
        Map<Byte, ArrayList<int[]>> byType = new HashMap<>();
        byte prevType = -1;
        int start = -1;
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            byte t = (byte) Character.getType(cp);
            if (t == prevType) {
                continue;
            }
            if (prevType >= 0 && start >= 0) {
                byType.computeIfAbsent(prevType, k -> new ArrayList<>()).add(new int[]{start, cp - 1});
            }
            prevType = t;
            start = cp;
        }
        if (prevType >= 0) {
            byType.computeIfAbsent(prevType, k -> new ArrayList<>()).add(new int[]{start, Character.MAX_CODE_POINT});
        }
        // Flatten per-category.
        Map<String, int[]> out = new HashMap<>();
        for (Map.Entry<Byte, ArrayList<int[]>> e : byType.entrySet()) {
            String name = CATEGORY_NAMES[e.getKey()];
            if (name == null) {
                continue;
            } // unused type byte
            out.put(name, flatten(e.getValue()));
        }
        // Build containers by merging sub-category ranges.
        for (Map.Entry<String, String[]> e : CONTAINERS.entrySet()) {
            ArrayList<int[]> merged = new ArrayList<>();
            for (String sub : e.getValue()) {
                int[] r = out.get(sub);
                if (r == null) {
                    continue;
                }
                for (int i = 0; i < r.length; i += 2) {
                    merged.add(new int[]{r[i], r[i + 1]});
                }
            }
            out.put(e.getKey(), flatten(merged));
        }
        return out;
    }

    // ---- script tables ----

    private Map<String, int[]> scripts() {
        Map<String, int[]> m = scripts;
        if (m == null) {
            synchronized (this) {
                m = scripts;
                if (m == null) {
                    m = buildScriptTables();
                    scripts = m;
                }
            }
        }
        return m;
    }

    private static Map<String, int[]> buildScriptTables() {
        Map<Character.UnicodeScript, ArrayList<int[]>> byScript = new HashMap<>();
        Character.UnicodeScript prev = null;
        int start = -1;
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            Character.UnicodeScript s = Character.UnicodeScript.of(cp);
            if (s == prev) {
                continue;
            }
            if (prev != null && start >= 0) {
                byScript.computeIfAbsent(prev, k -> new ArrayList<>()).add(new int[]{start, cp - 1});
            }
            prev = s;
            start = cp;
        }
        if (prev != null) {
            byScript.computeIfAbsent(prev, k -> new ArrayList<>()).add(new int[]{start, Character.MAX_CODE_POINT});
        }
        Map<String, int[]> out = new HashMap<>();
        for (Map.Entry<Character.UnicodeScript, ArrayList<int[]>> e : byScript.entrySet()) {
            // JDK enum: OLD_SOUTH_ARABIAN → re2j: Old_South_Arabian
            out.put(toScriptName(e.getKey().name()), flatten(e.getValue()));
        }
        return out;
    }

    /** {@code OLD_SOUTH_ARABIAN → Old_South_Arabian}. */
    private static String toScriptName(String enumName) {
        StringBuilder sb = new StringBuilder(enumName.length());
        boolean atWordStart = true;
        for (int i = 0; i < enumName.length(); i++) {
            char c = enumName.charAt(i);
            if (c == '_') {
                sb.append('_');
                atWordStart = true;
                continue;
            }
            if (atWordStart) {
                sb.append(c);
                atWordStart = false;
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    // ---- helpers ----

    private static int[] flatten(List<int[]> ranges) {
        // Merge adjacent / overlapping ranges, then flatten.
        ranges.sort((a, b) -> Integer.compare(a[0], b[0]));
        ArrayList<int[]> merged = new ArrayList<>();
        for (int[] r : ranges) {
            if (!merged.isEmpty()) {
                int[] last = merged.get(merged.size() - 1);
                if (r[0] <= last[1] + 1) {
                    last[1] = Math.max(last[1], r[1]);
                    continue;
                }
            }
            merged.add(new int[]{r[0], r[1]});
        }
        int[] flat = new int[merged.size() * 2];
        for (int i = 0; i < merged.size(); i++) {
            flat[2 * i] = merged.get(i)[0];
            flat[2 * i + 1] = merged.get(i)[1];
        }
        return flat;
    }

    /**
     * JDK 26's closing-characters clause for one compile range: a member
     * with an EXPANDED case relation (OHM SIGN, ı, ς, the Cyrillic
     * historical letters, ...) admits the case-relatives of its expansion
     * target even when neither image of the input lands in the range —
     * and ONLY those: the relation is directional ({@code [Ω-Ω]} does NOT
     * admit OHM SIGN back). The JDK's entry table is internal data, so it
     * is DISCOVERED from the live oracle once per JVM: every codepoint
     * whose java-reading fold orbit contains a member the image test
     * would not match against the single-member range is probed, and the
     * oracle's verdict defines the extras — future JDK entries surface
     * automatically wherever the fold table knows the group.
     */
    private int[] rangeClosingExtras(int lo, int hi) {
        int[] srcs = closingSrcs;
        int[][] extras = closingExtras;
        if (srcs == null) {
            synchronized (this) {
                if (closingSrcs == null) {
                    discoverClosingEntries();
                }
                srcs = closingSrcs;
                extras = closingExtras;
            }
        }
        int n = 0;
        int[] out = new int[16];
        for (int m = lo; m <= hi; m++) {
            int i = Arrays.binarySearch(srcs, m);
            if (i < 0) {
                continue;
            }
            for (int v : extras[i]) {
                if (v < lo || v > hi) {
                    if (n == out.length) {
                        out = Arrays.copyOf(out, out.length * 2);
                    }
                    out[n++] = v;
                }
            }
        }
        return Arrays.copyOf(out, n);
    }

    private void discoverClosingEntries() {
        // candidate pass: every codepoint with a java-reading fold orbit
        // is examined locally; only sources with an orbit member the image
        // test would miss reach the live probe
        HashMap<Integer, IntList> found = new HashMap<>();
        for (int cp = 0; cp <= Character.MAX_CODE_POINT; cp++) {
            int[] orbit = CaseFoldTable.foldRangesJava(cp);
            if (orbit == null) {
                continue;
            }
            boolean special = false;
            for (int oi = 0; oi < orbit.length && !special; oi += 2) {
                for (int o = orbit[oi]; o <= orbit[oi + 1]; o++) {
                    if (o != cp && !imageMatch(o, cp, cp)) {
                        special = true;
                        break;
                    }
                }
            }
            if (!special) {
                continue;
            }
            IntList ex = null;
            for (int oi = 0; oi < orbit.length; oi += 2) {
                for (int o = orbit[oi]; o <= orbit[oi + 1]; o++) {
                    if (o == cp || imageMatch(o, cp, cp) || !probe(singleRange(cp), codepointOf(o))) {
                        continue;
                    }
                    if (ex == null) {
                        ex = new IntList();
                    }
                    ex.add(o);
                }
            }
            if (ex != null && ex.size > 0) {
                found.put(cp, ex);
            }
        }
        int[] srcs = new int[found.size()];
        int[][] extras = new int[found.size()][];
        int i = 0;
        for (Map.Entry<Integer, IntList> e : found.entrySet()) {
            srcs[i] = e.getKey();
            extras[i] = e.getValue().trimmed();
            i++;
        }
        Integer[] idx = new Integer[found.size()];
        for (int j = 0; j < idx.length; j++) {
            idx[j] = j;
        }
        Arrays.sort(idx, (x, y) -> Integer.compare(srcs[x], srcs[y]));
        int[] s2 = new int[srcs.length];
        int[][] e2 = new int[extras.length][];
        for (int j = 0; j < idx.length; j++) {
            s2[j] = srcs[idx[j]];
            e2[j] = extras[idx[j]];
        }
        closingSrcs = s2;
        closingExtras = e2;
    }

    /** java's CI range image test for input {@code o} against the
     *  single-member range {@code [r, r]}: toUpper or toLower∘toUpper in
     *  range (the doubleMap clause is the same composition). */
    private static boolean imageMatch(int o, int rLo, int rHi) {
        int up = Character.toUpperCase(o);
        int lo = Character.toLowerCase(up);
        return (up >= rLo && up <= rHi) || (lo >= rLo && lo <= rHi);
    }

    private static String singleRange(int cp) {
        StringBuilder sb = new StringBuilder(14);
        sb.append('[');
        appendCodepoint(sb, cp);
        sb.append('-');
        appendCodepoint(sb, cp);
        sb.append(']');
        return sb.toString();
    }

    private static String codepointOf(int cp) {
        StringBuilder sb = new StringBuilder(2);
        appendCodepoint(sb, cp);
        return sb.toString();
    }

    private static void appendCodepoint(StringBuilder sb, int cp) {
        if (Character.isBmpCodePoint(cp)) {
            sb.append((char) cp);
        } else {
            sb.append(Character.highSurrogate(cp));
            sb.append(Character.lowSurrogate(cp));
        }
    }

    /** Tiny primitive growable list (init-path only). */
    private static final class IntList {
        int[] a = new int[4];
        int size;

        void add(int v) {
            if (size == a.length) {
                a = Arrays.copyOf(a, a.length * 2);
            }
            a[size++] = v;
        }

        int[] trimmed() {
            return Arrays.copyOf(a, size);
        }
    }
}