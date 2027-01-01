package io.github.jemmix.tdfa.determinism;

import io.github.jemmix.tdfa.core.ast.Ast;
import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.determinize.Determinizer;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.dialect.ClassTable;
import io.github.jemmix.tdfa.core.dialect.EscapeAlphabet;
import io.github.jemmix.tdfa.core.dialect.FlagBindings;
import io.github.jemmix.tdfa.core.dialect.Terminators;
import io.github.jemmix.tdfa.core.parser.ParseOptions;
import io.github.jemmix.tdfa.core.parser.ParseResult;
import io.github.jemmix.tdfa.core.parser.Parser;
import io.github.jemmix.tdfa.core.report.CompileObserver;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;
import io.github.jemmix.tdfa.core.unicode.UnicodeProviders;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The meaning-resolution pass (core.semantic.Resolve) and the IR entry —
 * rung 1 of the compat surface (docs/engine-compat-surface.md). Pins the
 * three contracts the rung introduces:
 * <ul>
 * <li><b>Symbolic dot</b>: the parser emits {@code Ast.Dot} with its scoped
 *     {@code (?s)} state, and resolution expands it against the compile's
 *     terminator set — stock lanes must answer exactly the readings the
 *     pre-symbolic parser baked in (behavioral pins per lane, custom set
 *     included);</li>
 * <li><b>Protocol marks</b>: the family-6 marks and the
 *     {@code zeroWidthExit} split are placed by resolution from the
 *     EMPTY_ITERATION_SPANS policy, keyed on the parser's
 *     quantified-capture fact — the wrapper case ({@code (?:(\b))*}) stays
 *     unmarked exactly as before;</li>
 * <li><b>IR entry</b>: {@code Tnfa.compile(ParseResult, ...)} is
 *     fingerprint-identical to the string path over the same grammar, and
 *     rejects inconsistent producer metadata loudly.</li>
 * </ul>
 * The stock-lane artifact-identity discipline at large is pinned by
 * {@link TerminatorAxisInvariantTest} and the facade batteries; this class
 * covers only what the rung newly made movable.
 */
class MeaningResolutionTest {

    /** The RE2-lineage policy (every axis set — the :re2j facade's lane). */
    private static final Semantics JUR = Semantics.of();

    private static final Semantics RE2 = JUR.unixLines().unicodeCase().codepointBoundaries().emptyLastLine()
        .endOfTextOnly().emptyIterationSpans().shorthandFold().terminators(Terminators.NL_ONLY)
        .spaceTable(ClassTable.SPACE_RE2).escapes(EscapeAlphabet.RE2_MINIMAL).flagBindings(FlagBindings.RE2);

    private static Tnfa tnfa(String pattern, Semantics semantics) {
        return Tnfa.compile(pattern, false, false, false, semantics, UnicodeProviders.get(), CompileObserver.NONE,
            new WorkMeter(Budgets.compileComputeTicks()));
    }

    private static Tdfa tdfa(String pattern, Semantics semantics) {
        WorkMeter ledger = new WorkMeter(Budgets.compileComputeTicks());
        Tnfa nfa =
            Tnfa.compile(pattern, false, false, false, semantics, UnicodeProviders.get(), CompileObserver.NONE, ledger);
        return Determinizer.compile(nfa, false, CompileObserver.NONE, ledger.fork(0));
    }

    private static boolean finds(Tdfa tdfa, CharSequence input) {
        return new TdfaRunner(tdfa).find(input);
    }

    /** One behavioral pin: the lane's find() reading of the pattern over the input. */
    private static void reading(String what, String pattern, Semantics lane, CharSequence input, boolean expected) {
        assertThat(finds(tdfa(pattern, lane), input)).as(what).isEqualTo(expected);
    }

    private static void pin(String pattern, Semantics lane, CharSequence input, boolean expected) {
        assertThat(finds(tdfa(pattern, lane), input)).as("%s on %s in %s", pattern, input, lane).isEqualTo(expected);
    }

    // ---- the symbolic dot: one syntax, the policy's complement ----

