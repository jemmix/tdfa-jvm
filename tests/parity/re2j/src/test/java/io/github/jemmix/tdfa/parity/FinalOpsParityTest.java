package io.github.jemmix.tdfa.parity;

import com.google.re2j.Re2jUnicodeProvider;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.engine.Matcher;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Final-ops correctness: eager φ at accept-record time, no ops from
 * mask-failing transitions, and the position-aware final-ops table
 * (per-(state, posFlags) accept-config winner). Tripwires for the classic
 * failure families: "skipped group reports empty instead of null",
 * start&gt;end group-span crashes, and {@code .+\b.} undershoot before a
 * supplementary pair. Correctness here rests on construction (BT22
 * match-declaration semantics; the register file is a function of the
 * accepted path only) — these tests are the tripwire, not the fix.
 *
 * <p>The comparison protocol includes per-group NULL-ness — re2j reports a
 * non-participating group as {@code null}, an empty-span group as {@code ""}.
 */
class FinalOpsParityTest {
    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
    *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
    *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {
        // ---- the skipped-group family: zero-width content under a quantifier ----
        // Before the fix: g1 = "" instead of null (dead-transition tag leak).
        {"skippedOptionalBoundaryGroupIsNull#1", "((?s:\\b))?", "\udc00\ud800\r", "groups", "-"},
        {"skippedOptionalBoundaryGroupIsNull#2", "(\\b)?", " ", "groups", "jurGroups"},
        {"skippedOptionalBoundaryGroupIsNull#3", "(\\b)?", "x", "groups", "jurGroups"}, // boundary holds: group participates
        {"zeroIterationStarGroupIsNull#1", "(\\z)*", "b", "groups", "jurGroups"},
        {"zeroIterationStarGroupIsNull#2", "(a\\z)*", "b", "groups", "jurGroups"},
        {"zeroIterationStarGroupIsNull#3", "(b\\z)*", "b", "groups", "jurGroups"}, // one real iteration
        // Fuzz crash family: partial tag writes inverted group spans
        // (StringIndexOutOfBoundsException start > end).
        {"emptyIterationUnderBoundedRepeat#1", "(\\W?){3,}", "€一x", "groups", "jurGroups"},
        {"emptyIterationUnderBoundedRepeat#2", "(.?){3,}a", "zza", "groups", "jurGroups"},
        {"emptyIterationUnderBoundedRepeat#3", "(.{0,5}){3,}", "-~x", "groups", "jurGroups"},
        {"emptyIterationUnderBoundedRepeat#4", "(\\w(\\b)?)+", "ab cd", "groups", "jurGroups"},
        {"anchorsUnderQuantifiers#1", "($)?", "x", "groups", "jurGroups"},
        {"anchorsUnderQuantifiers#2", "(\\A)?.+", "ab", "groups", "jurGroups"},
        {"anchorsUnderQuantifiers#3", "(\\A)?", "ab", "groups", "jurGroups"},
        {"anchorsUnderQuantifiers#4", "(\\z)?", "ab", "groups", "jurGroups"},
        {"anchorsUnderQuantifiers#5", "(\\b)*", " ", "groups", "jurGroups"},
        {"anchorsUnderQuantifiers#6", "(\\b){0,1}", " ", "groups", "jurGroups"},
        {"anchorsUnderQuantifiers#7", "(\\A)??.+", "ab", "groups", "jurGroups"},
        // ---- stop-or-extend: greedy/lazy exits through assertions ----
        // greedy class-continue must outrank a \b\W exit at a live boundary,
        // then extend through the boundary (was: stopped at the first accept)
        {"stopOrExtendThroughAssertions#1", "[^0\ud801\udc21\u3042]+\\b\\W",
            "\ud807\udc07\ud807\udc07Z\udc21z\ud800\udc00", "groups", "-"},
        {"stopOrExtendThroughAssertions#2", "[^0x]+\\b\\W", "abz c", "groups", "jurGroups"},
        // lazy +? exit through \s*\B: stop where the higher-priority greedy
        // \s-consume dies (pike-cut + dead marker; was: extended one char too far)
        {"stopOrExtendThroughAssertions#3", "\\D+?\\s*\\B", "a\u00df#", "groups", "jurGroups"},
        // lazy inner {3,5}? with \B iteration gates
        {"stopOrExtendThroughAssertions#4", "(?:..{3,5}?\\B)+\\S", "ab\u00df#", "groups", "jurGroups"},
        // .+ \b . before supplementary pairs (two candidate boundaries)
        {"stopOrExtendThroughAssertions#5", ".+\\b.", "\u03a99\ud800\udfff", "groups", "-"},
        {"stopOrExtendThroughAssertions#6", ".+\\b.", "9\ud800\udfff", "groups", "-"},
        {"stopOrExtendThroughAssertions#7", ".+\\b\\D.", "\u03a99\ud800\udc00x", "groups", "-"},
        // ---- empty-iteration cut (nullable loop bodies) ----
        // nullable body + assertions: the empty iteration wins [0,0) and the
        // loop exits — later non-empty iterations must NOT outrank it
        {"emptyIterationCut#1", "(?:.*?9{0,}\\b){1,}", "99x", "groups", "jurGroups"},
        {"emptyIterationCut#2", "(?:.*?9*\\b){1,}", "99x", "groups", "jurGroups"},
        // multi-branch nullable body: BOTH branch-mask variants of the loop
        // junction survive the subsumption cut, the empty re-entry does not
        {"emptyIterationCut#3", "(?:^|$)+$", "a", "groups", "jurGroups"},
        {"emptyIterationCut#4", "(?:(?:^)|(?:$))+$", "ab", "groups", "jurGroups"},
        {"emptyIterationCut#5", "(?:\\b)+$", "a b", "groups", "jurGroups"},
        {"emptyIterationCut#6", "(?:a{0,}){1,}b", "ab", "groups", "jurGroups"},
        // ---- empty-iteration capture reporting under post-loop anchors ----
        // re2j reports the empty iteration's capture writes to the loop-exit
        // accept (g1=''); JDK reports null here — documented divergence, we side
        // with re2j. Needs word flags even though no mask/range/stop cell carries
        // them: the byMask accept WINNER flips between the one-iteration and
        // zero-iteration accepts on NWB at ABS_END — i.e. the word-flag trim must
        // compare word variants across the NON-word bit combinations (incl. ABS
        // bits), which is exactly what regressed here before.
        {"emptyIterationCapturesUnderAnchors#1", "(\\B)*\\z", "!", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#2", "(\\B)*\\z", "a!", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#3", "(\\b)*\\z", "a", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#4", "(\\B)*$", "!", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#5", "((\\B))*\\z", "!", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#6", "()(\\B)*\\z", "!", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#7", "(\\B)*(?:\\z|!)", "!", "groups", "jurGroups"},
        // lazy exit-first: no empty iteration explored before the accept
        {"emptyIterationCapturesUnderAnchors#8", "(\\B)*?\\z", "!", "groups", "jurGroups"}, // lazy exit-first
        // mandatory first iteration flows its writes through the normal path
        {"emptyIterationCapturesUnderAnchors#9", "(\\B)(\\B)*\\z", "!", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#10", "(\\B|)*\\z", "!", "groups", "jurGroups"},
        // sibling symbol paths see no cross-branch writes
        {"emptyIterationCapturesUnderAnchors#11", "(?:(\\B)x|y)\\z", "y", "groups", "jurGroups"},
        {"emptyIterationCapturesUnderAnchors#12", "(?:(\\B)x|y)\\z", "yx", "groups", "jurGroups"},
        // ---- full Unicode simple folding under plain (?i) (re2j semantics) ----
        // literals: s ↔ S ↔ ſ (U+017F), k ↔ K (U+212A KELVIN SIGN)
        {"fullSimpleFoldingUnderPlainI#1", "(?i)s", "\u017f", "groups", "jurGroups"},
        {"fullSimpleFoldingUnderPlainI#2", "(?i:S)", "a\u017fb", "groups", "jurGroups"},
        {"fullSimpleFoldingUnderPlainI#3", "(?i:ſ)", "s", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#4", "(?i)k", "\u212a", "groups", "jurGroups"},
        // explicit classes, incl. negated (fold joins before negation)
        {"fullSimpleFoldingUnderPlainI#5", "(?i)[s]", "\u017f", "groups", "jurGroups"},
        {"fullSimpleFoldingUnderPlainI#6", "(?i)[a-z]", "\u017f", "groups", "jurGroups"},
        {"fullSimpleFoldingUnderPlainI#7", "(?i)[a-z]", "\u212a", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#8", "(?i)[^s]", "\u017f", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#9", "(?i)[^S]", "\u017f", "groups", "-"},
        // word shorthands fold; \W complements the folded set; \b stays unfolded
        {"fullSimpleFoldingUnderPlainI#10", "(?i)\\w+", "a\u017fb", "groups", "jurGroups"},
        {"fullSimpleFoldingUnderPlainI#11", "(?i)\\w", "\u212a", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#12", "(?i)\\W", "\u017f", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#13", "(?i:\\W+)", "a\u017fb", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#14", "(?i)[\\W]", "\u017f", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#15", "(?i)[^\\w]", "\u017f", "groups", "-"},
        {"fullSimpleFoldingUnderPlainI#16", "(?i)s\\b", "a\u017f", "groups", "-"},
        // digits/spaces have no fold orbits — (?i) is a no-op there
        {"fullSimpleFoldingUnderPlainI#17", "(?i)\\d", "9", "groups", "jurGroups"},
        {"fullSimpleFoldingUnderPlainI#18", "(?i)\\s", " ", "groups", "jurGroups"},
        // supplementary letters fold too (Deseret)
        {"fullSimpleFoldingUnderPlainI#19", "(?i)\ud801\udc21", "\ud801\udc01", "groups", "-"},
        // ---- group-scoped (?m:...) anchor flavors ----
        {"groupScopedMultilineAnchors#1", "(?m:\\S.$)", "ab\ncd", "groups", "jurGroups"},
        {"groupScopedMultilineAnchors#2", "\\S(?m:$)", "ab\ncd", "groups", "jurGroups"},
        {"groupScopedMultilineAnchors#3", "(?m:$)", "ab\ncd", "groups", "jurGroups"},
        {"groupScopedMultilineAnchors#4", "\\D(?m:\\S.$)", "ab\ncd", "groups", "jurGroups"},
        {"groupScopedMultilineAnchors#5", "(?m:^\\w)", "ab\ncd", "groups", "jurGroups"},
        // bare ^/$ stay absolute without (?m) — incl. inside a (?m:...) sibling
        {"groupScopedMultilineAnchors#6", "$x(?m:$)", "x\ny", "groups", "jurGroups"},
        /** Jur twin of the skipped-group, empty-iteration and anchor families
        *  (the family-6 shapes the JDK reports null-group for — the RE2 lane
        *  pins the other way above); the full-simple-fold section is the
        *  bare-CI ASCII-fold twin (both sides no-match on ſ/kelvin cells),
        *  and the group-scoped multiline anchors translate whole. The
        *  lone-surrogate cells stay re2j-lane-pinned (the known scan
        *  residual). */
    };

    /** Every {@link #CELLS} row pinned on the re2j lane, each on both engine factories. */
    static Stream<Arguments> re2jCells() {
        return ParityCells.grid(CELLS, false);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("re2jCells")
    void re2jLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        if ("groups".equals(kind)) {
            assertSameGroups(pattern, input, factory);
            return;
        }
        ParityCells.check(false, kind, pattern, input, factory);
    }

    /** Every {@link #CELLS} row pinned on the jur lane, each on both engine factories. */
    static Stream<Arguments> jurCells() {
        return ParityCells.grid(CELLS, true);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("jurCells")
    void jurLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        if ("jurGroups".equals(kind)) {
            assertSameGroupsJur(pattern, input, factory);
            return;
        }
        ParityCells.check(true, kind, pattern, input, factory);
    }

    /** "true <group> <groupCount> [g1]..." with null groups skipped — re2j side. */
    private static String re2jProtocol(String pattern, String input) {
        var m = com.google.re2j.Pattern.compile(pattern).matcher(input);
        StringBuilder sb = new StringBuilder();
        boolean found = m.find();
        sb.append(found ? "true " + m.group() : "false").append(' ').append(m.groupCount());
        if (found) {
            for (int i = 1; i <= m.groupCount(); i++) {
                String g = m.group(i);
                if (g != null) {
                    sb.append(" <").append(g).append('>');
                }
            }
        }
        return sb.toString();
    }

    /** re2j surface: the re2j contract lane (baked in). */
    private static String tdfaProtocol(String pattern, String input, RegexEngineFactory factory) {
        return protocol(io.github.jemmix.tdfa.re2j.Pattern.compile(pattern, 0, factory, Re2jUnicodeProvider.INSTANCE)
            .matcher(input));
    }

    /** The readout both tdfa compile routes share: {@code find()}, the whole,
     *  the group count and the participating groups' texts. */
    private static String protocol(Matcher m) {
        StringBuilder sb = new StringBuilder();
        boolean found = m.find();
        sb.append(found ? "true " + m.group() : "false").append(' ').append(m.groupCount());
        if (found) {
            for (int i = 1; i <= m.groupCount(); i++) {
                String g = m.group(i);
                if (g != null) {
                    sb.append(" <").append(g).append('>');
                }
            }
        }
        return sb.toString();
    }

    private static void assertSameGroups(String pattern, String input, RegexEngineFactory factory) {
        try {

            assertThat(tdfaProtocol(pattern, input, factory))
                .as("pattern=\"%s\" input-encoded=\"%s\" [%s]", pattern, escape(input), factory)
                .isEqualTo(re2jProtocol(pattern, input));
        } catch (AssertionError e) {
            // failure-time layer attribution (zero cost on the green path)
            throw new AssertionError(e.getMessage() + "\n  "
                + new LayeredComparator(Re2jUnicodeProvider.INSTANCE).compare(pattern, input).attribution(), e);
        }
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    // ---- jur twins: the same protocols vs the live java.util.regex ----

    private static String jurProtocol(String pattern, String input) {
        var m = java.util.regex.Pattern.compile(pattern).matcher(input);
        StringBuilder sb = new StringBuilder();
        boolean found = m.find();
        sb.append(found ? "true " + m.group() : "false").append(' ').append(m.groupCount());
        if (found) {
            for (int i = 1; i <= m.groupCount(); i++) {
                String g = m.group(i);
                if (g != null) {
                    sb.append(" <").append(g).append('>');
                }
            }
        }
        return sb.toString();
    }

    private static String facadeProtocol(String pattern, String input, RegexEngineFactory factory) {
        return protocol(io.github.jemmix.tdfa.Pattern.compile(pattern, 0, factory).matcher(input));
    }

    /** Jur twin assert: default (JUR) lane vs the live java.util.regex oracle, group clauses carried. */
    private static void assertSameGroupsJur(String pattern, String input, RegexEngineFactory factory) {
        assertThat(facadeProtocol(pattern, input, factory))
            .as("jur pattern=\"%s\" input-encoded=\"%s\" [%s]", pattern, escape(input), factory)
            .isEqualTo(jurProtocol(pattern, input));
    }

    // ---- long inputs: the ASM tier's emitted ladder (>64 chars, no
    //      short-input delegation) must agree with the VM tier ----

    @ParameterizedTest
    @MethodSource("io.github.jemmix.tdfa.parity.Re2jOracle#engineFactories")
    void longInputEmittedLadderAgrees(RegexEngineFactory factory) {
        String pad = "lorem ipsum dolor sit amet consectetur adipiscing elit sed do ";
        assertSameGroups("((?s:\\b))?", pad + "\udc00\ud800\r", factory);
        assertSameGroups("(\\W?){3,}", pad + "€一x", factory);
        assertSameGroups("x(\\b)?(\\z)?", pad + "x", factory);
        assertSameGroups("(a(\\b)?)+", pad + "ab cd", factory);
    }

    // NOT yet gated (stop-or-extend priority family, TODO.md "zero-width
    // assertions are second-class automaton citizens"): `.+\b.` undershoot
    // before a supplementary pair — re2j matches the full `Ω9𐏿` where we
    // stop at `Ω9`. Covered by ZeroWidthExhaustiveTest (tdfa.pending-gated)
    // until the alphabet promotion lands.
}
