package io.github.jemmix.tdfa.core.unicode;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * Pluggable source of Unicode property/script tables for {@code \p{...}} and
 * {@code \P{...}} regex syntax. Implementations return flattened {@code int[]}
 * ranges (lo0, hi0, lo1, hi1, ...; hi inclusive) for a given property name,
 * or {@code null} if the name is unknown.
 *
 * <h2>Supported names</h2>
 * re2j (and our compat target) accepts:
 * <ul>
 *   <li>{@code "Any"} — all codepoints (0..U+10FFFF)</li>
 *   <li>General categories: two-letter ({@code Lu}, {@code Nd}, {@code Ps}, ...)
 *       and one-letter containers ({@code L}, {@code N}, {@code M}, {@code P},
 *       {@code S}, {@code C}, {@code Z})</li>
 *   <li>Scripts: {@code Latin}, {@code Greek}, {@code Han}, {@code Old_South_Arabian}, ...</li>
 * </ul>
 * tdfa additionally consults two derived properties for the Unicode-aware
 * {@code \w}/{@code \b} set (returning {@code null} for them is legal — the
 * parser then approximates, see {@code Parser.computeUnicodeWordRanges}):
 * <ul>
 *   <li>the Unicode {@code Alphabetic} derived property — {@link #alphabeticTable()}
 *       (a provider may key it {@code "Alpha"}, as the generated ones do; the
 *       JDK-reading provider keeps that spelling for java's ASCII family)</li>
 *   <li>{@code "Join_Control"} — U+200C/U+200D</li>
 * </ul>
 *
 * <h2>Selection</h2>
 * Resolved at first use via {@link UnicodeProviders#get()} based on the
 * system property {@value UnicodeProviders#PROPERTY_NAME}. Built-in value:
 * {@code "jdk"} (default; backed by {@link java.lang.Character}); any other
 * value is treated as a fully-qualified class name implementing this interface.
 *
 * <h2>Thread-safety</h2>
 * Implementations must be safe for concurrent use after initialisation; the
 * framework caches a single instance once resolved.
 *
 * <h2>Serialization convention</h2>
 * A provider pinned via {@code Pattern.compile(regex, flags, factory, provider)}
 * travels across Java serialization as its CLASS NAME; on read it is resolved
 * by, in order: (1) a {@code static UnicodeDataProvider provider()} method
 * (the shape of the shipped pinned-table providers — singletons), or (2) a
 * public no-arg constructor. Implementations intended for pinned,
 * serializable patterns should expose one of the two; resolution failure
 * throws {@link java.io.InvalidObjectException} rather than silently
 * falling back to different Unicode tables.
 */
public interface UnicodeDataProvider {

    /** java.util.regex's POSIX family names, exact-case — the ones the
     *  {@code (?u)} / {@code UNICODE_CHARACTER_CLASS} flag re-reads by their
     *  Unicode predicates (the {@code Is} spelling of the same name). */
    Set<String> POSIX_FAMILY = Collections.unmodifiableSet(new HashSet<>(Arrays.asList("Lower", "Upper", "ASCII",
        "Alnum", "Alpha", "Digit", "Punct", "Graph", "Blank", "Print", "Cntrl", "XDigit", "Space")));
    /**
     * Flattened lo/hi ranges for the named property, or {@code null} if the
     * name is unknown. The name is matched as-is (case-sensitive, no
     * normalisation) to mirror re2j semantics — e.g. {@code "Greek"} but not
     * {@code "greek"} or {@code "grek"}.
     */
    int[] tableFor(String name);

    /**
     * Case-fold counterpart ranges for the named property — codepoints that
     * fold (via simple case folding) into a codepoint of the named property.
     * Used to implement case-insensitive {@code \p{X}}. May return
     * {@code null} to indicate "no fold table; treat as identical to
     * {@link #tableFor(String)}" — i.e. no extra codepoints gained by
     * case folding.
     */

    /**
     * The Unicode {@code Alphabetic} derived property — the {@code (?u)} word
     * set's letter component. A separate entry point because the name is
     * this engine's, not a property spelling: the JDK-reading provider keeps
     * {@code "Alpha"} for java's ASCII family.
     */
    default int[] alphabeticTable() {
        return tableFor("Alpha");
    }

    int[] foldTableFor(String name);

    /**
     * Whether this provider supplies its own simple-case-fold universe for
     * literal and class folding under case-insensitive mode (see
     * {@link #foldCounterparts(int)}). When {@code false}, the parser folds
     * via its built-in JDK-derived universe
     * (see {@link CaseFoldTable#foldRanges(int)}).
     *
     * <p>Providers that pin a Unicode snapshot (or bridge a live oracle)
     * should return {@code true} so folding is pinned with it — otherwise the
     * fold universe floats with the runtime JDK while {@code \p{...}} tables
     * stay frozen, and the two disagree on every codepoint the snapshot
     * predates.
     */
    default boolean suppliesFoldUniverse() {
        return false;
    }

    /**
     * Case-fold counterparts of {@code cp} under this provider's simple-case-
     * fold universe: flattened lo/hi ranges covering every codepoint
     * fold-equivalent to {@code cp} (including {@code cp} itself), or
     * {@code null} when {@code cp} has no counterparts beyond itself. Only
     * consulted when {@link #suppliesFoldUniverse()} returns {@code true};
     * the default implementation is unreachable.
     */
    default int[] foldCounterparts(int cp) {
        return null;
    }

    /**
     * Whether this provider also pins the case-insensitive RANGE semantics
     * (see {@link #rangeFoldCounterparts(int, int)}): the extra codepoints a
     * CI range {@code [lo-hi]} matches beyond its members. When
     * {@code false}, the parser applies the per-member orbit closure of
     * {@link #foldCounterparts(int)} to ranges too (the RE2-lineage
     * reading — re2j's own parser folds every range codepoint).
     */
    default boolean suppliesRangeFoldSemantics() {
        return false;
    }

    /**
     * Extra codepoints matched by the case-insensitive range
     * {@code [lo-hi]} under this provider's reading — the compile-time
     * transpose of the oracle's per-input range test. Unsorted, may include
     * codepoints inside the range (callers union); possibly EMPTY — an
     * empty result means the reading applies and admits no extras (the
     * caller must NOT fall back to another fold), while {@code null} means
     * the semantics do not apply (the caller's usual fold serves). Only
     * consulted when {@link #suppliesRangeFoldSemantics()} returns
     * {@code true}; the default implementation is unreachable.
     */
    default int[] rangeFoldCounterparts(int lo, int hi) {
        return null;
    }
}