    @Test
    void dotResolvesAgainstTheCompileTerminatorSet() {
        // The JUR reading: the full java.util.regex terminator set — the
        // dot excludes \n, \r, U+0085, U+2028, U+2029.
        reading("jur dot excludes \\n", "a.b", JUR, "a\nb", false);
        reading("jur dot excludes \\r", "a.b", JUR, "a\rb", false);
        reading("jur dot excludes NEL", "a.b", JUR, "a\u0085b", false);
        reading("jur dot matches a plain unit", "a.b", JUR, "axb", true);
        // The RE2-lineage reading: \n only.
        reading("re2 dot excludes \\n", "a.b", RE2, "a\nb", false);
        reading("re2 dot includes \\r", "a.b", RE2, "a\rb", true);
        pin("a.b", RE2, "axb", true);
        // A custom set: the complement is data-driven.
        Semantics custom = JUR.terminators(Terminators.of('\r'));
        reading("custom \\r-only dot excludes \\r", "a.b", custom, "a\rb", false);
        reading("custom \\r-only dot includes \\n", "a.b", custom, "a\nb", true);
    }

    @Test
    void dotallIsScopedStateNotAPolicy() {
        // (?s) rides the node; both lanes answer identically.
        pin("(?s)a.b", JUR, "a\nb", true);
        pin("(?s:a.b)", RE2, "a\rb", true);
        reading("no (?s): still excluded", "a(?i:s)b", JUR, "a\rb", false);
    }

    // ---- the protocol marks: placed by resolution, keyed on the facts ----

    @Test
    void family6DissolveMarksThroughTheResolver() {
        Tnfa dissolved = tnfa("(\\b)*", JUR);
        assertThat(dissolved.dissolvedTags).as("jur (\\b)* dissolves the capture").isNotNull();
        assertThat(dissolved.dissolvedTags[1]).isTrue();
        assertThat(dissolved.dissolvedTags[2]).isTrue();
        // The wrapper: the capture is NOT the quantified atom — unmarked.
        Tnfa wrapped = tnfa("(?:(\\b))*", JUR);
        assertThat(wrapped.dissolvedTags).as("(?:(\\b))* keeps the span").isNull();
        // The wrapper around the capture's OWN quantifier: an unquantified
        // non-capturing group returns its body, so the repeat inside it is
        // still the capture's quantified atom — marked like the bare
        // spelling (the 2026-12-24 overnight jur soak: the wrapper's
        // non-capturing fact was stamped over the body's, and the pair
        // kept the span where java's GroupCurly rolls it back).
        Tnfa around = tnfa("(?:(\\b)*)", JUR);
        assertThat(around.dissolvedTags).as("(?:(\\b)*) is (\\b)* inside a wrapper").isNotNull();
        assertThat(around.dissolvedTags[1]).isTrue();
        assertThat(around.dissolvedTags[2]).isTrue();
        assertThat(tnfa("\\z(?:(\\z)*)", JUR).dissolvedTags).as("\\z(?:(\\z)*) likewise").isNotNull();
        assertThat(tnfa("(?:(\\b){0,2})", JUR).dissolvedTags).as("the bounded greedy spelling").isNotNull();
        // A quantifier on the WRAPPER is the wrapper's own atom: the inner
        // repeat stays the capture's quantified atom — its pair keeps its
        // mark.
        assertThat(tnfa("(?:(\\b){0,2})*", JUR).dissolvedTags).as("the inner pair still marked").isNotNull();
        // The axis-set reading never marks.
        assertThat(tnfa("(\\b)*", RE2).dissolvedTags).as("re2 lane never dissolves").isNull();
    }

    @Test
    void family6SurfaceMarksThroughTheResolver() {
        Tnfa surfaced = tnfa("((a*))*", JUR);
        assertThat(surfaced.surfaceFinalTags).as("jur ((a*))* surfaces the final iteration").isNotNull();
        assertThat(surfaced.surfaceFinalTags[1]).as("the outer pair surfaces").isTrue();
        assertThat(surfaced.surfaceFinalTags[3]).as("containment: the inner pair surfaces too").isTrue();
        assertThat(tnfa("((a*))*", RE2).surfaceFinalTags).as("re2 lane never surfaces").isNull();
    }

    // ---- the IR entry: fingerprint-identical to the string path ----

