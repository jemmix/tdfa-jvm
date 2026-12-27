package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * Assertion-context conformance for zero-width anchors under optional /
 * repeated constructs, minimized to the cases below.
 *
 * <p>Three determinizer defects, all in how assertion contexts interact at
 * one position:
 * <ol>
 *   <li><b>Dead-marker scan order</b> — the lowest-index mask-satisfied
 *       entry owns the step, dead or live. Breaking the walk on ANY
 *       satisfied dead marker before reaching lower-index (more specific)
 *       satisfied LIVE entries mis-walks ({@code (\b)?^[\d]} on
 *       {@code "0"} would die on the dead WB-context and never see the
 *       live WB|BEGIN context that owns the step); dually, SKIPPING dead
 *       markers — as the ladder scans must not — falls through to
 *       contexts not alive under the posFlags.</li>
 *   <li><b>OR of assertion-gated accepts, tagless</b> — a conjunctive
 *       accept mask (intersection of config emptyMasks) collapses a
 *       disjunction like {@code Z(?:\A|\B)} to 0 = unconditional, accepting
 *       at pos 1 where both arms fail. The byMask final-ops table expresses
 *       exactly this per-posFlags aliveness and must be built for tagless
 *       accept kernels too (variants degenerate to empty ops — the cell
 *       sign alone is the aliveness).</li>
 *   <li><b>Literal-needle shortcut past position-dependent accepts</b> —
 *       {@code Z(?:\A|\B)}-shaped patterns can also match via the indexOf
 *       fast path, which cannot evaluate posFlags at all.
 *       detectLiteralNeedle declines any final state with a byMask row.</li>
 * </ol>
 * PikeSim (over the same Tnfa) agrees with re2j on every case here — these
 * pins are determinizer-side; a PikeSim disagreement would relocate the bug
 * to the Tnfa/parser.
 *
 * <p>Jur twins (WBS item 7): the same cases pin the default (JUR) lane
 * against the live {@code java.util.regex} oracle — anchors and assertion
 * contexts translate whole.
 */
class AnchorContextParityTest {

    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
     *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
     *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {{"deadMarkerMustNotShadowMoreSpecificLiveContext#1", "(\\b)?^[\\d]", "0", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#2", "(\\A|\\B\u6f22)\u017f", "\u017f", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#3", "((\\B){0,}\\A) ", " ", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#4", "((?m:^))?^.", "\u00e9", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#5", "(\\B)?\\A.", "\udc00", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#6", "(\\B\udc21|\\A)\u3042", "\u3042", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#7", "((\\B\udc00|\\A|w)).", "\ud800", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#8", "(\\Bm|(?:\\A\\D))", " ", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#9", "(^|\\b\u6f22)_", "_", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#10", "((((\\b))))*^.", "b", "find"},
        {"deadMarkerMustNotShadowMoreSpecificLiveContext#11", "(?:\\b(j)|^z)", "z", "find"},
        {"disjunctiveAssertionGatedAccepts#1", "Z(?:\\A|\\B)", "Z", "find"}, // over-match via needle AND accept mask
        {"disjunctiveAssertionGatedAccepts#2", "(?:(?:^|\\z))\\b", "\u03a9z", "find"},
        {"disjunctiveAssertionGatedAccepts#3", "(?m:\\A.|(^))\\S", "\u00e9", "find"},
        {"disjunctiveAssertionGatedAccepts#4", "(?m:(\\A.|(^)))", " ", "find"}, // alternation priority among zero-width arms
        /**
        * Lazy quantifier + {@code \b}/{@code \B} + optional tail — the walk
        * must not extend past a recorded accept via a kernel config ranked
        * BELOW it (a leftmost-longest window in a leftmost-first engine).
        * Pike post-match thread pruning, determinized: a live set that
        * contains an ACCEPT config is truncated below the first alive accept
        * (anything those threads reach is discarded by leftmost-first); the
        * emptied contexts emit their dead markers; and overlap ownership across
        * contexts is by MOST-SPECIFIC satisfied mask (popcount, then index) at
        * every scan site — lo-sorted tables could place a broad mask-0 range
        * before the specific dead marker that must shadow it.
        */
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#1", ".+?\\b[^\\d]*", "\u00df9", "find"}, // [0,1) not [0,2)
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#2", ".{0,}?\\B\\S?", " ", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#3", "\\D??(?:\\b)]?", "b", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#4", "\\S+?\\bW?", "\udc00_", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#5", "\\W??(\\B)[\udfff]*", "\ud800\udfff", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#6", "\\D*?\\B(?:\udfff)?", "\ud800\udc21", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#7", "\\s??\\B(.)?", "\\n", "find", "-"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#8", ".*?\\B]?", "\udc02", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#9", "(\\A(\udc21){0,}|.){1}", "\udca9", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#10", "((\\B|.))~*", "\udc07", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#11", ".+?\\B(9){0,}", "\\t~", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#12", "\\S{2,}?(\\B)~{0,}", "\udc07\udc21\udfff", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#13", "(.??)\\B(s)*", "\udfff", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#14", "[d-\ud835\udd04]??\\B\ud800?", "\udc21", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#15", "[0-\ud83d\udca9]{0,}?\\B\udc07*", "\udfff", "find"},
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#16", "(.{1,}?\\b]{0,})", "\udc00b", "find"},
        // ---- jur-lane-only cells ----
        /**
        * Lazy quantifier + {@code \b}/{@code \B} + optional tail — the walk
        * must not extend past a recorded accept via a kernel config ranked
        * BELOW it (a leftmost-longest window in a leftmost-first engine).
        * Pike post-match thread pruning, determinized: a live set that
        * contains an ACCEPT config is truncated below the first alive accept
        * (anything those threads reach is discarded by leftmost-first); the
        * emptied contexts emit their dead markers; and overlap ownership across
        * contexts is by MOST-SPECIFIC satisfied mask (popcount, then index) at
        * every scan site — lo-sorted tables could place a broad mask-0 range
        * before the specific dead marker that must shadow it.
        */
        {"lazyQuantifierWordBoundaryStopsAtFirstAccept#7+jur", "\\s??\\B(.)?", "\n", "-", "find"},};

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