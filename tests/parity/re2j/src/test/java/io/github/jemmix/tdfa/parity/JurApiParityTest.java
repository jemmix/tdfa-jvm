package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.budget.PatternTooLargeException;
import io.github.jemmix.tdfa.core.budget.UnsupportedPatternException;
import io.github.jemmix.tdfa.core.compile.PatternMatcher;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.engine.MatchSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.stream.Collectors;

import static io.github.jemmix.tdfa.parity.Re2jOracle.assertSameCompileReject;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The jur facade's API-parity family, pinned cell-for-cell against the
 * LIVE {@code java.util.regex} oracle: the region/bounds family
 * ({@code region}/{@code useAnchoringBounds}/
 * {@code useTransparentBounds} over find/lookingAt/matches), the
 * {@code hitEnd}/{@code requireEnd} flags (the cold-probe re-derivation
 * — every cell here was probed on a live JDK first), the
 * java-only escape spellings (the ESCAPES_RE2 axis unset), the
 * JDK-mirroring compile flags (UNIX_LINES, UNICODE_CASE, LITERAL,
 * COMMENTS), {@code usePattern}, the snapshot and the function-based
 * replacements. The engine-factory parameter runs both tiers (VM and
 * ASM) — the region routing is machinery-side, the probes live on the
 * runner, and the generated matcher's inlined fast paths must agree.
 */
class JurApiParityTest {

    // JDK bit values (names and semantics mirror, numerics deliberately
    // do not — see the flags' javadoc).
    private static final int J_UNIX_LINES = 1;
    private static final int J_CI = 2;
    private static final int J_COMMENTS = 4;
    private static final int J_LITERAL = 16;
    private static final int J_UNICODE_CASE = 64;

    /** [pattern, input] cells, probed on the live JDK before landing. */
    private static final String[][] END_FLAG_CELLS =
        {{"abc", "xxabc"}, {"abc", "xxab"}, {"abc", "xxabcz"}, {"a*", "xaa"}, {"a*", "xaaz"}, {"a|ab", "xa"},
            {"a|ab", "xab"}, {"a$", "xa"}, {"a$", "xa\n"}, {"a\\z", "xa"}, {"a\\b", "xa"}, {"a\\b", "xa "},
            {"a\\B", "xa"}, {"(?:ab)*", "xxab"}, {"(?:ab)+", "xxab"}, {"[ab]+", "xxab"}, {"a{2,}", "xaa"},
            {"(?:a|b)+", "xxab"}, {"zzz", "abc"}, {"a\\d", "xxab"}, {"^abc", "xxabc"}, {"x\\bfoo", "xfoo"},
            {"(?m)a$", "ba"}, {"(?m)a$", "ba\nx"}, {"a\\Z", "ba"}, {"a\\Z", "ba\n"}, {"abc", ""}, {"\\bx", "ab"},};

    private static PatternMatcher ours(String p, String in, RegexEngineFactory f, int flags) {
        return io.github.jemmix.tdfa.Pattern.compile(p, flags, f).matcher(in);
    }

    private static Matcher jur(String p, String in, int flags) {
        return java.util.regex.Pattern.compile(p, flags).matcher(in);
    }

    /** The boundary display: {@code ^} at every match start, {@code -} at
     *  every other position, nothing past the last. */
    private static String matchStarts(Matcher m) {
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        while (m.find()) {
            while (pos < m.start()) {
                sb.append('-');
                pos++;
            }
            sb.append('^');
            pos++;
        }
        return sb.toString();
    }

    private static String matchStarts(PatternMatcher m) {
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        while (m.find()) {
            while (pos < m.start()) {
                sb.append('-');
                pos++;
            }
            sb.append('^');
            pos++;
        }
        return sb.toString();
    }

    interface Dual {
        void run(Matcher j, PatternMatcher o);
    }

    private void parity(String note, String p, String in, int ourFlags, int jurFlags, RegexEngineFactory f, Dual op) {
        Matcher jm = jur(p, in, jurFlags);
        PatternMatcher om = ours(p, in, f, ourFlags);
        op.run(jm, om);
        // assertJ note-annotated cells: assertJ lambdas can't capture, so
        // the op asserts directly; this wrapper exists for the note trail.
    }