    @Test
    void irEntryIsFingerprintIdenticalToTheStringPath() {
        String[] corpus = {"a.b", "(?s)a.b", "(\\b)*", "((a*))*", "(?:(\\b))*", "(a+)+b", "(\\w+)@(\\w+)",
            "(?i)[a-z]+\\s\\d", "(?m)^a$b\\b.*", "(?i)k\\x{10400}ſ", "(?u)(?i)\\w\\W", "(?i)\\QkK\\E",
            "(?i)[a-z\\s\\w]", "[\\x{10400}-\\x{10428}]", "(?i)[^s\\W]", "[]]", "[a-]", "(?i)[:upper:]"};
        for (Semantics lane : new Semantics[]{JUR, RE2}) {
            for (String pattern : corpus) {
                WorkMeter ledger = new WorkMeter(Budgets.compileComputeTicks());
                // The producer side: the stock parse under the same grammar
                // the string path projects for this lane (the meaning axes
                // stay in the Semantics — the whole point of the rung).
                ParseResult parsed =
                    Parser.parseResult(pattern, false, false, ParseOptions.of().unicodeCase(lane.isUnicodeCase())
                        .flagBindings(lane.flagBindings()).escapes(lane.escapes()), UnicodeProviders.get(), ledger);
                Tnfa viaIr = Tnfa.compile(parsed, false, lane, null, CompileObserver.NONE, ledger);
                Tdfa ir = Determinizer.compile(viaIr, false, CompileObserver.NONE, ledger.fork(0));
                String fromIr = ArtifactFingerprint.of(ir);
                String fromString = ArtifactFingerprint.of(tdfa(pattern, lane));
                assertThat(fromIr).as("IR path == string path for %s in %s", pattern, lane).isEqualTo(fromString);
            }
        }
    }

    // ---- the fold/shorthand atoms: one syntax, the policy's expansion ----

    @Test
    void foldLiteralExpandsPerTheLanesUniverse() {
        // The ASCII universe (jur bare CI): the 26 letter pairs, nothing else.
        reading("jur (?i)k folds K", "(?i)k", JUR, "K", true);
        reading("jur (?i)s does NOT fold \u017F", "(?i)s", JUR, "\u017F", false);
        // The full universe (RE2 lane): the s-orbit reaches \u017F (long s),
        // the k-orbit reaches the Kelvin sign.
        reading("re2 (?i)s folds \u017F", "(?i)s", RE2, "\u017F", true);
        reading("re2 (?i)k folds the Kelvin sign", "(?i)k", RE2, "\u212A", true);
        reading("jur bare CI stays at the ASCII pairs", "(?i)k", JUR, "\u212A", false);
        // A supplementary orbit (Deseret): full universe only, raw literal
        // and escape alike — an escaped literal folds as the raw one does
        // (java's escapes go through newSingle; re2j folds them too).
        reading("re2 folds the raw supplementary pair", "(?i)\uD801\uDC00", RE2, "\uD801\uDC28", true);
        reading("re2 folds the hex-escaped supplementary", "(?i)\\x{10400}", RE2, "\uD801\uDC28", true);
        reading("re2 folds the backslash-u-escaped BMP letter", "(?i)\\u0073", RE2, "\u017F", true);
        reading("jur bare CI never folds a supplementary", "(?i)\uD801\uDC00", JUR, "\uD801\uDC28", false);
        reading("jur bare CI never folds an escaped supplementary", "(?i)\\x{10400}", JUR, "\uD801\uDC28", false);
        // A literal with no counterparts demotes to the plain literal.
        pin("(?i)5", JUR, "5", true);
        // The quoted-literal fold path takes the same reading.
        pin("(?i)\\Qs\\E", RE2, "\u017F", true);
    }

