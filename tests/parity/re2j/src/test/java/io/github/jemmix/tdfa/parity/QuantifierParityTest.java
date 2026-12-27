package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * Quantifier parity: greedy, lazy, bounded repetition, alternation priority.
 *
 * <p>Jur twin below: every match-shape case translates; the POSIX
 * leftmost-longest probes and {@code a{,3}} are RE2-lane-pinned (no JDK
 * reading: {@code LONGEST_MATCH} has no JDK flag, and the JDK rejects the
 * {@code {,n}} spelling outright); possessive spellings are the documented
 * accept/reject divergence (the JDK compiles them — our DFA discipline
 * rejects, pinned by {@link JurOracle#assertDivergentReject}).
 */
class QuantifierParityTest {

    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
     *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
     *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"starGreedy", "a*", "aaa", "find"}, {"starGreedyNone", "a*", "bbb", "find"},
        {"plusGreedy", "a+", "aaa", "find"}, {"plusGreedyNone", "a+", "bbb", "find"}, {"question", "ab?", "ab", "find"},
        {"questionNoMatch", "ab?", "ac", "find"}, {"starLazy", "a*?", "aaa", "find"},
        {"plusLazy", "a+?", "aaa", "find"}, {"questionLazy", "ab??", "ab", "find"},
        {"boundedExact", "a{3}", "aaaa", "find"}, {"boundedExactFail", "a{3}", "aa", "find"},
        {"boundedMin", "a{2,}", "aaaaa", "find"}, {"boundedRange", "a{2,4}", "aaaaaa", "find"},
        {"boundedRangeGreedy", "a{2,4}a", "aaaaaa", "find"},
        // ---- open counted repetition on a NULLABLE body: final-capture parity ----
        // re2j's Simplify desugars x{n,} as x{n-1}x+ (not x{n}x*): a plus tail
        // guarantees one real iteration and the nullable body's empty
        // RE-iteration is cut by pike pc-dedup, so the last NON-EMPTY capture
        // survives. An x* tail would let the greedy empty iteration write an
        // empty capture (g1=""), diverging on every (X?){n,} shape. These pin
        // the family across both engines.
        {"openCountedNullableBodyLastCapture#1", "(a?){2,}", "aa", "find"}, // g1="a", not ""
        {"openCountedNullableBodyLastCapture#2", "(a?){2,}", "aab", "find"},
        {"openCountedNullableBodyLastCapture#3", "(.?){2,}", "xy", "find"}, // g1="y"
        {"openCountedNullableBodyLastCapture#4", "(.{0,2}){2,}", "abc", "find"}, // g1="c"
        {"openCountedNullableBodyLastCapture#5", "(a?){3,}", "aaaa", "find"},
        {"openCountedNullableBodyLastCapture#6", "((a)?){2,}", "aa", "find"}, // nested group
        {"openCountedNullableBodyLastCapture#7", "(a?){2,}b", "aab", "find", "-"}, // trailing context
        {"openCountedNullableBodyLastCapture#8", "x(a?){2,}", "xaa", "find"}, // leading context
        {"openCountedNullableBodyLastCapture#9", "(a{0,}){2,}", "aa", "find"}, // star body: g1="" in BOTH
        {"openCountedNullableBodyLastCapture#10", "(a??){2,}", "aa", "find"},
        {"openCountedNullableBodyLastCapture#11", "(a?){2,}?", "aab", "find"}, // lazy open counted
        {"openCountedNullableBodyLastCapture#12", "(.{0,2}){2,}?", "abcd", "find"},
        {"openCountedNullableBodyLastCapture#13", "(\\W?){2,}", "!!", "find"}, // class body: g1="!" (last non-empty)
        {"openCountedNullableBodyNoInputMatch", "(a?){2,}", "b", "find"}, // empty match, g1="" in both
        {"boundedRangeLazy", "a{2,4}?a", "aaaaaa", "find"}, {"zeroQuantifier", "a{0}", "aaa", "find"},
        {"boundedOnGroup", "(ab){2}", "abab", "find"}, {"boundedOnGroupPartial", "(ab){2}", "aba", "find"},
        {"greedyVsLazyWithSuffix", "a.*b", "aXbYb", "find"}, {"greedyVsLazyWithSuffix2", "a.*?b", "aXbYb", "find"},
        {"alternationGreedy", "(a|ab)", "ab", "find"}, {"alternationGreedy2", "(ab|a)", "ab", "find"},
        {"alternationPosix", "(a|ab)", "ab", "posix", "-"}, {"alternationPosixLongest", "(ab|a)", "ab", "posix", "-"},
        {"nestedStarPlus", "(a*)+", "aaa", "find"}, {"quantifiedAlternation", "(cat|dog)+", "catdogcat", "find"},
        {"starOnClass", "[0-9]+", "abc123def", "find"}, {"lazyStarFindAll", "a+?", "aaa", "all"},
        {"greedyStarFindAll", "a+", "aaa", "all"}, {"alternationEmptyFirst", "(|a)", "a", "find"},
        {"alternationEmptySecond", "(a|)", "a", "find"}, {"repeatWithAnchor", "^a*", "aaa", "find"},
        {"complexBacktrack", "(a+)+b", "aaab", "find"},
        // ---- Pending parity / edge cases ----
        {"commaShorthandBounded", "a{,3}", "aaaa", "find", "-"}, {"zeroZeroQuantifier", "a{0,0}", "aaa", "find"},
        {"largeCount", "a{5}", "aaaaa", "find"}, {"possessivePlusRejects", "a++", "", "reject", "-"},
        {"possessiveQuestionRejects", "a?+", "", "reject", "-"},
        {"possessiveBoundedRejects", "a{2,3}+", "", "reject", "-"}, {"invertedRangeRejects", "a{3,2}", "", "reject"}, // inverted range: both reject
        // ---- {n,m} right-nested suffix + capture persistence ----

        /** The flat B?B?B? tail for lazy {n,m} must resolve "enter next
        *  optional copy" vs "extend current copy's inner lazy body" the way
        *  re2j/JDK do — group 2 is the next copy's span, not the extended
        *  one — which is why {n,m} mirrors re2j Simplify's right-nested
        *  (x(x(x)?)?)? suffix. */
        {"nestedLazyCountedPrefersNextCopyOverExtension", "((a{1,2}?c?){0,5}?)d", "aad", "find"},
        /** The whole-ladder cap calibration case: its anchored whole build
        *  lands one tick-class over the first eager cap (134.22 M ticks ≈ ⅓
        *  of the 500 M default compile CPU budget) and compiles under the ⅔
        *  last-chance cap. */
        {"nestedLazyCountedOriginalOvernightShape", "((.{1,5}?[ \n\ud807\udc07\\s]?){0,5}?)z", "\u6f22\u03a9z", "find"},
        /** re2j's pike prog never writes empty captures on skip edges: a group's
        *  value persists once set across later iterations that skip it. The sim
        *  must not apply ntags destructively here — that clears earlier
        *  captures. */
        {"capturePersistsAcrossSkippedIterations#1", "((a)?x){2}", "axax", "find"},
        {"capturePersistsAcrossSkippedIterations#2", "((a)|b)+", "ab", "find"},
        /** Jur twin: the translatable cases against the live java.util.regex oracle. */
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