    // ---- region / bounds ----

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void regionConfinesAndKeepsAbsoluteIndices(RegexEngineFactory f) {
        Matcher jm = jur("bc", "abcd", 0);
        PatternMatcher om = ours("bc", "abcd", f, 0);
        jm.region(1, 4);
        om.region(1, 4);
        assertThat(om.find()).isEqualTo(jm.find());
        assertThat(om.start()).isEqualTo(jm.start());
        assertThat(om.end()).isEqualTo(jm.end());
        assertThat(om.group()).isEqualTo(jm.group());
        assertThat(om.regionStart()).isEqualTo(jm.regionStart());
        assertThat(om.regionEnd()).isEqualTo(jm.regionEnd());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void anchoringBoundsAnchorAtTheRegionEdges(RegexEngineFactory f) {
        Matcher jm = jur("^bc", "abcd", 0);
        PatternMatcher om = ours("^bc", "abcd", f, 0);
        jm.region(1, 4);
        om.region(1, 4);
        assertThat(om.find()).isTrue();
        assertThat(om.group()).isEqualTo("bc");
        // Non-anchoring: ^ anchors at the TRUE text edges only — no match.
        jm.reset().region(1, 4).useAnchoringBounds(false);
        om.reset().region(1, 4).useAnchoringBounds(false);
        assertThat(om.find()).isFalse();
        assertThat(jm.find()).isFalse();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void multilineCaretReadsTheRealInputOutsideTheRegion(RegexEngineFactory f) {
        // (?m)^ with non-anchoring bounds still matches after a REAL
        // terminator that precedes the region start.
        Matcher jm = jur("(?m)^b", "a\nb", 0);
        PatternMatcher om = ours("(?m)^b", "a\nb", f, 0);
        jm.region(2, 3).useAnchoringBounds(false);
        om.region(2, 3).useAnchoringBounds(false);
        assertThat(om.find()).isEqualTo(jm.find());
        assertThat(om.group()).isEqualTo(jm.group());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void absoluteAnchorsRespectAnchoringBounds(RegexEngineFactory f) {
        Matcher jm = jur("\\Ax", "abx", 0);
        PatternMatcher om = ours("\\Ax", "abx", f, 0);
        jm.region(1, 3);
        om.region(1, 3);
        assertThat(om.find()).isEqualTo(jm.find()); // \A at region start, 'b' ≠ x
        Matcher jm2 = jur("a$", "xab", 0);
        PatternMatcher om2 = ours("a$", "xab", f, 0);
        jm2.region(0, 2);
        om2.region(0, 2);
        assertThat(om2.find()).isEqualTo(jm2.find()); // $ at region end
        assertThat(om2.group()).isEqualTo(jm2.group());
        jm2.reset().region(0, 2).useAnchoringBounds(false);
        om2.reset().region(0, 2).useAnchoringBounds(false);
        assertThat(om2.find()).isEqualTo(jm2.find()); // $ at the TRUE end only
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void transparentBoundsLetWordBoundariesSeeBeyondTheRegion(RegexEngineFactory f) {
        Matcher jm = jur("x\\b", "xa", 0);
        PatternMatcher om = ours("x\\b", "xa", f, 0);
        jm.region(0, 1);
        om.region(0, 1);
        assertThat(om.find()).isTrue(); // opaque: region end is the text end
        assertThat(jm.find()).isTrue();
        jm.reset().region(0, 1).useTransparentBounds(true);
        om.reset().region(0, 1).useTransparentBounds(true);
        assertThat(om.find()).isFalse(); // sees the 'a': no boundary
        assertThat(jm.find()).isFalse();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void resetClearsTheRegionAndKeepsTheBoundsFlags(RegexEngineFactory f) {
        PatternMatcher om = ours("b", "abc", f, 0);
        Matcher jm = jur("b", "abc", 0);
        om.region(1, 2);
        jm.region(1, 2);
        om.useTransparentBounds(true);
        jm.useTransparentBounds(true);
        om.reset();
        jm.reset();
        assertThat(om.regionStart()).isEqualTo(jm.regionStart());
        assertThat(om.regionEnd()).isEqualTo(jm.regionEnd());
        assertThat(om.hasTransparentBounds()).isEqualTo(jm.hasTransparentBounds());
        assertThat(om.hasAnchoringBounds()).isEqualTo(jm.hasAnchoringBounds());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void findFromIndexResetsTheRegionLikeTheJdk(RegexEngineFactory f) {
        PatternMatcher om = ours("b", "abc", f, 0);
        Matcher jm = jur("b", "abc", 0);
        om.region(2, 3);
        jm.region(2, 3);
        om.find(1);
        jm.find(1);
        assertThat(om.regionEnd()).isEqualTo(jm.regionEnd());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void wholeMatchAndLookingAtOverARegion(RegexEngineFactory f) {
        Matcher jm = jur("bc", "abcd", 0);
        PatternMatcher om = ours("bc", "abcd", f, 0);
        jm.region(1, 3);
        om.region(1, 3);
        assertThat(om.matches()).isEqualTo(jm.matches());
        assertThat(om.group()).isEqualTo(jm.group());
        Matcher jm2 = jur("b", "abc", 0);
        PatternMatcher om2 = ours("b", "abc", f, 0);
        jm2.region(1, 3);
        om2.region(1, 3);
        assertThat(om2.lookingAt()).isEqualTo(jm2.lookingAt());
        assertThat(om2.start()).isEqualTo(jm2.start());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void findIterationInsideARegionIncludingEmptyMatchesAtTheEdge(RegexEngineFactory f) {
        Matcher jm = jur("a*", "bbb", 0);
        PatternMatcher om = ours("a*", "bbb", f, 0);
        jm.region(0, 2);
        om.region(0, 2);
        List<String> os = new ArrayList<>(), js = new ArrayList<>();
        while (om.find()) {
            os.add(om.start() + "," + om.end());
        }
        while (jm.find()) {
            js.add(jm.start() + "," + jm.end());
        }
        assertThat(os).containsExactlyElementsOf(js);
    }

    // ---- hitEnd / requireEnd (the live-JDK battery cells) ----

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void hitEndAndRequireEndMatchTheLiveOracle(RegexEngineFactory f) {
        for (String[] cell : END_FLAG_CELLS) {
            Matcher jm = jur(cell[0], cell[1], 0);
            PatternMatcher om = ours(cell[0], cell[1], f, 0);
            assertThat(om.find()).as("find %s on %s", cell[0], vis(cell[1])).isEqualTo(jm.find());
            assertThat(om.hitEnd()).as("hitEnd %s on %s", cell[0], vis(cell[1])).isEqualTo(jm.hitEnd());
            assertThat(om.requireEnd()).as("requireEnd %s on %s", cell[0], vis(cell[1])).isEqualTo(jm.requireEnd());
        }
    }

    /** E9 (docs/fuzz-jur-2026-11-25.md): java's `\X` is ONE node whose scan
     *  is capped at the region end — the atom's own liveness reads nothing
     *  there, where a REAL loop's greedy probing does set hitEnd (a* does,
     *  \X does not — measured on the JDK). The atom's ENTRY at `to` keeps
     *  its reads: entered with nothing to consume, java's node fails with
     *  hitEnd. The silencing is per-TRANSITION (the atom's own mid-cluster
     *  steps only), so the pattern's continuation past the cluster exit
     *  keeps its own node reads — the \Xx family below pins that. These
     *  cells pin the silencing's shapes under regions, both tiers, against
     *  the live (stock) JDK — the E9-relevant flag behavior is unpatched
     *  there (0004 only changed the cut failure). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void graphemeAtomEndReadsAreSilencedWhereJavaReadsNothing(RegexEngineFactory f) {
        // A completed cluster at the region end: the capped scan — no
        // hitEnd (a* in the same shape sets it: java's greedy probing).
        e9Cell("\\X", "ab", 0, 2, false, f);
        e9Cell("\\X", "a\u0301", 0, 2, false, f); // the cluster [0,2) IS the region
        e9Cell("a*", "a", 0, 1, true, f); // the real loop's contrast: probes past to
        e9Cell("a*", "ab", 0, 2, false, f); // the probe hits 'b' mid-region: no hitEnd
        e9Cell("a*", "a\u0301", 0, 2, false, f); // the probe hits the mark mid-region
        // The atom's ENTRY at to: nothing to consume — java's node fails
        // with hitEnd.
        e9Cell("\\X", "a", 1, 1, true, f); // the empty region at the input end
        e9Cell("\\X\\X", "a", 0, 1, true, f); // the second atom entered at to
        e9Cell("\\X\\X", "a\u0301", 0, 2, true, f);
        // The mid-cluster death at the region end (the mark cut off): the
        // capped scan succeeds truncated — the E7 boundary check rejects
        // the span, and the flags agree with java.
        e9Cell("\\X", "a\u0301", 0, 1, false, f);
        // The \Xx-continuation family: the silencing is PER-TRANSITION (the
        // atom's own mid-cluster steps only) — the pattern's continuation
        // past the exit keeps its node reads. The first E9 cut's
        // state-level mark silenced whole kernels and killed these (835
        // cells: \Xx, \Xb, \X., \X[ab]x, \X\p{M}x, \X\Xx, \Xab, \Xy — a
        // regression the probes' pattern list missed); these cells pin the
        // family permanently: a literal/class entered at to after a
        // completed cluster sets hitEnd exactly where java does.
        e9Cell("\\Xx", "ab", 0, 1, true, f); // the regression witness: jdk H-, engine -- before the fix
        e9Cell("\\Xb", "ab", 0, 1, true, f);
        e9Cell("\\Xab", "ab", 0, 1, true, f);
        e9Cell("\\X\\Xx", "a", 0, 1, true, f); // the second atom entered at to, then x
        e9Cell("\\X[ab]x", "ab", 1, 1, true, f);
        e9Cell("\\X\\p{M}x", "a\u0301", 0, 2, true, f);
        e9Cell("\\Xx", "ab", 0, 2, false, f); // the literal read 'b' mid-region: quiet fail
        e9Cell("\\Xy", "ab", 0, 2, false, f);
    }

    private static void e9Cell(String p, String in, int from, int to, boolean expectHit, RegexEngineFactory f) {
        Matcher jm = jur(p, in, 0);
        jm.region(from, to);
        PatternMatcher om = ours(p, in, f, 0);
        om.region(from, to);
        boolean jo = jm.lookingAt();
        boolean oo = om.lookingAt();
        assertThat(oo).as("lookingAt %s on \"%s\" [%d,%d)", p, vis(in), from, to).isEqualTo(jo);
        assertThat(om.hitEnd()).as("hitEnd %s on \"%s\" [%d,%d)", p, vis(in), from, to).isEqualTo(jm.hitEnd())
            .isEqualTo(expectHit);
    }

    /** java's {@code CharProperty.match} reads the FULL codepoint at a
     *  pair the region end cuts (high at {@code to-1}, low at {@code to})
     *  and its consumption-fits check fires {@code hitEnd} BEFORE the
     *  predicate runs — a rejecting class reads the pair all the same
     *  ({@code x\p{M}x} needs no {@code \X} at all). Never-supplementary
     *  classes compile to {@code BmpCharProperty} — a unit-wise read that
     *  dies quietly at the cut ({@code \Xx}'s literal). The {@code \X}
     *  atom's own capped scan reads nothing there either (E9). Measured on
     *  the live JDK; stock behavior (the patches touch only spans and the
     *  XGrapheme cut failure). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void codePointClassAtCutPairSetsHitEndWhereUnitNodesDieQuietly(RegexEngineFactory f) {
        String cut = "x\uD83D\uDC4D"; // 'x' then a pair the region end cuts at [0,2)
        e9Cell("x\\p{M}x", cut, 0, 2, true, f); // the class rejects the pair: the READ still fires
        e9Cell("x\\p{M}", cut, 0, 2, true, f);
        e9Cell("\\p{M}x", cut, 1, 2, true, f); // entered ON the cut high half
        e9Cell("\\X\\p{M}x", cut, 0, 2, true, f); // after a completed cluster: same node rule
        e9Cell("\\X\\p{M}", cut, 0, 2, true, f);
        e9Cell("\\X.", cut, 0, 2, true, f); // the dot covers the pair: fires either way
        e9Cell("\\X[\\x{1F600}]", cut, 0, 2, true, f); // supplementary member, not the pair: the READ fires
        e9Cell("\\Xx", cut, 0, 2, false, f); // the unit literal: quiet death at the cut
        e9Cell("xa", cut, 0, 2, false, f); // no \X at all, no crossing
        e9Cell("\\X", cut, 0, 2, false, f); // the atom's capped scan: E9's own rule
    }

    /** Item 2 of the fuzz-jur status list
     *  ([the triage](docs/fuzz-jur-2026-11-25.md#status-2026-12-13-what-still-differs-from-the-jdk)):
     *  the 156-cell span row, closed by three root fixes. (1) The closure
     *  visit key truncated the assertion mask to 8 bits, and
     *  GRAPH_BOUNDARY is bit 8: {@code \b{g}?}'s clean skip config and its
     *  gated twin folded into one key and the LOWER-priority empty branch
     *  died wherever the gate failed — 122 span cells, the whole gated
     *  optionality family ({@code \b{g}?}, {@code \b{g}*},
     *  {@code \b{g}{0,1}}, explicit alternation). (2) A state whose
     *  accept configs MIX a gated and an ungated variant has no
     *  state-level mask — the intersection (0) read as "ungated" and the
     *  gated winner's held-gate end flags were lost: {@code \X\b{g}?}
     *  taking its boundary branch at the region end reports
     *  hitEnd+requireEnd like java. (3) The E7 boundary check fired on
     *  DOWNSTREAM accepts too (the fork's exit bit rides the
     *  continuation), validating the pattern's END instead of the atom's
     *  exit — and the String lane carried no check at all, so the
     *  give-back's mid-cluster accepts ({@code \X\B}'s [0,1),
     *  {@code \X\b}'s [0,2)) matched where java's atom fails whole.
     *  Measured on the live JDK; spans and flags, both tiers. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void gatedOptionalityAndClusterExitAcceptsMatchTheLiveOracle(RegexEngineFactory f) {
        String ks = "\u0915\u094D\u0937\u094D"; // ka virama ssa virama: one GB9c conjunct
        // (1) the empty branch survives the gate's failure (transparent
        // bounds, 1 mid-cluster: java's greedy optional falls to the skip).
        cutExpectB("\\b{g}?", "a\u0301", 0, 1, true, true, "[0..0)[1..1)", f);
        cutExpectB("\\b{g}?", "a\u0301", 0, 2, true, true, "[0..0)[1..1)[2..2)", f);
        cutExpectB("\\b{g}*", "a\u0301", 0, 1, true, true, "[0..0)[1..1)", f);
        cutExpectB("(?:\\b{g}|)", "a\u0301", 0, 1, true, true, "[0..0)[1..1)", f);
        // (2) the gated winner's end flags: the boundary branch held at
        // the region end under every bounds combo.
        flagCellHR("\\X\\b{g}?", "a", 0, 1, f);
        // (3) the give-back's mid-cluster accepts die; the fresh-cluster
        // restart (java's nextBoundary is state-fresh from the entry)
        // matches with the dot consuming INTO the next conjunct.
        cutExpect("\\X\\B", "a\u0301", 0, 2, "F", f);
        cutExpect("\\X\\b", ks, 0, 3, "[1..2)", f);
        cutExpect("\\X.", ks, 0, 4, "[1..3)", f);
    }

    /** find-all over a region with explicit bounds, both the engine and
     *  the literal expectation. */
    private static void cutExpectB(String p, String in, int from, int to, boolean anch, boolean tr, String expect,
        RegexEngineFactory f) {
        PatternMatcher m = io.github.jemmix.tdfa.Pattern.compile(p, 0, f).matcher(in);
        m.region(from, to).useAnchoringBounds(anch).useTransparentBounds(tr);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            b.append('[').append(m.start()).append("..").append(m.end()).append(')');
        }
        assertThat(b.toString()).as("gated-optional %s on \"%s\" region [%d,%d) %s%s", p, vis(in), from, to,
            anch ? "a" : "A", tr ? "t" : "T").isEqualTo(expect.equals("F") ? "" : expect);
    }

    /** lookingAt must succeed and set BOTH end flags (java's held
     *  GraphemeBound at the region end). */
    private static void flagCellHR(String p, String in, int from, int to, RegexEngineFactory f) {
        Matcher jm = jur(p, in, 0);
        jm.region(from, to);
        PatternMatcher om = ours(p, in, f, 0);
        om.region(from, to);
        assertThat(om.lookingAt()).as("lookingAt %s on \"%s\" [%d,%d)", p, vis(in), from, to).isEqualTo(jm.lookingAt())
            .isTrue();
        assertThat(om.hitEnd()).as("hitEnd %s on \"%s\" [%d,%d)", p, vis(in), from, to).isEqualTo(jm.hitEnd()).isTrue();
        assertThat(om.requireEnd()).as("requireEnd %s on \"%s\" [%d,%d)", p, vis(in), from, to)
            .isEqualTo(jm.requireEnd()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void hitEndUnderWholeMatchAndLookingAt(RegexEngineFactory f) {
        Matcher jm = jur("a*", "aa", 0);
        PatternMatcher om = ours("a*", "aa", f, 0);
        om.matches();
        jm.matches();
        assertThat(om.hitEnd()).isEqualTo(jm.hitEnd()); // greedy loop probes at end
        Matcher jm2 = jur("ab", "ab", 0);
        PatternMatcher om2 = ours("ab", "ab", f, 0);
        om2.matches();
        jm2.matches();
        assertThat(om2.hitEnd()).isEqualTo(jm2.hitEnd()); // quiet literal completion
        Matcher jm3 = jur("a+", "aa", 0);
        PatternMatcher om3 = ours("a+", "aa", f, 0);
        om3.lookingAt();
        jm3.lookingAt();
        assertThat(om3.hitEnd()).isEqualTo(jm3.hitEnd());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void hitEndOverARegionUsesTheRegionEnd(RegexEngineFactory f) {
        Matcher jm = jur("ab", "xxabz", 0);
        PatternMatcher om = ours("ab", "xxabz", f, 0);
        jm.region(2, 4);
        om.region(2, 4);
        assertThat(om.find()).isEqualTo(jm.find());
        assertThat(om.hitEnd()).isEqualTo(jm.hitEnd()); // the walk ran to the region end
        assertThat(om.requireEnd()).isEqualTo(jm.requireEnd());
    }

    // ---- the java-only escapes (ESCAPES_RE2 unset) ----

    /** [pattern, input] escape cells; rejects assert compile failures on BOTH.
     *  The exotic members (NEL, OGHAM SPACE MARK) are computed — the
     *  formatter decodes source-level unicode escapes into raw characters,
     *  and a raw NEL does not survive lexing. */
    private static String[][] escapeCells() {
        String nel = String.valueOf((char) 0x85);
        String ogham = String.valueOf((char) 0x1680);
        return new String[][]{{"\\v", "a\nb"}, {"\\v", "a\u000Bb"}, {"\\V", "a\nb"}, {"[\\v]", "\n"},
            {"[\\v]", "\u000B"}, {"[\\v-z]", "\u000B"}, {"[\\v-z]", "\n"}, {"[\\v-]", "-"}, {"\\h", "a b"},
            {"\\h", ogham}, {"\\H", "x"}, {"[\\h]", " "}, {"\\e", "\u001B"}, {"[\\e]", "\u001B"}, {"\\R", "a\r\nb"},
            {"\\R", nel}, {"\\R", "\n"}, {"\\cI", "\t"}, {"\\cC", "\u0003"}, {"[\\cI]", "\t"},
            {"\\N{LATIN SMALL LETTER A}", "a"}, {"[\\N{LATIN SMALL LETTER A}]", "a"}, {"\\Z", "ab\n"}, {"\\Z", "ab"},
            {"a\\Z", "ab\n"}, {"(?m)a\\Z", "ab\n"}, {"\\00", "\u0000"}, {"\\010", "\b"}, {"\\012", "\n"},};
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void jurEscapesMatchTheLiveOracle(RegexEngineFactory f) {
        for (String[] cell : escapeCells()) {
            boolean jurFinds;
            try {
                jurFinds = jur(cell[0], cell[1], 0).find();
            } catch (java.util.regex.PatternSyntaxException e) {
                jurFinds = false;
            }
            boolean ourFinds;
            try {
                ourFinds = ours(cell[0], cell[1], f, 0).find();
            } catch (Exception e) {
                ourFinds = false;
            }
            assertThat(ourFinds).as("escape %s on %s", cell[0], vis(cell[1])).isEqualTo(jurFinds);
        }
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void jurEscapeRejectsMatchTheLiveOracle(RegexEngineFactory f) {
        for (String p : new String[]{"\\N", "\\N{}", "\\N{U+0041}", "\\N{NO SUCH NAME}", "\\c", "[\\R]", "\\0",
            "\\08"}) {
            boolean jurRejects = false;
            try {
                java.util.regex.Pattern.compile(p);
            } catch (java.util.regex.PatternSyntaxException e) {
                jurRejects = true;
            }
            assertThat(jurRejects).as("the oracle rejects %s", p).isTrue();
            assertThatThrownBy(() -> io.github.jemmix.tdfa.Pattern.compile(p, 0, f)).as("we reject %s", p)
                .isInstanceOf(io.github.jemmix.tdfa.core.parser.PatternSyntaxException.class);
        }
    }

    /**
     * The JDK-8394894 grapheme boundary clauses (the ESCAPES_RE2 axis's
     * unset side): java reads a {@code {'} directly after
     * {@code \b}/{@code \B} as its boundary-type clause
     * ({@code \b{g}}, {@code \b{gc}=…}) or an illegal repetition — never
     * a literal brace — and the jur reading rejects every non-quantifier
     * brace there as java does: the clauses the facade does not answer
     * ({@code \b{gc}=…}; {@code \b{g}} landed) are compile errors on
     * both sides (before the grapheme landing the parser silently read
     * the RE2-lineage literal there). A digit quantifier ({@code \b{5}})
     * is legal java in both readings and passes through.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void graphemeBoundaryClausesRejectLoudlyOnTheJurFacade(RegexEngineFactory f) {
        // \X LANDED (graphemeClusterAtomMirrorsTheJdk below): the atom
        // translates; a\\Xb and (?:\\X)+ ride it.
        assertThat(io.github.jemmix.tdfa.Pattern.compile("a\\Xb", 0, f).matcher("a\u0301b").find()).isTrue();
        assertThat(io.github.jemmix.tdfa.Pattern.compile("(?:\\X)+", 0, f).matcher("x").find()).isTrue();
        // the \b{...}/\B{...} property clauses still reject (the boundary
        // family beyond \b{g}); \B{g} does not exist in java either
        for (String p : new String[]{"\\b{gc=L}", "\\b{w}", "\\B{g}", "\\b{}"}) {
            assertThatThrownBy(() -> io.github.jemmix.tdfa.Pattern.compile(p, 0, f)).as("jur rejects %s", p)
                .isInstanceOf(io.github.jemmix.tdfa.core.parser.PatternSyntaxException.class)
                .hasMessageContaining("grapheme");
        }
        // \b{g} LANDED — the bare clause compiles (a zero-width assertion)
        io.github.jemmix.tdfa.Pattern.compile("\\b{g}", 0, f);
        // the quantifier spelling is legal java in both readings
        assertThat(io.github.jemmix.tdfa.Pattern.compile("\\b{2,3}", 0, f).matcher("xx").find()).isTrue();
    }

    /** {@code \X} — one extended grapheme cluster — against the live JDK
     *  oracle, both engine tiers: the full cluster-sequence comparison
     *  (every cluster's codepoint count, find-iteration order included).
     *  Cells span the rule families: combining marks (GB9), stacked and
     *  orphan leads, CR×LF (GB3) and lone controls (GB4/5), RI pairs
     *  (GB12/13 — including the odd trailing RI), skin tones and ZWJ
     *  chains (GB11/GB9), Hangul jamo sequences and precomposed syllables
     *  (GB6-8), Indic conjuncts (GB9c), and Prepend (GB9b). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void graphemeClusterAtomMirrorsTheJdk(RegexEngineFactory f) {
        String[] cells = {"abc", "cafe\u0301", "e\u0301\u0308", "\u0301", "\r\n\r", "\r", "\n\n",
            "\uD83C\uDDFA\uD83C\uDDF8", "\uD83C\uDDFA\uD83C\uDDF8\uD83C\uDDEB\uD83C\uDDF7",
            "\uD83C\uDDFA\uD83C\uDDF8\uD83C\uDDEB\uD83C\uDDF7\uD83C\uDDFA", "\uD83D\uDC4D\uD83C\uDFFD",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66", "\u1100\u1161\u11A8", "\uAC01",
            "\u1100\uAC01\u11A8", "\u1100\u1161", "\u11A8\u11A8", "a\u11A8\u11A8\u0301x", // T × T (GB8)
            "a\uD83D\uDC4Db", "\u0905\u094D\u0915", "\u0C15\u0C4D\u0C15", "\u0600abc", "\u0600\u0600a", "x\u200Dy",
            // a lone surrogate, unassigned and noncharacter code points, the
            // private-use plane: the JDK's category reading (triage F2) — a
            // lone surrogate and an unassigned code point are Control there,
            // U+0378 and private use stay Other
            "\uDC68\uD83C\uDFFB", "\uD800a", "\u0379\u0301", "\uFDD0\u0301", "\u0378\u0301", "\uE000\u0301", "\u200D"};
        for (String in : cells) {
            StringBuilder js = new StringBuilder(), os = new StringBuilder();
            Matcher jm = jur("\\X", in, 0);
            while (jm.find()) {
                js.append('[').append(jm.group().codePointCount(0, jm.group().length())).append(']');
            }
            PatternMatcher om = io.github.jemmix.tdfa.Pattern.compile("\\X", 0, f).matcher(in);
            while (om.find()) {
                os.append('[').append(om.group().codePointCount(0, om.group().length())).append(']');
            }
            assertThat(os.toString()).as("\\X cluster sequence on \"%s\"", in).isEqualTo(js.toString());
        }
        // A find() that starts ON the low half of a pair: the JDK reads the
        // lone low surrogate as its own cluster (triage F2's third witness)
        Matcher jlow = jur("\\X", "abc\uD83D\uDC68\uD83C\uDFFBcd", 0);
        PatternMatcher olow = ours("\\X", "abc\uD83D\uDC68\uD83C\uDFFBcd", f, 0);
        assertThat(jlow.find(4)).isTrue();
        assertThat(olow.find(4)).isTrue();
        assertThat(new int[]{olow.start(), olow.end()}).containsExactly(jlow.start(), jlow.end());
        // JDK-8393247 (fixed upstream for 28; the vendored oracle's patch
        // 0005): the stock JDK's GB11 state never updates, so a ZWJ joins
        // after anything — after a second ZWJ, after a spacing mark. The
        // engine follows the standard and the fixed JDK: two clusters.
        // Pinned both ways, like the other JDK-bug pins.
        for (String in : new String[]{"\uD83D\uDC4D\u200D\u200D\uD83D\uDC4D", "\uD83D\uDC4D\u09BE\u200D\uD83D\uDC4D"}) {
            Matcher jm = jur("\\X", in, 0);
            assertThat(jm.find()).isTrue();
            assertThat(jm.group()).as("stock JDK: GB11 joins all of %s", vis(in)).hasSize(6);
            PatternMatcher om = ours("\\X", in, f, 0);
            assertThat(om.find()).isTrue();
            assertThat(om.group()).as("first cluster of %s", vis(in)).hasSize(4);
            assertThat(om.find()).isTrue();
            assertThat(new int[]{om.start(), om.end()}).containsExactly(4, 6);
        }
        // \X under a quantifier and mid-pattern, oracle-compared
        JurOracle.assertSameFind("(?:\\X)+", "cafe\u0301", f);
        JurOracle.assertSameFind("\\Xb", "a\u0301b", f);
        JurOracle.assertSameFind("a\\X", "a\u0301", f);
        // In a class \X is illegal in java too — both reject.
        JurOracle.assertSameCompileReject("[\\X]", f);
    }

    /** E7 — the cluster-cut fail-whole rule
     *  (docs/cluster-cut-by-region-end.md): a cluster containing a code
     *  point the region end cuts never matches truncated; the search
     *  restarts a unit later and the exposed low half is its own
     *  (control-typed) cluster. The expectations are the PATCHED oracle's
     *  (the vendored 0004/JDK-8394894 build) — pinned here as literals,
     *  exactly like the other JDK-bug pins above: the stock JDK this
     *  suite runs against still leaks the cut code point (the unpatched
     *  XGrapheme matches [0,4) on the first cell, past the region). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void clusterCutByRegionEndFailsWhole(RegexEngineFactory f) {
        String man = "\uD83D\uDC68\uD83C\uDFFB"; // U+1F468 U+1F3FB
        String men = "\uD83D\uDC68\u200D\uD83D\uDC69"; // U+1F468 ZWJ U+1F469
        // The design record's five witnesses, both tiers, find-all.
        cutExpect("\\X", "a" + man + "x", 0, 4, "[0..1)[2..3)", f);
        cutExpect("\\X+", man, 0, 3, "[1..2)", f);
        cutExpect("\\X", men, 0, 4, "[1..2)[2..3)", f);
        cutExpect("\\X", men, 0, 5, "[0..5)", f);
        cutExpect("\\X", "e\u0301x", 0, 2, "[0..2)", f);
        // Restart compositions: the unit-stepped start, the cut code point
        // that does NOT continue (a supplementary letter — the truncated
        // cluster is then a legal boundary), and the GB11 cut.
        cutExpect("\\X", man, 1, 3, "[1..2)", f);
        cutExpect("\\X", "a" + man + "x", 1, 4, "[2..3)", f);
        cutExpect("\\X", "a" + man + "x", 2, 4, "[2..3)", f);
        cutExpect("\\X", "a" + man, 0, 3, "[0..1)[1..3)", f); // no cut inside the region: truncated is legal
        cutExpect("\\Xx", "a" + man + "x", 0, 6, "[1..6)", f);
        cutExpect("\\X\\X", man, 0, 3, "F", f);
        cutExpect("\\X\\b{g}", man, 0, 3, "F", f);
        cutExpect("\\X{2,}", man, 0, 3, "F", f);
        cutExpect("\\X", "\u200D\uD83D\uDC68", 0, 2, "[0..1)", f);
        cutExpect("\\X", "a\uD808\uDC00", 0, 2, "[0..1)", f);
        // The attribution guard: a NON-\X accept at the very same cut
        // position must be untouched by the rule.
        cutExpect("a?", "a\uD83C\uDFFB", 0, 2, "[0..1)[1..1)[2..2)", f);
        cutExpect("(?>a)", "a\uD83C\uDFFB", 0, 2, "[0..1)", f);
    }

    /** The quantified-multi-\X compositions are REFUSED (2026-12-22, the
     *  QuantifiedClusterGuard): the kernel-split landing (2026-12-19) fixed
     *  the plain loop's backtrack fallbacks, but the residue — the
     *  truncated-exit family — is the fork-grammar boundary's \X face:
     *  telling the atom's truncated exit from the loop's fallback needs
     *  unbounded lookahead over the cluster continuation, which no
     *  compile-time rule and no stateless walk can decide. Those patterns
     *  now throw {@link io.github.jemmix.tdfa.core.budget.UnsupportedPatternException}
     *  ("other libraries may support this but we don't") instead of
     *  silently returning java-divergent spans. Measured on the live JDK
     *  before the switch: every one of these shapes had divergent cells
     *  ({\tt \X+\X\X\X} on "a\u0301bc" reporting [0,4) where java refuses;
     *  {\tt \X{1,2}\X\X} missing java's [0,4); {\tt \X?\X\X} missing
     *  [0,2) even on "ab"). The UNquantified compositions stay exact —
     *  pinned beside the refusal block. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void quantifiedClusterCompositionsAreRefusedNotDiverged(RegexEngineFactory f) {
        for (String p : new String[]{"\\X+\\X\\X", "\\X*\\X\\X", "\\X+\\Xq", "\\X+\\X\\X\\X", "\\X{1,2}\\X\\X",
            "\\X{2,}\\X\\X", "\\X+\\X0", "\\X+\\X\\.", "\\X\\X+\\X", "\\X?\\X\\X",}) {
            cutRefuse(p, f);
        }
    }

    /** The unquantified compositions stay exact: with no re-entry the
     *  step-time give-back fires and the E7/E9 accept-level checks hold
     *  the line (measured at parity, including the cluster inputs where
     *  the quantified shapes diverged). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void unquantifiedClusterCompositionsStayExact(RegexEngineFactory f) {
        cutExpect("\\X\\X", "a\u0301", 0, 2, "F", f);
        cutExpect("\\X\\X\\X", "a\u0301", 0, 2, "F", f);
        cutExpect("\\X\\X\\X", "a\u0301bc", 0, 4, "[0..4)", f);
        cutExpect("\\X\\X", "a\u0301bc", 0, 4, "[0..3)", f);
        cutExpect("\\X\\X+", "a\u0301bc", 0, 4, "[0..4)", f);
        cutExpect("\\X\\X?", "a\u0301bc", 0, 4, "[0..3)[3..4)", f);
    }

    /**
     * The 2026-12-24 overnight jur soak's residue — the two \X positions
     * the flat DFA cannot answer, now REFUSED by the extended guard
     * instead of silently missing java's match:
     * a quantified {@code \X} with ANY tail (the loop's fallback exit
     * and the truncated exit are one config: {@code \X+a} on
     * {@code " a\u0301"} under {@code (?m)}, on a non-String input and
     * in the multi-valued compile found nothing where java matches
     * {@code [0,2)} — 157 RESULT_MISMATCH, 34 MVT_SINGLE and 10
     * SEQ_PATH_MISMATCH records over the run), and a {@code \X} after a
     * construct of variable length (two paths enter the atom at one
     * position and one invocation's step drops the other's completed
     * exit: {@code a?\Xb} on {@code "ab"}, {@code .*\XZ} on
     * {@code "ZZ"}, both tiers, every walk). The fixed-length prefixes and
     * the quantifier-final shapes stay exact and keep compiling.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void clusterCompositionsTheFlatDfaCannotAnswerAreRefused(RegexEngineFactory f) {
        for (String p : new String[]{"\\X+a", "\\X+x", "(?:\\X)+a", "\\X{1,}a", "\\X?\\b{g}\\XZ", "\\b{g}\\X+a",
            "\\X+\\X?", ".*\\XZ", ".?\\XZ", "\\s*\\XZ", "a?\\Xb", "a{0,2}\\Xb", "(?:ab|a)\\Xb", "(x|)\\Xb", ".*\\X\\X",
            "\\X\\X+a"}) {
            cutRefuse(p, f);
        }
    }

    /** What the extended guard must keep compiling and exact: the
     *  fixed-length prefixes (a literal, an anchor, a single-width class
     *  or dot, an exact count, an equal-length alternation, a preceding
     *  unquantified {@code \X}) and the quantifier-final shapes. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void clusterCompositionRefusalKeepsTheExactShapes(RegexEngineFactory f) {
        JurOracle.assertSameFind("ab\\Xb", "abb", f);
        JurOracle.assertSameFind("\\b\\Xb", "ab", f);
        JurOracle.assertSameFind("(?:a|b)\\Xb", "ab", f);
        JurOracle.assertSameFind("(?:ab|cd)\\Xx", "abx", f);
        JurOracle.assertSameFind(".\\Xb", "ab", f);
        JurOracle.assertSameFind(".{2}\\Xb", "abb", f);
        JurOracle.assertSameFind("[ab]\\Xb", "ab", f);
        JurOracle.assertSameFind("a(\\b)*\\Xb", "ab", f);
        JurOracle.assertSameFind("\\X\\Xb", "ab\u0301", f);
        JurOracle.assertSameFind("\\X\\X\\X", "a\u0301bc", f);
        JurOracle.assertSameFind("\\X+", "cafe\u0301", f);
        JurOracle.assertSameFind("(?:\\X)+", "cafe\u0301", f);
        JurOracle.assertSameFind("\\X\\X+", "a\u0301bc", f);
        JurOracle.assertSameFind("\\X\\X?", "a\u0301bc", f);
        JurOracle.assertSameFind("\\X{1,2}", "a\u0301bc", f);
        JurOracle.assertSameFind("\\X\\.\\X", "a\u0301", f);
    }

    /** The refusal's type contract: the pattern is not malformed — other
     *  libraries support it — and a budget-refusal catch must not swallow
     *  it (it is the PARENT of PatternTooLargeException, not a child). */
    @Test
    void theClusterRefusalIsNotASyntaxErrorNorABudgetCap() {
        assertThatThrownBy(() -> io.github.jemmix.tdfa.Pattern.compile("\\X+\\X\\X"))
            .isInstanceOf(UnsupportedPatternException.class).isNotInstanceOf(PatternTooLargeException.class)
            .isNotInstanceOf(io.github.jemmix.tdfa.core.parser.PatternSyntaxException.class)
            .hasMessageContaining("java.util.regex supports this pattern");
    }

    /** The possessive-exit completion gate (2026-12-23, the fork-grammar
     *  boundary's fixed-width face — docs/fuzz-jur-2026-11-25.md): an
     *  accept through a possessive fork's pure exit while the fork's body
     *  is live in a SUSPENDED (loop-composition) kernel races the pending
     *  iteration — java's kill fires exactly at the iteration's
     *  COMPLETION, the one timing the flat artifact cannot know (kill at
     *  the iteration's start breaks the mid-failure exits of family B,
     *  kill at the completion is positionally late for family A's early
     *  accept — the measured two-family trade-off). The gate: a
     *  compile-time lookahead over the fork's symbol-acyclic body region
     *  (the "just exponential" growth class — each step consumes one
     *  symbol, the ITERATE crossing is the answer), consulted at the
     *  accept; the recording is suppressed when the raced iteration
     *  completes over the actual input. The controls: family B's
     *  mid-failure exit, the unsuspended shapes (`a++`, `a*b*+a` — the
     *  step-time drop already handles them exactly), and the
     *  variable-width bodies (no gate — measured, their races do not
     *  manifest). Measured on the live JDK. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void possessiveExitCompletionGatesMatchTheJdk(RegexEngineFactory f) {
        // family A: the exit's accept fires before the iteration's
        // completion — the gate suppresses it, java refuses.
        cutExpect("(?:(?>[ab])[ab])++a", "abab", 0, 4, "F", f);
        cutExpect("(?:(?>[ab])[ab])++a", "aaab", 0, 4, "F", f);
        cutExpect("(?:(?>[ab])[ab])++a", "ababc", 0, 5, "F", f);
        cutExpect("(?:(?>[ab])a)++b", "ababa", 0, 5, "F", f);
        cutExpect("(?:(?>[ab]){1,2}a)++b", "ababa", 0, 5, "F", f);
        // family A's honest answers: the exit lives when the next
        // iteration fails (mid-way or at the input's end).
        cutExpect("(?:(?>[ab])[ab])++a", "aba", 0, 3, "[0..3)", f);
        cutExpect("(?:(?>[ab])a)++b", "aab", 0, 3, "[0..3)", f);
        // family B: the mid-failure exit — the lookahead says the body
        // dies, the accept commits.
        cutExpect("(?:(?>a)a)++b", "aab", 0, 3, "[0..3)", f);
        cutExpect("(?:(?>a)a)++b", "aaab", 0, 4, "[1..4)", f);
        // the unsuspended shapes: the step-time drop's exact territory,
        // never gated (a*b*+a's exit@0 lives through it).
        cutExpect("a++", "ab", 0, 2, "[0..1)", f);
        cutExpect("a++", "aa", 0, 2, "[0..2)", f);
        cutExpect("a*b*+a", "ab", 0, 2, "[0..1)", f);
        // the variable-width bodies: no gate, unchanged.
        cutExpect("(?:ab*)++x", "ababx", 0, 5, "[0..5)", f);
        cutExpect("(?:ab*)++x", "abx", 0, 3, "[0..3)", f);
        cutExpect("(?:a*b)++x", "abx", 0, 3, "[0..3)", f);
    }

    /** find-all over a region, both the engine and the literal expectation. */
    private static void cutExpect(String p, String in, int from, int to, String expect, RegexEngineFactory f) {
        PatternMatcher m = io.github.jemmix.tdfa.Pattern.compile(p, 0, f).matcher(in);
        m.region(from, to);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            b.append('[').append(m.start()).append("..").append(m.end()).append(')');
        }
        assertThat(b.toString()).as("cluster-cut %s on \"%s\" region [%d,%d)", p, vis(in), from, to)
            .isEqualTo(expect.equals("F") ? "" : expect);
    }

    /** The quantified-cluster guard: these patterns throw the "other
     *  libraries may support this but we don't" refusal. */
    private static void cutRefuse(String p, RegexEngineFactory f) {
        assertThatThrownBy(() -> io.github.jemmix.tdfa.Pattern.compile(p, 0, f)).as("quantified-cluster refusal %s", p)
            .isInstanceOf(UnsupportedPatternException.class);
    }

    /** The re2j facade keeps its literal-brace reading (re2j's alphabet —
     *  pinned by the RE2J fuzz lane), and rejects {@code \X} like re2j. */
    @Test
    void re2jFacadeKeepsTheLiteralBraceReading() {
        // \b{g} reads as \b followed by the literal "{g}": on "{g}" the
        // \b fails (both sides non-word) but on "x{g}" it matches.
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile("\\b{g}").matcher("x{g}").find()).isTrue();
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile("\\b{g}").matcher("{g}").find()).isFalse();
        assertThatThrownBy(() -> io.github.jemmix.tdfa.re2j.Pattern.compile("\\X"))
            .isInstanceOf(io.github.jemmix.tdfa.core.parser.PatternSyntaxException.class);
    }

    @Test
    void re2jFacadeKeepsRejectingTheJavaOnlyEscapes() {
        for (String p : new String[]{"\\e", "\\R", "\\N{LATIN SMALL LETTER A}", "\\cI", "\\h", "\\H", "\\V", "\\Z"}) {
            assertThatThrownBy(() -> io.github.jemmix.tdfa.re2j.Pattern.compile(p)).as("re2j rejects %s", p)
                .isInstanceOf(io.github.jemmix.tdfa.core.parser.PatternSyntaxException.class);
        }
        // re2j's \v stays the single unit U+000B (the ESCAPES_RE2 axis).
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile("\\v").matcher("a\u000Bb").find()).isTrue();
        assertThat(io.github.jemmix.tdfa.re2j.Pattern.compile("\\v").matcher("a\nb").find()).isFalse();
        // and the (?x) letter stays unbound there.
        assertThatThrownBy(() -> io.github.jemmix.tdfa.re2j.Pattern.compile("(?x)a b"))
            .isInstanceOf(io.github.jemmix.tdfa.core.parser.PatternSyntaxException.class);
    }

    // ---- the JDK-mirroring compile flags ----

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void unixLinesAndUnicodeCaseFlagsMirrorTheJdk(RegexEngineFactory f) {
        assertThat(ours(".b", "a\rb", f, io.github.jemmix.tdfa.Pattern.UNIX_LINES).find())
            .isEqualTo(jur(".b", "a\rb", J_UNIX_LINES).find());
        assertThat(ours(".b", "a\rb", f, 0).find()).isEqualTo(jur(".b", "a\rb", 0).find());
        assertThat(ours("k", "\u212A", f,
            io.github.jemmix.tdfa.Pattern.CASE_INSENSITIVE | io.github.jemmix.tdfa.Pattern.UNICODE_CASE).find())
            .isEqualTo(jur("k", "\u212A", J_CI | J_UNICODE_CASE).find());
        assertThat(ours("k", "\u212A", f, io.github.jemmix.tdfa.Pattern.CASE_INSENSITIVE).find())
            .isEqualTo(jur("k", "\u212A", J_CI).find());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void literalFlagMirrorsTheJdkIncludingTheQuirks(RegexEngineFactory f) {
        int lit = io.github.jemmix.tdfa.Pattern.LITERAL;
        String[][] cells =
            {{"a.c", "abc"}, {".${}", ".${}"}, {"a[b", "a[b"}, {"\\E", "E"}, {"\\E", "\\E"}, {"a\\Qb", "a\\Qb"}};
        for (String[] c : cells) {
            assertThat(ours(c[0], c[1], f, lit).find()).as("LITERAL %s on %s", c[0], vis(c[1]))
                .isEqualTo(jur(c[0], c[1], J_LITERAL).find());
        }
        // LITERAL | CASE_INSENSITIVE folds the quoted literals (JDK-verified).
        assertThat(ours("ab", "AB", f, lit | io.github.jemmix.tdfa.Pattern.CASE_INSENSITIVE).find())
            .isEqualTo(jur("ab", "AB", J_LITERAL | J_CI).find());
        // pattern()/flags() round-trip the ORIGINAL text and flag.
        io.github.jemmix.tdfa.Pattern p =
            io.github.jemmix.tdfa.Pattern.compile("a.b", lit | io.github.jemmix.tdfa.Pattern.CASE_INSENSITIVE, f);
        assertThat(p.pattern()).isEqualTo("a.b");
        assertThat(p.flags()).isEqualTo(lit | io.github.jemmix.tdfa.Pattern.CASE_INSENSITIVE);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void commentsFlagAndInlineXSkipTokensLikeTheJdk(RegexEngineFactory f) {
        int com = io.github.jemmix.tdfa.Pattern.COMMENTS;
        String[][] cells =
            {{"a b # c", "abd"}, {"a\\ b", "a b"}, {"[a b]", "b"}, {"[a b]", " "}, {"a *", "aa"}, {"a # z\nb", "ab"},
                {"[a - z]", "5"}, {"(?x)a b", "ab"}, {"(?x)a b(?-x)c d", "abc d"}, {"(?x:1 2)3", "123"}};
        for (String[] c : cells) {
            assertThat(ours(c[0], c[1], f, com).find()).as("COMMENTS %s on %s", c[0], vis(c[1]))
                .isEqualTo(jur(c[0], c[1], J_COMMENTS).find());
        }
        // The re2j-shaped lanes keep whitespace literal without the flag.
        assertThat(ours("a b", "ab", f, 0).find()).isEqualTo(jur("a b", "ab", 0).find());
    }

    /** One matcher shape over the three operations, for the cell runner. */
    private interface FlagOps {
        boolean find();

        boolean lookingAt();

        boolean matches();

        int start();

        int end();

        boolean hitEnd();

        boolean requireEnd();
    }

    private static FlagOps ops(Matcher m) {
        return new FlagOps() {
            public boolean find() {
                return m.find();
            }

            public boolean lookingAt() {
                return m.lookingAt();
            }

            public boolean matches() {
                return m.matches();
            }

            public int start() {
                return m.start();
            }

            public int end() {
                return m.end();
            }

            public boolean hitEnd() {
                return m.hitEnd();
            }

            public boolean requireEnd() {
                return m.requireEnd();
            }
        };
    }

    private static FlagOps ops(io.github.jemmix.tdfa.core.engine.Matcher m) {
        return new FlagOps() {
            public boolean find() {
                return m.find();
            }

            public boolean lookingAt() {
                return m.lookingAt();
            }

            public boolean matches() {
                return m.matches();
            }

            public int start() {
                return m.start();
            }

            public int end() {
                return m.end();
            }

            public boolean hitEnd() {
                return m.hitEnd();
            }

            public boolean requireEnd() {
                return m.requireEnd();
            }
        };
    }

    /** The operation's outcome and its end flags: {@code 0} = every find()
     *  span, {@code 1} = lookingAt(), {@code 2} = matches(). */
    private static String endFlagRun(FlagOps m, int op) {
        StringBuilder b = new StringBuilder();
        if (op == 0) {
            while (m.find()) {
                b.append('[').append(m.start()).append("..").append(m.end()).append(')');
            }
        } else {
            b.append(op == 1 ? m.lookingAt() : m.matches());
        }
        return b + " " + (m.hitEnd() ? "H" : "-") + (m.requireEnd() ? "R" : "-");
    }

    /**
     * Stacked zero-width heads under regions — the 2026-11-25 triage's
     * P5 item, the whole probed grid (44 patterns × 9 inputs × 4 regions ×
     * the 4 bounds combos × the operations: 13,464 cells, spans and
     * flags). Two rules carried it:
     * <ul>
     * <li>java runs a branch's zero-width nodes IN SEQUENCE and the
     * branch dies at the first that fails, so a gate holding before a
     * later one fails leaves its flags — {@code $\A9} on {@code "9\n"}
     * under {@code find()} sets both flags where {@code \A$9} sets none,
     * the two artifacts carrying the same gate bit-set. The probe walks
     * each edge's gates in the artifact's source order
     * ({@code GateOrder}); before, it treated a mask as a set: right when
     * the holding gate came first, wrong when it followed the failing
     * one (750 cells). Two alternatives through the same gates in
     * opposite directions ({@code (?:$\A|\A$)9}) reach one consuming node
     * with one mask and java's flags are the union over both — a cycle
     * in that order, whose gates the probe credits unconditionally.</li>
     * <li>{@code (?m)^} refuses the end index outright and says so with
     * hitEnd (java's {@code Caret}: "Perl does not match ^ at end of
     * input even after newline") — {@code (?m)^$9} over an empty region
     * at the text end reports hitEnd, and its {@code $} never runs
     * (the last 55 cells).</li>
     * </ul>
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void endFlagsOfStackedZeroWidthHeadsMirrorTheOracle(RegexEngineFactory f) {
        String[] pats = {"$\\A9", "\\A$9", "^$a", "$^9", "\\z\\A", "\\A\\z", "\\Z\\z9", "\\b\\B9", "$$9", "^^a",
            "\\A\\A9", "$\\b9", "\\b$9", "\\B\\b{g}x", "$\\b{g}x", "\\z$9", "^\\z9", "(?m)$^9", "$\\Z9", "\\Z\\Z9",
            "\\b\\b9", "\\A\\A\\A", "$$^\\A", "\\b\\B", "\\B\\b", "$\\A", "\\A$", "(?m)^$9", "\\Z\\z\\A", "^\\A9",
            "\\A^9", "\\z\\Z9", "\\b\\b\\b9", "$\\z9", "\\A\\Z$9",
            // gates on an ε-cycle: two alternatives through the same gates in opposite directions
            "(?:$\\A|\\A$)9", "(?:\\A$|$\\A)9", "(?:\\b\\A|\\A\\b)x", "(?:$\\b{g}|\\b{g}$)x", "(?:\\z$\\A|\\z\\A$)9",
            "(?m)(?:$^|^$)9", "(?:\\z\\A|\\A\\z)",
            // gates of different alternatives (one consuming node, several masks)
            "(?:\\A|\\b)x", "(?:\\Ax|\\b\\Ax)"};
        String[] inputs = {"99", "a9", "9", "a 9", "x\n9", "", "ab", "9\n", "\n9"};
        for (String p : pats) {
            java.util.regex.Pattern jp = java.util.regex.Pattern.compile(p);
            TDFAPattern compiled = (TDFAPattern) io.github.jemmix.tdfa.Pattern.compile(p, 0, f);
            for (String in : inputs) {
                int len = in.length();
                int[][] regs = {{0, len}, {1, len}, {0, Math.max(1, len - 1)}, {len, len}};
                for (int[] reg : regs) {
                    for (boolean anch : new boolean[]{true, false}) {
                        for (boolean tr : new boolean[]{false, true}) {
                            for (int op = 0; op < 3; op++) {
                                if (reg[0] > reg[1] || reg[1] > len) {
                                    continue;
                                }
                                Matcher jm = jp.matcher(in);
                                jm.region(reg[0], reg[1]).useAnchoringBounds(anch).useTransparentBounds(tr);
                                PatternMatcher om = compiled.matcher(in);
                                om.region(reg[0], reg[1]).useAnchoringBounds(anch).useTransparentBounds(tr);
                                assertThat(endFlagRun(ops(om), op)).as("%s on %s [%d,%d) %s%s op=%d", p, vis(in),
                                    reg[0], reg[1], anch ? "a" : "A", tr ? "t" : "T", op)
                                    .isEqualTo(endFlagRun(ops(jm), op));
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Two walk rules of the failure probe, witnessed on grapheme shapes
     * under regions (the P5 sweep's residue once the gate rules landed;
     * spans and the end flags, all four bounds combos, every operation):
     * <ul>
     * <li>a SUPPLEMENTARY step lands two units past its position. The
     * scan used to step its arrivals on the lone low surrogate at
     * {@code p+1} — no position of the codepoint walk — reaching the
     * lone-surrogate states of a {@code \X} artifact and the accept its
     * {@code \b{g}} gates: {@code \X\X\b{g}} over one cluster reported
     * requireEnd where java reports hitEnd alone. The arrivals now skip
     * that position.</li>
     * <li>a state reached AT the region end reads past it only through
     * an accept or an edge whose gates hold. "Alive at the end" used to
     * mean hitEnd whatever came next: over a cluster the region cuts,
     * {@code .\b{g}} consumes to {@code to} and java's {@code \b{g}}
     * fails without a read — no flag.</li>
     * </ul>
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void endFlagsOfGraphemeShapesUnderRegionsMirrorTheOracle(RegexEngineFactory f) {
        // [pattern, input, from, to]
        String[][] cells = {{"\\X\\X\\b{g}", "\uD83D\uDC4D", "0", "2"}, {"\\X\\X\\b{g}", "\uD83D\uDC4Dx", "0", "2"},
            {"\\X\\X\\b{g}", "x\uD83D\uDC4D", "1", "3"}, {".\\b{g}", "a\u0301", "0", "1"},
            {".\\b{g}", "e\u0301", "0", "1"}, {".\\b{g}", "\r\n", "0", "1"}, {".\\b{g}", "\u0915\u094D", "0", "1"},
            {".\\b{g}", "\uD83D\uDC4D\uD83C\uDFFB", "1", "2"}, {"(?s).\\b{g}", "1\u0301\u0302", "0", "1"},
            {"(?s).\\b{g}", "a\r\nb", "0", "1"}, {"(?s).\\b{g}", "\u0915\u094D\u0937", "1", "2"},
            {"(?s).\\b{g}", "\uD83D\uDC4D\uD83C\uDFFB", "0", "2"}};
        boolean[][] combos = {{true, false}, {false, false}, {true, true}, {false, true}};
        for (String[] c : cells) {
            int from = Integer.parseInt(c[2]);
            int to = Integer.parseInt(c[3]);
            for (boolean[] cb : combos) {
                String where = String.format("%s on %s region(%d,%d) %s", c[0], vis(c[1]), from, to,
                    (cb[0] ? "a" : "A") + (cb[1] ? "t" : "T"));
                Matcher jm = jur(c[0], c[1], 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                io.github.jemmix.tdfa.core.engine.Matcher om =
                    ours(c[0], c[1], f, 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                assertThat(endFlagRun(ops(om), 0)).as("find(): " + where).isEqualTo(endFlagRun(ops(jm), 0));
                Matcher jl = jur(c[0], c[1], 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                io.github.jemmix.tdfa.core.engine.Matcher ol =
                    ours(c[0], c[1], f, 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                assertThat(endFlagRun(ops(ol), 1)).as("lookingAt(): " + where).isEqualTo(endFlagRun(ops(jl), 1));
                if (cb[0] && !cb[1]) {
                    Matcher gm = jur(c[0], c[1], 0).region(from, to);
                    io.github.jemmix.tdfa.core.engine.Matcher og = ours(c[0], c[1], f, 0).region(from, to);
                    assertThat(endFlagRun(ops(og), 2)).as("matches(): " + where).isEqualTo(endFlagRun(ops(gm), 2));
                }
            }
        }
    }

    /**
     * {@code matches()} under every bounds combo and over a region that
     * splits or cuts a surrogate pair — the triage's P3 (2026-12-04). It
     * used to throw under a non-default combo over a position-predicate
     * artifact (the whole engine cannot bound the flags), and the fuzzer
     * skipped its M probe over a pair-splitting region: the whole
     * (ENDANCHOR) discipline had no region walk that honored the
     * leftmost-first cuts. The seam's whole walk now dispatches on the
     * uncut whole relation like the whole engine does — a dead marker is a
     * find/lookingAt cut, and matches() must backtrack through it when the
     * higher-priority accept cannot end at {@code to}: {@code \b|a} over
     * {@code "aa"} with {@code region(0,1)} — java's {@code \b} accepts at
     * 0, the end check fails, {@code a} matches. Result and end flags,
     * all four combos.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void matchesUnderEveryComboAndOverSplitRegionsMirrorsTheOracle(RegexEngineFactory f) {
        String[] pats = {"\\b|a", "a|\\b", "\\b|ab", "(?:\\b|a)", "a?", "a*", "a|ab", "\\ba\\b", "^a$", "\\Aa\\z",
            "a\\b", "(?m)a$", "\\Gab", "ab", "a", "\\b|\\d|ab", "\\b|a\\b"};
        String[] inputs =
            {"a", "ab", "aa", "xa", "ax", "a\uD83D\uDC4Db", "x\uD83D\uDC4Dy", "\uD83D\uDC4D", "abab", "ba"};
        int[][] regions = {{0, -1}, {1, -1}, {0, -2}, {1, -2}, {1, 1}, {0, 1}, {0, 2}, {1, 2}, {2, 2}, {2, 3}, {1, 3},
            {2, 4}, {0, 3}, {1, 4}, {3, 3}, {3, 4}, {2, 5}};
        int cells = 0;
        for (String p : pats) {
            java.util.regex.Pattern jp = java.util.regex.Pattern.compile(p);
            TDFAPattern compiled = (TDFAPattern) io.github.jemmix.tdfa.Pattern.compile(p, 0, f);
            for (String in : inputs) {
                int len = in.length();
                for (int[] reg : regions) {
                    int from = reg[0];
                    int to = reg[1] < 0 ? len + 1 + reg[1] : reg[1]; // -1 = len, -2 = len - 1
                    if (from > to || to > len) {
                        continue;
                    }
                    for (boolean anch : new boolean[]{true, false}) {
                        for (boolean tr : new boolean[]{false, true}) {
                            cells++;
                            Matcher jm =
                                jp.matcher(in).region(from, to).useAnchoringBounds(anch).useTransparentBounds(tr);
                            io.github.jemmix.tdfa.core.engine.Matcher om =
                                compiled.matcher(in).region(from, to).useAnchoringBounds(anch).useTransparentBounds(tr);
                            assertThat(endFlagRun(ops(om), 2)).as("%s matches() on %s region(%d,%d) %s%s", p, vis(in),
                                from, to, anch ? "a" : "A", tr ? "t" : "T").isEqualTo(endFlagRun(ops(jm), 2));
                        }
                    }
                }
            }
        }
        assertThat(cells).as("the grid's size — a silently empty grid must fail").isEqualTo(7276);
    }

    /**
     * F12 (found 2026-12-05, while gridding P3): java's {@code \b} counts a
     * NON-SPACING MARK with a base character as a word character —
     * {@code Bound.check}'s {@code hasBaseCharacter} scans back over marks
     * to a letter-or-digit, down to the read window's start (the region
     * head under opaque bounds, 0 under transparent). The engine's word
     * pair treated every mark as non-word: on the identity region,
     * {@code \b} on {@code "e\u0301"} matched 0 and 1 here against 0 and
     * 2 in java — every decomposed text, every tier. Spans and flags over
     * the mark corpus (Latin, Devanagari, Arabic, Thai, Hangul), both
     * word modes ({@code (?u)} here is java's {@code (?U)} — the lane's
     * documented spelling swap), {@code \B} as the complement, regions
     * and all four bounds combos.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void wordBoundariesCountAMarksBaseCharacter(RegexEngineFactory f) {
        String[] pats = {"\\b", "\\B", "\\ba\\b", "x\\b", "\\bx", "\\b\\w+", "(?u)\\b", "(?u)\\B", "(?u)\\w"};
        String[] ins = {"e\u0301", "e\u0301x", "x e\u0301", "\u0301e", "a\u0301\u0302b", "1\u0301", " \u0301a",
            "\u0301", "e\u0301 ", "क्ष", "हिन्दी", "क्ष\u094D", "अ\u093C", "ا\u064Bل", "กั", "e\u0301\u0301f"};
        int cells = 0;
        for (String p : pats) {
            java.util.regex.Pattern jp = java.util.regex.Pattern.compile(p.replace("(?u)", "(?U)"));
            TDFAPattern compiled = (TDFAPattern) io.github.jemmix.tdfa.Pattern.compile(p, 0, f);
            for (String in : ins) {
                int len = in.length();
                int[][] regs = {{0, len}, {1, len}, {0, Math.max(0, len - 1)}, {1, Math.max(1, len - 1)}, {0, 1},
                    {1, 1}, {0, 2}, {2, len}};
                for (int[] reg : regs) {
                    if (reg[0] > reg[1] || reg[1] > len) {
                        continue;
                    }
                    for (boolean anch : new boolean[]{true, false}) {
                        for (boolean tr : new boolean[]{false, true}) {
                            cells++;
                            Matcher jm =
                                jp.matcher(in).region(reg[0], reg[1]).useAnchoringBounds(anch).useTransparentBounds(tr);
                            io.github.jemmix.tdfa.core.engine.Matcher om = compiled.matcher(in).region(reg[0], reg[1])
                                .useAnchoringBounds(anch).useTransparentBounds(tr);
                            assertThat(endFlagRun(ops(om), 0)).as("%s on %s region(%d,%d) %s%s", p, vis(in), reg[0],
                                reg[1], anch ? "a" : "A", tr ? "t" : "T").isEqualTo(endFlagRun(ops(jm), 0));
                        }
                    }
                }
            }
        }
        assertThat(cells).as("the corpus's size — a silently empty grid must fail").isEqualTo(4536);
    }

    /**
     * A {@code $}-carrying pattern over a region that starts at the
     * {@code \n} of a {@code \r\n} (the 2026-12-24 overnight jur soak:
     * {@code $} on {@code "…\r\n\r"} with {@code region(15, 16)} under the
     * default bounds matched at 15 where java holds for 16; 12
     * {@code REGION_MISMATCH} records over the run). java's {@code Dollar}
     * refuses the position between {@code \r} and {@code \n} by reading the
     * unit BEFORE the position against the full text — under every bounds
     * combo, so also under the default one, where the engine serves a
     * subSequence view that cannot see a {@code \r} before its start.
     * The same read is in {@code \Z}, {@code (?m)$} and the scoped
     * {@code (?-d)} twin; {@code (?d)$} (java's {@code UnixDollar}) and
     * {@code \b} have no such read and stay view-exact (the controls).
     * Spans only — find iteration, {@code lookingAt()} and {@code matches()}
     * — all four bounds combos, every region of each input.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void dollarNeverSplitsACrLfAtTheRegionStart(RegexEngineFactory f) {
        String[] pats = {"$", "\\Z", "(?m)$", "(?-d)$", "(?:Z)?$", "\\r?$", "a$", "x$", "(?d)$", "\\b"};
        String[] ins = {"a\r\nb\r\n", "\r\n", "a\r\n\r\n", "xz\n", "\r\n\r\n", "a\nb\n"};
        int cells = 0;
        for (String p : pats) {
            java.util.regex.Pattern jp = java.util.regex.Pattern.compile(p);
            TDFAPattern compiled = (TDFAPattern) io.github.jemmix.tdfa.Pattern.compile(p, 0, f);
            for (String in : ins) {
                int len = in.length();
                for (int from = 0; from <= len; from++) {
                    for (int to = from; to <= len; to++) {
                        for (boolean anch : new boolean[]{true, false}) {
                            for (boolean tr : new boolean[]{false, true}) {
                                cells++;
                                String why = "%s on %s region(%d,%d) %s%s";
                                String ctx = String.format(why, p, vis(in), from, to, anch ? "a" : "A", tr ? "t" : "T");
                                Matcher jm =
                                    jp.matcher(in).region(from, to).useAnchoringBounds(anch).useTransparentBounds(tr);
                                io.github.jemmix.tdfa.core.engine.Matcher om = compiled.matcher(in).region(from, to)
                                    .useAnchoringBounds(anch).useTransparentBounds(tr);
                                StringBuilder js = new StringBuilder();
                                while (jm.find()) {
                                    js.append('[').append(jm.start()).append("..").append(jm.end()).append(')');
                                }
                                StringBuilder os = new StringBuilder();
                                while (om.find()) {
                                    os.append('[').append(om.start()).append("..").append(om.end()).append(')');
                                }
                                assertThat(os.toString()).as("find " + ctx).isEqualTo(js.toString());
                                Matcher jl =
                                    jp.matcher(in).region(from, to).useAnchoringBounds(anch).useTransparentBounds(tr);
                                io.github.jemmix.tdfa.core.engine.Matcher ol = compiled.matcher(in).region(from, to)
                                    .useAnchoringBounds(anch).useTransparentBounds(tr);
                                assertThat(ol.lookingAt() ? ol.start() + ".." + ol.end() : "none")
                                    .as("lookingAt " + ctx)
                                    .isEqualTo(jl.lookingAt() ? jl.start() + ".." + jl.end() : "none");
                                Matcher jmm =
                                    jp.matcher(in).region(from, to).useAnchoringBounds(anch).useTransparentBounds(tr);
                                io.github.jemmix.tdfa.core.engine.Matcher omm = compiled.matcher(in).region(from, to)
                                    .useAnchoringBounds(anch).useTransparentBounds(tr);
                                assertThat(omm.matches() ? omm.start() + ".." + omm.end() : "none").as("matches " + ctx)
                                    .isEqualTo(jmm.matches() ? jmm.start() + ".." + jmm.end() : "none");
                            }
                        }
                    }
                }
            }
        }
        assertThat(cells).as("the grid's size — a silently empty grid must fail").isEqualTo(3_800);
    }

    // ---- usePattern / snapshot / function replace ----

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void hitEndAfterFailedAnchoredOpsMirrorsTheOracle(RegexEngineFactory f) {
        // java resets hitEnd/requireEnd per OPERATION: a failed
        // matches()/lookingAt() reports the anchored walk's own flags
        // (the matchRoot entry — no Start scan), never the failed-search
        // rule. The pre-region-fix probe reported the scan rule here.
        String[][] cells = {{"x\\b", "xa"}, {"abc", "xxab"}, {"a+", "b"}, {"a\\d", "xxab"}, {"a$", "xab"},
            {"\\bx", "ab"}, {"a*", "b"}, {"(a)|(b)", "cd"}, {"a|ab", "x"}, {"ab9", "ab\u0301c"}};
        for (String[] cell : cells) {
            for (String op : new String[]{"matches", "lookingAt"}) {
                Matcher jm = jur(cell[0], cell[1], 0);
                PatternMatcher om = ours(cell[0], cell[1], f, 0);
                boolean jf = "matches".equals(op) ? jm.matches() : jm.lookingAt();
                boolean of = "matches".equals(op) ? om.matches() : om.lookingAt();
                assertThat(of).as("%s %s on %s", op, cell[0], vis(cell[1])).isEqualTo(jf);
                assertThat(om.hitEnd()).as("%s hitEnd %s on %s", op, cell[0], vis(cell[1])).isEqualTo(jm.hitEnd());
                assertThat(om.requireEnd()).as("%s requireEnd %s on %s", op, cell[0], vis(cell[1]))
                    .isEqualTo(jm.requireEnd());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void regionsCuttingSurrogatePairsMirrorTheOracle(RegexEngineFactory f) {
        // A region end that CUTS a pair, and a region start that SPLITS
        // one: java's nodes read full codepoints across the edges (the
        // consumption must fit within `to`), so the subSequence view —
        // which hands the engine genuinely-lone surrogates — would lie;
        // both regions serve through the seam's bounded walk.
        String in = "ab\uD835\uDD04cd";
        Matcher jm = jur(".", in, 0);
        PatternMatcher om = ours(".", in, f, 0);
        jm.region(2, 3);
        om.region(2, 3);
        assertThat(om.find()).as("cut pair: the high half alone never matches").isEqualTo(jm.find()).isFalse();
        assertThat(om.hitEnd()).isEqualTo(jm.hitEnd());
        Matcher jl = jur("[^x]+", in, 0);
        PatternMatcher ol = ours("[^x]+", in, f, 0);
        jl.region(2, 3);
        ol.region(2, 3);
        // A JDK bug, pinned both ways (JDK-8394894, the greedy half): the
        // greedy loop over a bare property reads the LONE high half as one
        // unit where the same atom unquantified reads the full codepoint
        // and dies on the consumption-fits check. The engine serves the
        // patched reading — the vendored oracle's 0004 gives it to the JDK
        // too (docs/jdk-grapheme-bugs.md); the stock JDK keeps the bug.
        assertThat(jl.find()).as("stock JDK: the greedy loop consumes the cut high half").isTrue();
        assertThat(ol.find()).as("our bounded walk stays codepoint-exact").isFalse();
        Matcher jw = jur("\\b", in, 0);
        PatternMatcher ow = ours("\\b", in, f, 0);
        jw.region(3, 6); // splits the pair: position 3 is the low half
        ow.region(3, 6);
        assertThat(ow.find()).as("split start: the word pair reads across the edge").isEqualTo(jw.find());
        assertThat(ow.start()).isEqualTo(jw.start());
    }

    /** F3's first row (the 2026-11-25 triage): {@code \b{g}}'s scan origin
     *  under the DEFAULT bounds, where a region is served through a
     *  subSequence view. java scans clusters forward from the previous
     *  match's end (0 after a reset) over the FULL text; the origin was
     *  read as a view index, so interior positions read "before the next
     *  boundary" ({@code \b{g}} with {@code region(1,4)} on {@code "abcd"}
     *  iterated 1, 3, 4 where java iterates 1, 2, 3, 4). Two shapes: the
     *  origin INSIDE the view (a continuation find — rebased with the
     *  {@code \G} base), and the origin BEFORE it (the first operation after
     *  a reset — java's scan from 0 can put a boundary inside the region
     *  that no view-local scan sees: three regional indicators with
     *  {@code region(1,3)}, where java holds at 2). Spans and the end
     *  flags, all three operations (the flags landed with the triage's
     *  P5). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void graphemeBoundaryScanOriginUnderARegionView(RegexEngineFactory f) {
        String ri = "\uD83C\uDDFA";
        // [pattern, input, from, to]
        String[][] cells = {{"\\b{g}", "abcd", "1", "4"}, {"\\X\\b{g}", "e\u0301xy", "1", "4"},
            {"\\b{g}", ri + ri + ri + "x", "1", "3"}, {"\\b{g}.", ri + ri + ri + "x", "1", "3"},
            {"\\b{g}", "a\r\nb", "2", "4"}, {"\\b{g}a", "xa\u0301y", "1", "4"}, {"a\\b{g}", "za\u0301bc", "1", "5"},
            {"\\b{g}", "x", "1", "1"}};
        for (String[] c : cells) {
            int from = Integer.parseInt(c[2]);
            int to = Integer.parseInt(c[3]);
            Matcher jm = jur(c[0], c[1], 0);
            PatternMatcher om = ours(c[0], c[1], f, 0);
            jm.region(from, to);
            om.region(from, to);
            String where = String.format("%s on %s region(%d,%d)", c[0], vis(c[1]), from, to);
            assertThat(spans(om)).as("\\b{g} spans under region(%d,%d): %s on %s", from, to, c[0], vis(c[1]))
                .isEqualTo(spans(jm));
            assertThat(om.hitEnd()).as("hitEnd after find(): " + where).isEqualTo(jm.hitEnd());
            assertThat(om.requireEnd()).as("requireEnd after find(): " + where).isEqualTo(jm.requireEnd());
            Matcher jl = jur(c[0], c[1], 0).region(from, to);
            io.github.jemmix.tdfa.core.engine.Matcher ol = ours(c[0], c[1], f, 0).region(from, to);
            assertThat(ol.lookingAt()).as("lookingAt %s on %s", c[0], vis(c[1])).isEqualTo(jl.lookingAt());
            assertThat(ol.hitEnd()).as("hitEnd after lookingAt(): " + where).isEqualTo(jl.hitEnd());
            assertThat(ol.requireEnd()).as("requireEnd after lookingAt(): " + where).isEqualTo(jl.requireEnd());
            Matcher gm = jur(c[0], c[1], 0).region(from, to);
            io.github.jemmix.tdfa.core.engine.Matcher og = ours(c[0], c[1], f, 0).region(from, to);
            assertThat(og.matches()).as("matches %s on %s", c[0], vis(c[1])).isEqualTo(gm.matches());
            assertThat(og.hitEnd()).as("hitEnd after matches(): " + where).isEqualTo(gm.hitEnd());
            assertThat(og.requireEnd()).as("requireEnd after matches(): " + where).isEqualTo(gm.requireEnd());
        }
    }

    /** F3's second row (the 2026-11-25 triage): {@code \b{g}}'s start/end
     *  pair is java's {@code GraphemeBound} pair — keyed on
     *  {@code transparentBounds} (the region edges when opaque, the text
     *  edges when transparent), NOT on the anchor bases, which follow
     *  {@code anchoringBounds}. The two disagree in exactly two combos, as
     *  mirror images: {@code \b{g}} on {@code "e\u0301xy"} with
     *  {@code region(1,4)} holds at 1 under anchoring-off/opaque (the region
     *  start is the node's start index) and at 2 under anchoring-on/
     *  transparent (there 1 lies inside the cluster {@code "e\u0301"}). The
     *  engine keyed the pair on the anchor bases and answered the mirror
     *  image. Whether java's choice of flag is intended is an open question
     *  under JDK-8394894; parity mirrors it. Spans, {@code lookingAt()},
     *  {@code matches()} and the end flags, all four combos. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void graphemeBoundaryBasePairFollowsTransparency(RegexEngineFactory f) {
        String ri = "\uD83C\uDDFA";
        // [pattern, input, from, to]
        String[][] cells = {{"\\b{g}", "e\u0301xy", "1", "4"}, {"\\b{g}", "abcd", "1", "4"},
            {"\\b{g}", "e\u0301", "0", "1"}, {"\\b{g}", ri + ri + "x", "1", "3"}, {"\\b{g}.", ri + ri + "x", "1", "3"},
            {"\\b{g}a", "xa\u0301y", "1", "4"}, {"a\\b{g}", "za\u0301bc", "1", "5"}, {"\\b{g}", "x", "1", "1"}};
        boolean[][] combos = {{true, false}, {false, false}, {true, true}, {false, true}};
        for (String[] c : cells) {
            int from = Integer.parseInt(c[2]);
            int to = Integer.parseInt(c[3]);
            for (boolean[] cb : combos) {
                String combo = (cb[0] ? "a" : "A") + (cb[1] ? "t" : "T");
                Matcher jm = jur(c[0], c[1], 0);
                PatternMatcher om = ours(c[0], c[1], f, 0);
                jm.region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                om.region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                String where = String.format("%s on %s region(%d,%d) %s", c[0], vis(c[1]), from, to, combo);
                assertThat(spans(om)).as("spans: " + where).isEqualTo(spans(jm));
                assertThat(om.hitEnd()).as("hitEnd after find(): " + where).isEqualTo(jm.hitEnd());
                assertThat(om.requireEnd()).as("requireEnd after find(): " + where).isEqualTo(jm.requireEnd());
                Matcher jl = jur(c[0], c[1], 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                io.github.jemmix.tdfa.core.engine.Matcher ol =
                    ours(c[0], c[1], f, 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                assertThat(ol.lookingAt()).as("lookingAt(): " + where).isEqualTo(jl.lookingAt());
                assertThat(ol.hitEnd()).as("hitEnd after lookingAt(): " + where).isEqualTo(jl.hitEnd());
                assertThat(ol.requireEnd()).as("requireEnd after lookingAt(): " + where).isEqualTo(jl.requireEnd());
                Matcher gm = jur(c[0], c[1], 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                io.github.jemmix.tdfa.core.engine.Matcher og =
                    ours(c[0], c[1], f, 0).region(from, to).useAnchoringBounds(cb[0]).useTransparentBounds(cb[1]);
                assertThat(og.matches()).as("matches(): " + where).isEqualTo(gm.matches());
                assertThat(og.hitEnd()).as("hitEnd after matches(): " + where).isEqualTo(gm.hitEnd());
                assertThat(og.requireEnd()).as("requireEnd after matches(): " + where).isEqualTo(gm.requireEnd());
            }
        }
    }

    private static String spans(Matcher m) {
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            sb.append('[').append(m.start()).append("..").append(m.end()).append(')');
        }
        return sb.toString();
    }

    private static String spans(PatternMatcher m) {
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            sb.append('[').append(m.start()).append("..").append(m.end()).append(')');
        }
        return sb.toString();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void regionContinuationFindsKeepTheRegionHeadBases(RegexEngineFactory f) {
        // A continuation find's search starts past the region head, but
        // every position predicate still anchors at the HEAD (java's
        // matcher.from/to) — the pre-fix seam shifted the bases with the
        // search start, so the second (?m)a$ (anchored at the region END,
        // found from the continuation position 3) never matched.
        Matcher jm = jur("(?m)a$", "za\na", 0);
        PatternMatcher om = ours("(?m)a$", "za\na", f, 0);
        jm.region(1, 4);
        om.region(1, 4);
        assertThat(om.find()).as("first find").isEqualTo(jm.find());
        assertThat(om.group()).isEqualTo(jm.group());
        assertThat(om.find()).as("continuation find (bases at the region head)").isEqualTo(jm.find());
        assertThat(om.group()).as("continuation span").isEqualTo(jm.group());
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void usePatternKeepsPositionAndLosesGroups(RegexEngineFactory f) {
        // Full JDK contract on EVERY tier: position and append state kept,
        // group info lost. Generated shells rebind the machinery engines
        // and route through the machinery implementations (the retarget
        // bail); plain machinery matchers just rebind.
        Matcher jm = jur("ab", "xabqb", 0);
        PatternMatcher om = io.github.jemmix.tdfa.Pattern.compile("ab", 0, f).matcher("xabqb");
        assertThat(om.find()).isTrue();
        assertThat(jm.find()).isTrue();
        assertThat(om.group()).isEqualTo("ab");
        om.usePattern((TDFAPattern) io.github.jemmix.tdfa.Pattern.compile("(b)", 0, f));
        jm.usePattern(java.util.regex.Pattern.compile("(b)"));
        // Group info lost until the next match — the JDK's null group
        // shape (a previous match leaves `first` set: no throw).
        assertThat(om.group()).isNull();
        assertThat(jm.group()).isNull();
        // Position kept: the next find continues after the last match —
        // the b INSIDE it (index 2) is skipped, the one at 4 is found —
        // by the NEW pattern.
        assertThat(om.find()).isTrue();
        assertThat(jm.find()).isTrue();
        assertThat(om.group()).isEqualTo(jm.group()).isEqualTo("b");
        assertThat(om.start()).isEqualTo(jm.start()).isEqualTo(4);
        assertThat(om.group(1)).isEqualTo("b");
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void generatedTierShellsRetargetToTheMachineryRoute(RegexEngineFactory f) {
        // The generated shell's fast paths bake the compile-time artifact:
        // before the retarget they serve it; after usePattern the shell
        // serves the NEW pattern through the machinery implementations.
        PatternMatcher m = io.github.jemmix.tdfa.Pattern.compile("a+", 0, f).matcher("xaaxa");
        if (m.getClass() == PatternMatcher.class) {
            return; // plain machinery matcher — nothing shell-specific to pin
        }
        assertThat(m.find()).isTrue();
        assertThat(m.group()).isEqualTo("aa");
        m.usePattern((TDFAPattern) io.github.jemmix.tdfa.Pattern.compile("x", 0, f));
        assertThat(m.find()).isTrue();
        assertThat(m.group()).isEqualTo("x");
        assertThat(m.start()).isEqualTo(3); // continuation from the old match's end
        assertThat(m.matches()).isFalse(); // "xaaxa" does not wholly match "x"
    }

    // ---- \G: the previous-match-end anchor (java's oldLast protocol) ----

    /** The full \G protocol against the live JDK oracle, both engine
     *  tiers: the base is the op's start on a fresh matcher, the previous
     *  match's end after one (source-pinned from the vendored Matcher —
     *  {@code oldLast = last} at op end, success and failure alike; a
     *  failed search moves nothing), and the protocol edges (find(int),
     *  region, reset, usePattern, the empty-match bump) move it exactly
     *  like java's. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void gAnchorMirrorsTheJdkProtocol(RegexEngineFactory f) {
        // The tokenizer loop: base follows each match's end.
        Matcher jm = jur("\\Gab", "ababxab", 0);
        PatternMatcher om = io.github.jemmix.tdfa.Pattern.compile("\\Gab", 0, f).matcher("ababxab");
        StringBuilder js = new StringBuilder(), os = new StringBuilder();
        while (jm.find()) {
            js.append(jm.group()).append('@').append(jm.start()).append(' ');
        }
        while (om.find()) {
            os.append(om.group()).append('@').append(om.start()).append(' ');
        }
        assertThat(os.toString()).isEqualTo(js.toString()).isEqualTo("ab@0 ab@2 ");

        // Fresh base is the op's start (0): \Gxx matches, \Gax cannot.
        assertThat(oursFind("\\Gxx", "xxax", f)).isTrue();
        assertThat(oursFind("\\Gax", "xxax", f)).isFalse();

        // A failed search keeps the base (m3 stays false forever).
        PatternMatcher m3 = io.github.jemmix.tdfa.Pattern.compile("\\Gab", 0, f).matcher("xxab");
        assertThat(m3.find()).isFalse();
        assertThat(m3.find()).isFalse();

        // find(int) resets the base to the given start.
        PatternMatcher m5 = io.github.jemmix.tdfa.Pattern.compile("\\Ga", 0, f).matcher("aabcaa");
        assertThat(m5.find(1)).isTrue();
        assertThat(m5.start()).isEqualTo(1);

        // A fresh region bases \G at the region head (absolute).
        PatternMatcher m6 = io.github.jemmix.tdfa.Pattern.compile("\\Gb+", 0, f).matcher("aaabbb");
        m6.region(3, 6);
        assertThat(m6.find()).isTrue();
        assertThat(m6.start()).isEqualTo(3);

        // Mid-pattern \G compares the walk position to the base.
        assertThat(oursFind("a\\Gb", "ab", f)).isFalse();

        // The anchored ops evaluate \G at 0.
        assertThat(io.github.jemmix.tdfa.Pattern.compile("\\Gam", 0, f).matcher("amp").lookingAt()).isTrue();
        assertThat(io.github.jemmix.tdfa.Pattern.compile("\\Gam.*", 0, f).matcher("amp").matches()).isTrue();
        assertThat(io.github.jemmix.tdfa.Pattern.compile("\\Gam", 0, f).matcher("amp").matches()).isFalse();

        // reset() restores the fresh base (no \Gab at 0 here).
        PatternMatcher m8 = io.github.jemmix.tdfa.Pattern.compile("\\Gab", 0, f).matcher("xxabxxab");
        assertThat(m8.find()).isFalse();
        m8.reset();
        assertThat(m8.find()).isFalse();

        // usePattern keeps the base: the ab AT the old match's end serves.
        PatternMatcher m9 = io.github.jemmix.tdfa.Pattern.compile("ab", 0, f).matcher("xxabab");
        assertThat(m9.find()).isTrue();
        assertThat(m9.start()).isEqualTo(2);
        m9.usePattern((TDFAPattern) io.github.jemmix.tdfa.Pattern.compile("\\Gab", 0, f));
        assertThat(m9.find()).isTrue();
        assertThat(m9.start()).isEqualTo(4);

        // The empty-match bump: after aa and the empty match at 2, the
        // base stays 2 while the scan bumps past — \G dies, exactly like
        // the JDK's oldLast.
        Matcher jm11 = jur("\\Ga*", "aab", 0);
        PatternMatcher m11 = io.github.jemmix.tdfa.Pattern.compile("\\Ga*", 0, f).matcher("aab");
        assertThat(jm11.find()).isTrue();
        assertThat(m11.find()).isTrue();
        assertThat(m11.group()).isEqualTo(jm11.group()).isEqualTo("aa");
        assertThat(jm11.find()).isTrue();
        assertThat(m11.find()).isTrue();
        assertThat(m11.group()).isEmpty();
        assertThat(m11.start()).isEqualTo(jm11.start()).isEqualTo(2);
        assertThat(jm11.find()).isFalse();
        assertThat(m11.find()).isFalse();
    }

    private static boolean oursFind(String p, String in, RegexEngineFactory f) {
        return io.github.jemmix.tdfa.Pattern.compile(p, 0, f).matcher(in).find();
    }

    /** The RE2 lineage has no \G: the re2j facade rejects the spelling
     *  like its oracle (the escape alphabet's closed set). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void re2jFacadeRejectsGAnchor(RegexEngineFactory factory) {
        assertSameCompileReject("\\Gab", factory);
        assertSameCompileReject("a\\Gb", factory);
    }

    // ---- possessive quantifiers (docs/possessive-quantifiers.md) ----

    /** The possessive family against the live JDK oracle, both engine
     *  tiers — the language shrinks wherever backtracking would give
     *  back, the tags stay greedy-coincident (the first-preference
     *  path), and the nested-repetition rejects keep java's shape. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void possessiveQuantifiersMirrorTheJdk(RegexEngineFactory f) {
        // Never give back: the quantifier ate what the continuation needed.
        // The bounded {min,max}+ shapes ride the possessive wrap's exit hub
        // (x{m,n}+ == (?>x{m,n}), the atomic shape) so the give-back sees
        // their continuations too.
        JurOracle.assertSameFind("a++a", "aa", f);
        JurOracle.assertSameFind("a*+a", "aa", f);
        JurOracle.assertSameFind("a*+a", "b", f);
        JurOracle.assertSameFind("a?+a", "a", f);
        JurOracle.assertSameFind("a{1,2}+a", "aa", f);
        JurOracle.assertSameFind("a{2,3}+a", "aaa", f);
        // The generative fork-grammar battery (docs/atomic-groups.md, the
        // 2026-12-06 short-burst pass) — three compositional defects the
        // single-construct cells above cannot see:
        // (1) the possessive flag rides Resolve's Repeat rebuild (class and
        //     group bodies resolve; literal bodies never do, which is why
        //     only these shapes were silently plain):
        JurOracle.assertSameFind("[ab]++a", "aa", f);
        JurOracle.assertSameFind("[b]++a", "ab", f);
        JurOracle.assertSameFind("(?:[ab])++a", "aa", f);
        JurOracle.assertSameFind("[ab]*+a", "aa", f);
        JurOracle.assertSameFind("[ab]{1,2}+a", "aa", f);
        JurOracle.assertSameFind("[ab]{0,2}+b", "b", f);
        JurOracle.assertSameFind("\\d++\\d", "11", f);
        // (2) the fork bits ride the register rebuild in TdfaFinalVariants —
        //     a capture anywhere in the pattern makes the compile tagged,
        //     and the rebuilt configs must keep forkArr or the rule runs on
        //     zeroed bits (tagless patterns return before that code):
        JurOracle.assertSameFind("((?>ab|a))b", "abab", f);
        JurOracle.assertSameFind("((?>ab|a))c", "ac", f);
        // (3) the loop give-back fires on iteration COMPLETION (the ITERATE
        //     crossing), not on a body member stepping — iteration 2's
        //     atomic steps 'b' but fails mid-way, and java's match rides
        //     the exit; and STAR_PLAIN's shared-hub entry must not fire
        //     (the ENTER suppression):
        JurOracle.assertSameFind("(?:(?>[ab])a)++b", "aab", f);
        JurOracle.assertSameFind("a*b*+a", "aa", f);
        JurOracle.assertSameFind("a*b*+a", "ab", f);
        // Pass-through: no give-back required, the possessive form agrees.
        JurOracle.assertSameFind("a*+b", "aaab", f);
        JurOracle.assertSameFind("a?+b", "b", f);
        JurOracle.assertSameFind("a{1,2}+b", "aab", f);
        JurOracle.assertSameFind("[ab]++c", "abc", f);
        // The per-iteration alternation commit + the loop that never re-tries.
        JurOracle.assertSameFind("(a|ab)++c", "abc", f);
        JurOracle.assertSameFind("(a|ab)+c", "abc", f); // the greedy twin still translates
        JurOracle.assertSameFind("(?:a|b)*+b", "ab", f);
        JurOracle.assertSameFind("(?:a|b)*b", "ab", f);
        // Tags are greedy-coincident: the first-preference path reports.
        Matcher jt = jur("(a++)b", "aab", 0);
        PatternMatcher ot = io.github.jemmix.tdfa.Pattern.compile("(a++)b", 0, f).matcher("aab");
        assertThat(ot.find()).isEqualTo(jt.find()).isTrue();
        assertThat(ot.group(1)).isEqualTo(jt.group(1)).isEqualTo("aa");
        Matcher jt2 = jur("(a|b)++", "ab", 0);
        PatternMatcher ot2 = io.github.jemmix.tdfa.Pattern.compile("(a|b)++", 0, f).matcher("ab");
        assertThat(ot2.find()).isEqualTo(jt2.find()).isTrue();
        assertThat(ot2.group()).isEqualTo(jt2.group()).isEqualTo("ab");
        assertThat(ot2.group(1)).isEqualTo(jt2.group(1)).isEqualTo("b"); // the LAST iteration
        // Nested-repetition rejects keep java's shape.
        JurOracle.assertSameCompileReject("a++?", f);
        JurOracle.assertSameCompileReject("a+++", f);
        JurOracle.assertSameCompileReject("a*++", f);
    }

    /** The RE2 lineage has no possessive quantifiers: the re2j facade
     *  keeps rejecting every spelling like its oracle. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void re2jFacadeRejectsPossessiveQuantifiers(RegexEngineFactory factory) {
        assertSameCompileReject("a++", factory);
        assertSameCompileReject("a*+", factory);
        assertSameCompileReject("a?+", factory);
        assertSameCompileReject("a{2,3}+", factory);
        assertSameCompileReject("(a|ab)++c", factory);
    }

    /** The {@code \b{g}} grapheme-cluster boundary against the live JDK
     *  oracle, both engine tiers — java's OPERATIONAL semantics mirrored
     *  through the identical find protocol: the boundary scans clusters
     *  forward from the previous match's end, the region start (and end)
     *  always hold, a surrogate straddle never does, and the position
     *  {@code last} itself reads FALSE (java's own quirk — visible as the
     *  skipped position in the iteration displays). Cells span the rule
     *  families: marks, RI pairs (odd trailing), ZWJ chains, Hangul,
     *  GB9c conjuncts, Prepend, controls. Two protocols: {@code \b{g}.}
     *  and the bare {@code \b{g}} — the bare one shows the interior
     *  positions themselves, where a conjunct that runs on past its first
     *  consonant (क्या) exposes a scanner whose GB9c never joins; the
     *  consuming form agrees with the JDK on a bare
     *  consonant-linker-consonant, whose spurious boundary lands on the
     *  real one. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void graphemeBoundaryMirrorsTheJdk(RegexEngineFactory f) {
        String[] cells = {"cafe\u0301", "abc", "\uD83C\uDDFA\uD83C\uDDF8x",
            "\uD83C\uDDFA\uD83C\uDDF8\uD83C\uDDEB\uD83C\uDDF7\uD83C\uD83C\uDDFA",
            "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67x", "\r\nx", "\u1100\u1161\u11A8x",
            "\uD83D\uDC4D\uD83C\uDFFDx", "\u0C15\u0C4D\u0C15x", "\u0600ax", "e\u0301\u0308", "\u0301x",
            // GB9c conjuncts: on past the first consonant (क्या, विद्यालय, हिन्दी),
            // chained, with an InCB extend inside the bracket, a leading
            // linker (no consonant before it: two clusters), and the two
            // gcb=Extend marks that end the bracket — ZWNJ ends it, ZWJ
            // (InCB extend) keeps it
            "\u0915\u094D\u092F\u093Ex", "\u0935\u093F\u0926\u094D\u092F\u093E\u0932\u092Fx",
            "\u0939\u093F\u0928\u094D\u0926\u0940x", "\u0915\u094D\u0915\u094D\u0915x", "\u0915\u093C\u094D\u0915x",
            "\u094D\u0915x", "a\u094D\u0915x", "\u0915\u094D\u200C\u0915x", "\u0915\u094D\u200D\u0915x",
            // a control breaks on both sides (GB4/GB5): the mark after NUL
            // and after TAB never joins them
            "\u0000\u0301x", "a\t\u093C\u0915x",
            // a lone surrogate and an unassigned code point are Control to
            // the JDK: each breaks on both sides (triage F2)
            "a\uDC68\uD83C\uDFFBb", "\uD800a", "\u1C80\u0301x"};
        for (String in : cells) {
            assertThat(matchStarts(ours("\\b{g}.", in, f, 0))).as("\\b{g}. boundary positions on \"%s\"", in)
                .isEqualTo(matchStarts(jur("\\b{g}.", in, 0)));
            assertThat(matchStarts(ours("\\b{g}", in, f, 0))).as("\\b{g} boundary positions on \"%s\"", in)
                .isEqualTo(matchStarts(jur("\\b{g}", in, 0)));
        }
        // mid-pattern shapes
        JurOracle.assertSameFind("x\\b{g}y", "xy", f);
        JurOracle.assertSameFind("a\\b{g}", "cafe\u0301", f);
        JurOracle.assertSameFind("\\b{g}a\\b{g}a", "aa", f);
        // The QUANTIFIED shape is a JDK bug, pinned both ways
        // (JDK-8396961): \b{g} takes its scan origin from matcher.last,
        // the quantifier nodes' position scratch, so under a quantifier
        // java's boundary anchors at the ITERATION position ((?:\b{g}a)+
        // on "aa" gives [0,1) where the unrolled \b{g}a\b{g}a gives
        // [0,2) — probed both). We serve the stable origin — the end of
        // the previous match — which the vendored oracle's patch 0002
        // gives the JDK too (docs/jdk-grapheme-bugs.md); the stock JDK
        // keeps the bug.
        Matcher jl = jur("(?:\\b{g}a)+", "aa", 0);
        assertThat(jl.find()).as("stock JDK: the boundary anchors at the iteration position").isTrue();
        assertThat(jl.group()).isEqualTo("a");
        PatternMatcher loop = io.github.jemmix.tdfa.Pattern.compile("(?:\\b{g}a)+", 0, f).matcher("aa");
        assertThat(loop.find()).isTrue();
        assertThat(loop.group()).isEqualTo("aa");
        // in a class the clause is illegal in java too — both reject
        JurOracle.assertSameCompileReject("[\\b{g}]", f);
        // The end flags (triage F11): java's GraphemeBound sets BOTH
        // hitEnd and requireEnd whenever it is evaluated at or after its
        // end index — with or without a region — and nothing at its start
        // index (an empty input or region). The boundary never set them.
        String[][] flagCells = {{"\\b{g}", "abc"}, {"\\b{g}", "e\u0301"}, {"\\b{g}", ""}, {"\\b{g}a", "a"},
            {"a\\b{g}", "a"}, {"\\b{g}x", "ax"}, {"x\\b{g}", "xa"}, {"\\X\\b{g}", "e\u0301"},
            {"\\b{g}", "\uD83C\uDDFA\uD83C\uDDF8"}, {"\\b{g}\\b{g}", "ab"}};
        for (String[] c : flagCells) {
            int len = c[1].length();
            for (int[] reg : new int[][]{{-1, -1}, {0, len}, {Math.min(1, len), len}}) {
                Matcher jm = jur(c[0], c[1], 0);
                PatternMatcher om = ours(c[0], c[1], f, 0);
                if (reg[0] >= 0) {
                    jm.region(reg[0], reg[1]);
                    om.region(reg[0], reg[1]);
                }
                String where = String.format("%s on %s%s", c[0], vis(c[1]),
                    reg[0] < 0 ? "" : " region(" + reg[0] + "," + reg[1] + ")");
                assertThat(spans(om)).as("spans: " + where).isEqualTo(spans(jm));
                assertThat(om.hitEnd()).as("hitEnd: " + where).isEqualTo(jm.hitEnd());
                assertThat(om.requireEnd()).as("requireEnd: " + where).isEqualTo(jm.requireEnd());
            }
        }
        // matches() on an empty region: the position is the node's start
        // index, so java sets nothing there either
        Matcher je = jur("\\b{g}", "x", 0);
        PatternMatcher oe = ours("\\b{g}", "x", f, 0);
        je.region(1, 1);
        oe.region(1, 1);
        assertThat(oe.matches()).isEqualTo(je.matches());
        assertThat(oe.hitEnd()).as("hitEnd: matches() on an empty region").isEqualTo(je.hitEnd());
        assertThat(oe.requireEnd()).as("requireEnd: matches() on an empty region").isEqualTo(je.requireEnd());
        // the property clauses still reject loudly (the narrowed gate)
        JurOracle.assertSameCompileReject("\\b{gc=Lu}", f);
        JurOracle.assertSameCompileReject("\\b{sc=Latin}", f);
    }

    /** {@code CANON_EQ} — the pattern-side canonical-equivalence rewrite
     *  against the live JDK oracle, both engine tiers (live-JDK probed
     *  before design): every literal codepoint and class member expands to
     *  an alternation of its NFC and NFD spellings — a decomposed pattern
     *  matches the composed input and vice versa, the base alone matches
     *  neither, and order is significant. Negated classes, written ranges
     *  and the fold-literal interaction stay verbatim (the landed
     *  surface, docs/jur-api-parity.md). */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void canonEqMirrorsTheJdk(RegexEngineFactory f) {
        BiPredicate<String, String> jdk =
            (p, in) -> java.util.regex.Pattern.compile(p, java.util.regex.Pattern.CANON_EQ).matcher(in).find();
        BiPredicate<String, String> ours = (p, in) -> io.github.jemmix.tdfa.Pattern
            .compile(p, io.github.jemmix.tdfa.Pattern.CANON_EQ, f).matcher(in).find();
        String[][] cells = {{"e\u0301", "é"}, {"é", "e\u0301"}, {"[e\u0301]", "é"}, {"[é]", "e\u0301"}, {"e", "é"},
            {"\u0301e", "é"}, {"e\u0301x", "éx"}, {"e\u0301", "e\u0301"}, {"é", "é"}, {"a\u0308", "ä"},
            {"\u0308a", "ä"}, {"q\u0301", "qué"}};
        for (String[] c : cells) {
            assertThat(ours.test(c[0], c[1])).as("CANON_EQ \"%s\" on \"%s\"", c[0], c[1])
                .isEqualTo(jdk.test(c[0], c[1]));
        }
        // The flag OFF keeps the literal reading.
        io.github.jemmix.tdfa.Pattern noFlag = io.github.jemmix.tdfa.Pattern.compile("e\u0301", 0, f);
        assertThat(noFlag.matcher("é").find()).isFalse();
        assertThat(noFlag.matcher("e\u0301").find()).isTrue();
    }

    /** Atomic groups against the live JDK oracle, both engine tiers
     *  (docs/atomic-groups.md — the decision record's cells): the lock
     *  commits the body's standalone first-preference submatch — the
     *  alternation commit, the loop commit, mid-pattern commits, captures
     *  through the lock, empty-capable and bounded bodies, and nested
     *  forks. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void atomicGroupsMirrorTheJdk(RegexEngineFactory f) {
        // The alternation commit and its greedy twin
        JurOracle.assertSameFind("(?>a|ab)c", "abc", f);
        JurOracle.assertSameFind("(a|ab)c", "abc", f);
        // The loop commit: the maximal run never gives back
        JurOracle.assertSameFind("(?>a+)a", "aa", f);
        JurOracle.assertSameFind("(?>a+)b", "aab", f);
        JurOracle.assertSameFind("(?>a{1,2})a", "aa", f);
        JurOracle.assertSameFind("(?>a{1,2})b", "aab", f);
        // Mid-pattern commit
        JurOracle.assertSameFind("a(?>b|bc)d", "abcd", f);
        JurOracle.assertSameFind("(?>a(?>b|bc)c|d)", "abcd", f);
        JurOracle.assertSameFind("(?>a(?>b|bc)c|d)x", "abcd", f);
        // Zero-width-capable body
        JurOracle.assertSameFind("(?>a*)b", "ab", f);
        JurOracle.assertSameFind("(?>a?)b", "b", f);
        JurOracle.assertSameFind("(?>a?)b", "ab", f);
        // Captures through the lock report normally
        Matcher jt = jur("(?>(a+))b", "aab", 0);
        PatternMatcher ot = io.github.jemmix.tdfa.Pattern.compile("(?>(a+))b", 0, f).matcher("aab");
        assertThat(ot.find()).isEqualTo(jt.find()).isTrue();
        assertThat(ot.group(1)).isEqualTo(jt.group(1)).isEqualTo("aa");
    }

    /**
     * Two invocations of one atomic group sharing a position (found on the
     * 2026-12-24 overnight jur soak's trail). A greedy optional prefix puts
     * two threads at the group's entry at once — the greedy thread enters
     * {@code (?>a|..)} at 1 after taking the {@code a}, the skip thread
     * entered at 0 — and the fork's commit rules, reading only the fork's
     * bits, cannot tell which invocation a config belongs to. The
     * determinizer's fresh-entry rule (landed first, #249) kept the one
     * shape whose tail is a single character exact; the same bodies with a
     * longer tail lose the skip thread's exit continuation to the greedy
     * thread's consumed step ({@code a?(?>a|..)bx} on {@code "abx"},
     * {@code a?(?>\w\w)x} on {@code "abx"}: java matches, both tiers
     * found nothing). A multi-step atomic body after a construct of
     * variable length is REFUSED now, the whole family; these cells pin
     * the refusal. The controls pin what stays exact and compiling.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void anAtomicGroupAfterAVariableLengthPrefixIsRefused(RegexEngineFactory f) {
        for (String p : new String[]{"a?(?>a|..)b", "a?(?>..|a)b", "a?(?>a|..)bx", "a?(?>\\w\\w)x", ".?(?>..)xy",
            "(?:a|)?(?>..)xy", ".{0,2}(?>..)xy", "a??(?>..|a)b", "xa?(?>..|a)b", "[ab]?(?>a|..)b", "(?:a|)?(?>a|..)b",
            "a{0,1}(?>a|..)b", "(a)?(?>a|..)b"}) {
            cutRefuse(p, f);
        }
        // The controls: a fixed-length prefix, a single-step body, and
        // the possessive loops keep exact answers.
        JurOracle.assertSameFind("b(?>..)xy", "babxy", f);
        JurOracle.assertSameFind("(?>..)xy", "abxy", f);
        JurOracle.assertSameFind("(?>a|..)b", "abb", f);
        JurOracle.assertSameFind("a?(?>a|b)x", "abx", f);
        JurOracle.assertSameFind(".?a++bcd", "aabcd", f);
        JurOracle.assertSameFind(".?a*+bcd", "abcd", f);
        JurOracle.assertSameFind("a?b*+c", "abbc", f);
        JurOracle.assertSameFind("(?>a+)a", "aa", f);
        JurOracle.assertSameFind("a?+a", "a", f);
        JurOracle.assertSameFind("a*+a", "aa", f);
    }

    /**
     * The atomic and possessive shapes the flat DFA cannot answer, refused
     * (the non-{@code \X} face of the kernel-merge wall; measured on the
     * 2026-12-24 trail, all pre-existing):
     *
     * <ul>
     * <li>an empty-capable body followed by a position-local assertion —
     * {@code a?+\b} on {@code "ab"} reported {@code [0,0) [2,2)} where
     * java reports {@code [2,2)}: the skip exit's accept is recorded at
     * the position where the body is still trying;</li>
     * <li>an empty-capable all-zero-width atomic body —
     * {@code (?>(\b){0,2})x} on {@code "ax"} found nothing where java
     * matches {@code [1,2)};</li>
     * <li>an atomic alternative that dies at an assertion after stepping,
     * or that can outstep a later alternative's completed exit —
     * {@code (?>a\b|\w)x} on {@code "ax"} and {@code (?>..\w|\w)x} on
     * {@code "abx"} found nothing where java matches.</li>
     * </ul>
     *
     * The second block pins what stays exact and compiling: the end
     * anchors and {@code \b{g}} after an empty-capable body, zero-width
     * bodies that must match, alternatives whose first units are disjoint
     * or whose widths differ by one, and the possessive loops.
     */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void atomicAndPossessiveShapesTheFlatDfaCannotAnswerAreRefused(RegexEngineFactory f) {
        for (String p : new String[]{"a?+\\b", "a*+\\b", "a{0,2}+\\b", "a?+\\B", "a?+\\A", "(?m)a?+^", "(?>a|)\\b",
            "(?>a*)\\b", "(?>a?)\\B", "a?+(?:\\b|x)", "(?>(\\b){0,2})x", "(?>(\\b)*)x", "(?>(\\b)?)x", "(?>(?:\\b)*)x",
            "(?>(\\b){1,2})x", "(?>\\b|x)x", "(?>\\b|)x", "(?>..\\w|\\w)x", "(?>a\\b|\\w)x", "(?>a$|.)x",
            "(?>a..|\\w)x", "(?>ab.\\w|ab)x"}) {
            cutRefuse(p, f);
        }
        JurOracle.assertSameFind("a?+$", "ab", f);
        JurOracle.assertSameFind("a?+\\z", "a", f);
        JurOracle.assertSameFind("a?+\\Z", "a\r\n", f);
        JurOracle.assertSameFind("(?>a|)\\Z", "a\r\n", f);
        JurOracle.assertSameFind("a?+x?", "ab", f);
        JurOracle.assertSameFind("(?>\\b)x", "ax", f);
        JurOracle.assertSameFind("(?>\\b+)x", "ax", f);
        JurOracle.assertSameFind("(?>^)x", "x", f);
        JurOracle.assertSameFind("(?>\\b\\B)x", "ax", f);
        JurOracle.assertSameFind("(?>|\\b)x", "ax", f);
        JurOracle.assertSameFind("(?>ab|a)c", "ac", f);
        JurOracle.assertSameFind("(?>ab|a)c", "abc", f);
        JurOracle.assertSameFind("(?>a|ab)c", "abc", f);
        JurOracle.assertSameFind("(?>ab|a.)x", "abc", f);
        JurOracle.assertSameFind("(?>a(?>b|bc)c|d)x", "abcd", f);
        JurOracle.assertSameFind("(?>a|..)b", "abb", f);
        JurOracle.assertSameFind("a(?>b|bc)d", "abcd", f);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void re2jFacadeRejectsAtomicGroups(RegexEngineFactory factory) {
        assertSameCompileReject("(?>a)", factory);
        assertSameCompileReject("a(?>b|bc)d", factory);
    }

    /** Scoped inline {@code (?d)} — the parallel unix bit families
     *  (docs/scoped-unix-lines.md) against the live JDK oracle, both
     *  engine tiers: the terminator set narrows to {@code \n} inside the
     *  scope for {@code ^}/{@code $} under {@code (?m)}, the plain-{@code $}
     *  final-terminator rule, and the dot; dotall wins for the dot;
     *  scopes end at their group; the compile-global UNIX_LINES flag
     *  composes; {@code \b} is unaffected. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void scopedUnixLinesMirrorTheJdk(RegexEngineFactory f) {
        String s = "a\r\nb\rc\n";
        JurOracle.assertSameFind("(?m)^b", s, f);
        JurOracle.assertSameFind("(?dm)^b", s, f);
        JurOracle.assertSameFind("(?dm)^c", s, f);
        JurOracle.assertSameFind("(?m)^c", s, f);
        JurOracle.assertSameFind("(?m)b$", s, f);
        JurOracle.assertSameFind("(?dm)b$", s, f);
        JurOracle.assertSameFind("b$", "b\r", f);
        JurOracle.assertSameFind("(?d)b$", "b\r", f);
        JurOracle.assertSameFind("(?d)b$", "b\r\n", f);
        JurOracle.assertSameFind("(?dm:a.c)", "a\rc", f);
        JurOracle.assertSameFind("(?m:a.c)", "a\rc", f);
        JurOracle.assertSameFind("a.c", "a\rc", f);
        JurOracle.assertSameFind("(?ds:a.c)", "a\rc", f);
        JurOracle.assertSameFind("(?d)^b", "a\nb", f);
        JurOracle.assertSameFind("(?dm:^b)(?m:^c)", s, f);
        JurOracle.assertSameFind("((?dm:^b))", s, f);
        JurOracle.assertSameFind("(?dm:^b)x", s, f);
        JurOracle.assertSameFind("(?dm:a$)", "a\r", f);
        // \b is terminator-blind
        JurOracle.assertSameFind("(?d)\\ba\\b", "a b", f);
        // the class reading is unaffected (the flag group only)
        JurOracle.assertSameFind("(?d)[d]", "d", f);
    }

    /** The flag + scoped interplay: the compile-global UNIX_LINES flag
     *  with an inline scoped off ({@code (?-d)}) restores the JDK set —
     *  probed both ways against the oracle. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.JurOracle#engineFactories")
    void unixLinesFlagAndScopedOffCompose(RegexEngineFactory f) {
        String s = "a\r\nb\rc\n";
        // flag on, plain (?m): unix set
        Matcher jf = java.util.regex.Pattern.compile("(?m)^b", java.util.regex.Pattern.UNIX_LINES).matcher(s);
        PatternMatcher of =
            io.github.jemmix.tdfa.Pattern.compile("(?m)^b", io.github.jemmix.tdfa.Pattern.UNIX_LINES, f).matcher(s);
        assertThat(of.find()).as("UNIX_LINES (?m)^b").isEqualTo(jf.find()).isTrue();
        // flag on, scoped off: the JDK set — ^ after \r fires
        Matcher jo = java.util.regex.Pattern.compile("(?m)(?-d:^c)", java.util.regex.Pattern.UNIX_LINES).matcher(s);
        PatternMatcher oo = io.github.jemmix.tdfa.Pattern
            .compile("(?m)(?-d:^c)", io.github.jemmix.tdfa.Pattern.UNIX_LINES, f).matcher(s);
        assertThat(oo.find()).as("UNIX_LINES + (?-d:^c)").isEqualTo(jo.find()).isTrue();
    }

    /** The RE2 lineage has no {@code d} letter: the re2j facade keeps
     *  rejecting the scoped spellings like its oracle. */
    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void re2jFacadeRejectsTheDLetter(RegexEngineFactory factory) {
        assertSameCompileReject("(?dm:^b)", factory);
        assertSameCompileReject("(?d)b$", factory);
        assertSameCompileReject("(?d:a.c)", factory);
        assertSameCompileReject("(?-d:^b)", factory);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void toMatchResultIsAnImmutableSnapshot(RegexEngineFactory f) {
        PatternMatcher m = io.github.jemmix.tdfa.Pattern.compile("(a)(b)").matcher("xab");
        assertThat(m.find()).isTrue();
        MatchSnapshot snap = m.toMatchResult();
        assertThat(snap.start()).isEqualTo(1);
        assertThat(snap.group(2)).isEqualTo("b");
        // the JDK interface's named-group defaults ride the engine map
        assertThat(m.find()).isFalse(); // the matcher moves on; the snapshot does not
        assertThat(snap.group(2)).isEqualTo("b");
        assertThat(snap.groupCount()).isEqualTo(2);
        // a failed find's snapshot is the JDK's empty shape, not a throw
        MatchSnapshot empty = m.toMatchResult();
        assertThat(empty.start()).isEqualTo(-1);
        assertThat(empty.group()).isNull();
        assertThat(empty.hasMatch()).isFalse();
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void functionReplacementsMirrorTheJdk(RegexEngineFactory f) {
        io.github.jemmix.tdfa.Pattern p = io.github.jemmix.tdfa.Pattern.compile("(a)(b)", 0, f);
        assertThat(p.matcher("abab").replaceAll(r -> "<" + r.group(2) + ">")).isEqualTo("<b><b>");
        assertThat(p.matcher("abab").replaceFirst(r -> "[" + r.group(1) + "]")).isEqualTo("[a]ab");
        assertThatThrownBy(() -> io.github.jemmix.tdfa.Pattern.compile("a", 0, f).matcher("aa").replaceAll(x -> null))
            .isInstanceOf(NullPointerException.class);
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void resultsStreamsTheMatches(RegexEngineFactory f) {
        List<String> all = io.github.jemmix.tdfa.Pattern.compile("\\d+", 0, f).matcher("a1b22c333").results()
            .map(MatchResult::group).collect(Collectors.toList());
        assertThat(all).containsExactly("1", "22", "333");
    }

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void splitWithDelimitersAndTheStreamSpellingsMirrorTheJdk(RegexEngineFactory f) {
        io.github.jemmix.tdfa.Pattern p = io.github.jemmix.tdfa.Pattern.compile(":", 0, f);
        assertThat(p.splitWithDelimiters("a:b:c", 0)).containsExactly("a", ":", "b", ":", "c");
        assertThat(p.splitWithDelimiters("a:b:c", 2)).containsExactly("a", ":", "b:c");
        assertThat(p.splitWithDelimiters(":a:", 0)).containsExactly("", ":", "a", ":");
        assertThat(p.splitWithDelimiters("", 0)).isEmpty();
        assertThat(p.splitWithDelimiters("abc", 0)).containsExactly("abc");
        io.github.jemmix.tdfa.Pattern pc = io.github.jemmix.tdfa.Pattern.compile(",", 0, f);
        assertThat(pc.splitWithDelimiters("a,b,,", 0))
            .containsExactly(java.util.regex.Pattern.compile(",").splitWithDelimiters("a,b,,", 0));
        assertThat(p.asMatchPredicate().test(":")).isTrue();
        assertThat(p.asMatchPredicate().test("::")).isFalse();
        assertThat(p.asPredicate().test("a:b")).isTrue();
        // splitAsStream's empty-input cell (live-oracle pinned: one "",
        // where split("") is the empty array).
        assertThat(p.splitAsStream("")).containsExactly("");
        assertThat(p.splitAsStream("a:b")).containsExactly("a", "b");
    }

    private static String vis(String s) {
        return s.replace("\n", "\\n").replace("\r", "\\r").replace("\u000B", "\\v");
    }
}