    @Test
    void shorthandAtomsExpandPerThePolicy() {
        // The \s table: U+000B is whitespace on the JDK table, not on RE2's.
        reading("jur \\s includes VT", "\\s", JUR, "\u000B", true);
        reading("re2 \\s excludes VT", "\\s", RE2, "\u000B", false);
        pin("\\S", RE2, "\u000B", true);
        // The word fold: re2j folds (?i)\w through the s-orbit; java never
        // folds a shorthand (the SHORTHAND_FOLD policy).
        reading("re2 (?i)\\w folds \u017F in", "(?i)\\w", RE2, "\u017F", true);
        reading("jur (?i)\\w stays at its table", "(?i)\\w", JUR, "\u017F", false);
        reading("re2 (?i)\\W folds the POSITIVE set first", "(?i)\\W", RE2, "\u017F", false);
        pin("(?i)\\W", JUR, "\u017F", true);
        // The unicode twins come from the provider tables.
        reading("(?u)\\w is the Unicode word table", "(?u)\\w", JUR, "\u017F", true);
        reading("(?u)\\d is \\p{Nd}", "(?u)\\d", JUR, "\u0660", true);
        reading("(?u)\\s is White_Space", "(?u)\\s", JUR, "\u00A0", true);
    }

    @Test
    void classItemsFlattenPerThePolicy() {
        // The \s twin: the table axis, in class context.
        reading("jur [\\s] includes VT", "[\\s]", JUR, "\u000B", true);
        reading("re2 [\\s] excludes VT", "[\\s]", RE2, "\u000B", false);
        reading("re2 [^\\s] inverts the same table", "[^\\s]", RE2, "\u000B", true);
        // The class fold: members join the positive set before negation.
        reading("re2 (?i)[a-z] folds \u017F in", "(?i)[a-z]", RE2, "\u017F", true);
        reading("jur (?i)[a-z] stays ASCII", "(?i)[a-z]", JUR, "\u017F", false);
        reading("re2 (?i)[^s] excludes the fold member", "(?i)[^s]", RE2, "\u017F", false);
        // The shorthand twin skips the fold on the non-folding lane, and
        // the complement folds the positive set first on the folding lane.
        reading("re2 (?i)[\\w] folds", "(?i)[\\w]", RE2, "\u017F", true);
        reading("jur (?i)[\\w] stays at its table", "(?i)[\\w]", JUR, "\u017F", false);
        reading("re2 (?i)[\\W] folds the positive set first", "(?i)[\\W]", RE2, "\u017F", false);
        // The grammar-owned JDK tables ride the escape alphabet.
        reading("jur [\\v] is the VertWS table", "[\\v]", JUR, "\r", true);
        reading("re2 \\v in class reads U+000B only", "[\\v]", RE2, "\r", false);
        pin("[\\v]", RE2, "\u000B", true);
        reading("[\\v-z] reads \\v as U+000B (isrange)", "[\\v-z]", JUR, "\u000B", true);
        reading("[\\v-z] is a RANGE, not the VertWS table (LS is outside it)", "[\\v-z]", JUR, "\u2028", false);
        // POSIX classes fold as plain members on the folding lane.
        pin("(?i)[[:alpha:]]", RE2, "\u017F", true);
        pin("(?i)[[:alpha:]]", JUR, "\u017F", false);
        // Property classes in class context keep their parse-time reading.
        pin("[\\p{Lu}]", JUR, "K", true);
        pin("[\\p{Lu}]", JUR, "k", false);
        // The empty members and first-] rule survive the structured item.
        pin("[]]", JUR, "]", true);
        reading("a trailing dash is a literal member", "[a-]", JUR, "-", true);
    }

    @Test
    void inClassComplementsAreOrderIndependent() {
        // The word table spells its pairs alphabetically (a-z, A-Z, 0-9, _),
        // not by codepoint — the complements must still punch every hole
        // (regression: [\W] once silently dropped the A-Z/0-9/_ pairs and
        // matched letters; found by ShorthandFoldParityTest's scoped (?U)
        // leg, pinned here at the unit tier).
        Semantics[] lanes = {JUR, RE2};
        for (Semantics lane : lanes) {
            assertThat(finds(tdfa("[\\W]", lane), "S")).as("[\\W] excludes word letters in %s", lane).isFalse();
            pin("[\\W]", lane, "5", false);
            pin("[\\W]", lane, "_", false);
            reading("ſ is non-word without (?u)", "[\\W]", lane, "\u017F", true);
            reading("the scoped (?U) never folds a jur shorthand", "(?i)(?U:[\\W])", lane, "S", false);
        }
    }

    // ---- the assertion family: kinds are resolved meanings ----

    @Test
    void dollarResolvesAgainstTheEndOfTextOnlyPolicy() {
        // The jur reading: plain $ is \Z — end of input, or immediately
        // before the final terminator run.
        reading("jur $ matches before the final terminator", "a$", JUR, "a\n", true);
        pin("a$", JUR, "a", true);
        reading("jur $ is BEFORE THE FINAL terminator run only", "a$", JUR, "a\n\n", false);
        // The RE2-lineage reading: plain $ is \z — end of input only.
        reading("re2 $ is end-of-text only", "a$", RE2, "a\n", false);
        pin("a$", RE2, "a", true);
        // The explicit spellings are policy-immune.
        pin("a\\z", RE2, "a", true);
        reading("\\z never matches before a terminator", "a\\z", JUR, "a\n", false);
        reading("\\Z is the before-final reading", "a\\Z", JUR, "a\n", true);
        // Multiline $ is a LINE-end predicate in both lanes.
        pin("(?m)a$", RE2, "a\nb", true);
        pin("(?m)a$", JUR, "a\nb", true);
    }

    @Test
    void caretsAreAbsoluteOrLinePerScopedMultiline() {
        // \A is text-start under (?m) too; a bare ^ outside multiline is
        // text-start; under (?m) it is line-start.
        reading("\\A ignores (?m)", "(?m)\\Ab", RE2, "a\nb", false);
        reading("bare ^ is text-start without (?m)", "^b", JUR, "a\nb", false);
        pin("(?m)^b", JUR, "a\nb", true);
        pin("(?m:^b)?c|(?m:^b)", RE2, "a\nb", true);
        // The word boundaries ride the family unchanged.
        pin("\\bword\\b", JUR, "a word", true);
        pin("\\Bword", JUR, "a word", false);
    }

    @Test
    void irEntryRejectsInconsistentProducerMetadata() {
        // Tag outside the declared counters.
        ParseResult badTag =
            new ParseResult(new Ast.Tag(99), 2, 1, false, false, null, Collections.emptyMap(), false, false, null);
        assertThatThrownBy(() -> Tnfa.compile(badTag, false, JUR, null, CompileObserver.NONE,
            new WorkMeter(Budgets.compileComputeTicks()))).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("tag 99");
        // Named group outside the declared group count.
        ParseResult badName = new ParseResult(new Ast.Symbol('a'), 2, 1, false, false, null,
            Collections.singletonMap("x", 5), false, false, null);
        assertThatThrownBy(() -> Tnfa.compile(badName, false, JUR, null, CompileObserver.NONE,
            new WorkMeter(Budgets.compileComputeTicks()))).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("named group 'x'");
        // Counters that cannot describe any tree (2 tags cannot hold 5 groups).
        ParseResult badCounts =
            new ParseResult(new Ast.Symbol('a'), 2, 5, false, false, null, Collections.emptyMap(), false, false, null);
        assertThatThrownBy(() -> Tnfa.compile(badCounts, false, JUR, null, CompileObserver.NONE,
            new WorkMeter(Budgets.compileComputeTicks()))).isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("inconsistent parse result");
    }

    @Test
    void irEntryResolvesAProducerDotAgainstThePolicy() {
        // A hand-built tree with a symbolic dot: the entry resolves it —
        // no Ast.Dot can reach the builder regardless of who built the tree.
        ParseResult parsed =
            new ParseResult(new Ast.Concat(Arrays.asList(new Ast.Symbol('a'), new Ast.Dot(false), new Ast.Symbol('b'))),
                0, 0, false, false, null, Collections.emptyMap(), false, false, null);
        WorkMeter ledger = new WorkMeter(Budgets.compileComputeTicks());
        Tnfa viaIr = Tnfa.compile(parsed, false, RE2, null, CompileObserver.NONE, ledger);
        Tdfa ir = Determinizer.compile(viaIr, false, CompileObserver.NONE, ledger.fork(0));
        assertThat(finds(ir, "a\rb")).as("producer dot resolves against the RE2 lane").isTrue();
        assertThat(finds(ir, "a\nb")).as("re2 dot still excludes \\n").isFalse();
    }
}
