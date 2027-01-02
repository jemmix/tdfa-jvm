package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.asm.TdfaAsmBackend;
import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.compile.CompiledRegex;
import io.github.jemmix.tdfa.core.compile.PatternMatcher;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.determinize.Determinizer;
import io.github.jemmix.tdfa.core.dfa.RunnerSeam;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.dialect.ClassTable;
import io.github.jemmix.tdfa.core.dialect.EscapeAlphabet;
import io.github.jemmix.tdfa.core.dialect.FlagBindings;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.engine.WholeEngine;
import io.github.jemmix.tdfa.core.report.CompileObserver;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;
import io.github.jemmix.tdfa.core.unicode.UnicodeProviders;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The scaffolding the oracle-differential tests share: the two lanes, an
 * explicit-lane core compile, the two tiers, the forced-rung audit, the
 * live {@code java.util.regex} protocol probes and their facade/engine
 * twins, and the tab-separated battery loader. Pure mechanics — every
 * expectation stays in the test that owns it.
 */
public final class OracleKit {

    /** The java.util.regex lane: every axis unset. */
    public static final Semantics JUR = Semantics.of();

    /** The re2j surface's lane: every axis set. */
    public static final Semantics RE2 = Semantics.of().unixLines().unicodeCase().codepointBoundaries().emptyLastLine()
        .endOfTextOnly().emptyIterationSpans().shorthandFold().findRestartsFromBeginning()
        .spaceTable(ClassTable.SPACE_RE2).escapes(EscapeAlphabet.RE2_MINIMAL).flagBindings(FlagBindings.RE2);

    /** Both tiers as facade engine factories: the ASM default (null) and the VM. */
    public static final RegexEngineFactory[] TIERS = {null, TdfaRunner::new};

    /** Every forced search rung of the VM tier. */
    public static final TdfaRunner.Strategy[] RUNGS =
        {TdfaRunner.Strategy.ORIGIN_SIM, TdfaRunner.Strategy.RAW_SCAN, TdfaRunner.Strategy.WALK_RESTART};

    private OracleKit() {
    }

    // ===== lanes, tiers, rungs =====

    /** {@link #TIERS} as a {@code @MethodSource} stream. */
    public static Stream<RegexEngineFactory> tiers() {
        return Stream.of(TIERS);
    }

    public static String tier(RegexEngineFactory f) {
        return f == null ? "asm" : "vm";
    }

    /** The explicit-lane core compile (parse → determinize with the whole side). */
    public static Tdfa compile(String pattern, Semantics lane) {
        WorkMeter ledger = new WorkMeter(Budgets.compileComputeTicks());
        Tnfa nfa =
            Tnfa.compile(pattern, false, false, false, lane, UnicodeProviders.get(), CompileObserver.NONE, ledger);
        return Determinizer.compileWithWholeSide(nfa, false, CompileObserver.NONE, ledger.fork(0));
    }

    public static Tdfa compile(String pattern) {
        return compile(pattern, JUR);
    }

    public static RegexEngine vm(Tdfa tdfa) {
        return new TdfaRunner(tdfa);
    }

    public static RegexEngine asm(Tdfa tdfa) {
        return TdfaAsmBackend.generate(tdfa);
    }

    /** Runs {@code body} with the VM tier's search rung forced, restoring the natural ladder after. */
    public static <T> T forced(TdfaRunner.Strategy rung, Supplier<T> body) {
        try {
            RunnerSeam.setForcedStrategy(rung);
            return body.get();
        } finally {
            RunnerSeam.setForcedStrategy(null);
        }
    }

    /** Every forced rung answers exactly {@code want}. */
    public static <T> void assertRungs(String what, T want, Function<TdfaRunner.Strategy, T> body) {
        for (TdfaRunner.Strategy rung : RUNGS) {
            assertThat(forced(rung, () -> body.apply(rung))).as(what, rung).isEqualTo(want);
        }
    }

    // ===== the engine tier pair under the trace hook =====

    /**
     * One call on each tier with the trace hook drained before it: the ASM
     * answer must equal the VM's ({@code isEqualTo}), then the ASM strategy
     * trace must equal the VM's, which is returned.
     */
    public static <T> List<TdfaRunner.Strategy> tracedEqual(String what, String ctx, Supplier<T> vmCall,
        Supplier<T> asmCall) {
        return traced(what, ctx, vmCall, asmCall, (a, b) -> assertThat(b).as("%s: %s result", ctx, what).isEqualTo(a));
    }

    /** {@link #tracedEqual} for {@code match()} answers: nullity and every span must agree. */
    public static List<TdfaRunner.Strategy> tracedSame(String what, String ctx, Supplier<MatchResult> vmCall,
        Supplier<MatchResult> asmCall) {
        return traced(what, ctx, vmCall, asmCall, (a, b) -> assertSameResult(a, b, ctx));
    }

    private static <T> List<TdfaRunner.Strategy> traced(String what, String ctx, Supplier<T> vmCall,
        Supplier<T> asmCall, BiConsumer<T, T> same) {
        RunnerSeam.traceSnapshot();
        T vmAnswer = vmCall.get();
        List<TdfaRunner.Strategy> vmTrace = RunnerSeam.traceSnapshot();
        RunnerSeam.traceSnapshot();
        T asmAnswer = asmCall.get();
        List<TdfaRunner.Strategy> asmTrace = RunnerSeam.traceSnapshot();
        same.accept(vmAnswer, asmAnswer);
        assertThat(asmTrace).as("%s: %s strategy trace (vm=%s)", ctx, what, vmTrace).isEqualTo(vmTrace);
        return vmTrace;
    }

    /** Two tier answers are the same match: same nullity, overall span, group count and group spans. */
    public static void assertSameResult(MatchResult a, MatchResult b, String ctx) {
        if (a == null) {
            assertThat(b).as("%s: extract null", ctx).isNull();
            return;
        }
        assertThat(b).as("%s: extract non-null", ctx).isNotNull();
        assertThat(b.start(0)).as("%s: start", ctx).isEqualTo(a.start(0));
        assertThat(b.end(0)).as("%s: end", ctx).isEqualTo(a.end(0));
        assertThat(b.groupCount()).as("%s: groupCount", ctx).isEqualTo(a.groupCount());
        for (int g = 1; g <= a.groupCount(); g++) {
            assertThat(b.start(g)).as("%s: group %d start", ctx, g).isEqualTo(a.start(g));
            assertThat(b.end(g)).as("%s: group %d end", ctx, g).isEqualTo(a.end(g));
        }
    }

    // ===== probe protocols over the facade and java.util.regex =====

    /** {@code F=<first span|false> M=<matches> L=<lookingAt>}. */
    public static String fml(Pattern p, CharSequence input) {
        PatternMatcher m = p.matcher(input);
        String f = m.find() ? m.start() + ".." + m.end() : "false";
        return "F=" + f + " M=" + p.matcher(input).matches() + " L=" + p.matcher(input).lookingAt();
    }

    /** {@link #fml(Pattern, CharSequence)} over the live oracle. */
    public static String fml(java.util.regex.Pattern p, CharSequence input) {
        Matcher m = p.matcher(input);
        String f = m.find() ? m.start() + ".." + m.end() : "false";
        return "F=" + f + " M=" + p.matcher(input).matches() + " L=" + p.matcher(input).lookingAt();
    }

    private static String find(Pattern p, CharSequence input) {
        PatternMatcher m = p.matcher(input);
        return m.find() ? m.start() + ".." + m.end() : "false";
    }

    private static String find(java.util.regex.Pattern p, CharSequence input) {
        Matcher m = p.matcher(input);
        return m.find() ? m.start() + ".." + m.end() : "false";
    }

    /** Find-to-exhaustion spans. */
    public static List<String> finds(Pattern p, CharSequence input) {
        List<String> spans = new ArrayList<>();
        for (PatternMatcher m = p.matcher(input); m.find();) {
            spans.add(m.start() + ".." + m.end());
        }
        return spans;
    }

    /** {@link #finds(Pattern, CharSequence)} over the live oracle. */
    public static List<String> finds(java.util.regex.Pattern p, CharSequence input) {
        List<String> spans = new ArrayList<>();
        for (Matcher m = p.matcher(input); m.find();) {
            spans.add(m.start() + ".." + m.end());
        }
        return spans;
    }

    // ===== the battery protocol: M=<whole>|F=<find(0)>|R=<find(len/2)>, spans with every group =====

    public static String battery(java.util.regex.Pattern p, CharSequence input) {
        return "M=" + wholeOrNone(p.matcher(input)) + "|F=" + findOrNone(p.matcher(input), 0) + "|R="
            + findOrNone(p.matcher(input), input.length() / 2);
    }

    public static String battery(TDFAPattern p, CharSequence input) {
        return "M=" + wholeOrNone(p.matcher(input)) + "|F=" + findOrNone(p.matcher(input), 0) + "|R="
            + findOrNone(p.matcher(input), input.length() / 2);
    }

    public static String battery(RegexEngine eng, CharSequence input) {
        String m;
        if (eng instanceof WholeEngine we) {
            MatchResult w = we.matchWhole(input, null);
            m = w == null ? "NONE" : spans(w);
        } else {
            m = eng.matches(input) ? spans(eng.match(input, 0, null)) : "NONE";
        }
        MatchResult f = eng.match(input, 0, null);
        MatchResult r = eng.match(input, input.length() / 2, null);
        return "M=" + m + "|F=" + (f == null ? "NONE" : spans(f)) + "|R=" + (r == null ? "NONE" : spans(r));
    }

    /**
     * The battery row's protocol on an explicit-lane core compile, asserting
     * the ASM tier agrees with the VM tier before returning the VM protocol.
     */
    public static String laneBattery(String pattern, String input, Semantics lane) {
        Tdfa tdfa = compile(pattern, lane);
        String vmStr = battery(vm(tdfa), input);
        assertThat(battery(asm(tdfa), input)).as("ASM == VM (lane %s) /%s/", lane, pattern).isEqualTo(vmStr);
        return vmStr;
    }

    /**
     * The battery row's rung × tier × input-type audit on the JUR lane: ASM ==
     * VM, the StringBuilder and CharBuffer wrappers, and every forced rung of
     * the VM tier all answer the natural VM protocol.
     */
    public static void auditBattery(String id, String pattern, String input) {
        Tdfa tdfa = compile(pattern, JUR);
        RegexEngine eng = vm(tdfa);
        String want = battery(eng, input);
        assertThat(battery(asm(tdfa), input)).as("%s: ASM == VM /%s/", id, pattern).isEqualTo(want);
        assertThat(battery(eng, new StringBuilder(input))).as("%s: StringBuilder /%s/", id, pattern).isEqualTo(want);
        assertThat(battery(eng, CharBuffer.wrap(input))).as("%s: CharBuffer /%s/", id, pattern).isEqualTo(want);
        assertRungs(id + ": forced %s on /" + pattern + "/", want, rung -> forced(rung, () -> battery(eng, input)));
    }

    /**
     * One facade lane over a battery row: the ASM default tier, the VM tier,
     * and the VM's StringBuilder path all answer the recorded column.
     */
    public static void assertFacadeBattery(String id, String what, String column, String pattern,
        Function<String, TDFAPattern> asmTier, Function<String, TDFAPattern> vmTier, String input, String want) {
        assertThat(battery(asmTier.apply(pattern), input))
            .as("%s: %s ASM tier vs recorded %s column /%s/", id, what, column, pattern).isEqualTo(want);
        assertThat(battery(vmTier.apply(pattern), input))
            .as("%s: %s VM tier vs recorded %s column /%s/", id, what, column, pattern).isEqualTo(want);
        assertThat(battery(vmTier.apply(pattern), new StringBuilder(input)))
            .as("%s: %s VM StringBuilder /%s/", id, what, pattern).isEqualTo(want);
    }

    private static String wholeOrNone(Matcher m) {
        return m.matches() ? spans(m) : "NONE";
    }

    private static String findOrNone(Matcher m, int from) {
        return m.find(from) ? spans(m) : "NONE";
    }

    private static String wholeOrNone(PatternMatcher m) {
        return m.matches() ? spans(m) : "NONE";
    }

    private static String findOrNone(PatternMatcher m, int from) {
        return m.find(from) ? spans(m) : "NONE";
    }

    /** {@code <start>,<end>;<g1 start>,<g1 end>;...} */
    public static String spans(Matcher m) {
        StringBuilder sb = new StringBuilder().append(m.start()).append(',').append(m.end());
        for (int g = 1; g <= m.groupCount(); g++) {
            sb.append(';').append(m.start(g)).append(',').append(m.end(g));
        }
        return sb.toString();
    }

    public static String spans(PatternMatcher m) {
        StringBuilder sb = new StringBuilder().append(m.start()).append(',').append(m.end());
        for (int g = 1; g <= m.groupCount(); g++) {
            sb.append(';').append(m.start(g)).append(',').append(m.end(g));
        }
        return sb.toString();
    }

    public static String spans(MatchResult m) {
        StringBuilder sb = new StringBuilder().append(m.start(0)).append(',').append(m.end(0));
        for (int g = 1; g <= m.groupCount(); g++) {
            sb.append(';').append(m.start(g)).append(',').append(m.end(g));
        }
        return sb.toString();
    }

    /**
     * One row per input: the core tier's find-to-exhaustion matches as
     * {@code [start,end);g1 start,g1 end; ...} (a dash for a null group).
     */
    public static List<String> coreFindRows(String pattern, String[] inputs) {
        CompiledRegex r = CompiledRegex.compile(pattern);
        List<String> out = new ArrayList<>();
        for (String s : inputs) {
            StringBuilder row = new StringBuilder();
            for (MatchResult m : r.findAll(s)) {
                row.append('[').append(m.start(0)).append(',').append(m.end(0)).append(')');
                for (int g = 1; g <= m.groupCount(); g++) {
                    row.append(';').append(m.start(g) < 0 ? "-" : m.start(g) + "," + m.end(g));
                }
                row.append(' ');
            }
            out.add(row.toString());
        }
        return out;
    }

    // ===== data =====

    /**
     * Loads a tab-separated battery from the test resources: {@code #} lines
     * and the {@code id}-prefixed header are skipped, every row must carry
     * exactly {@code columns} fields, and {@code \n} / {@code \s} escapes in
     * the input column are decoded.
     */
    public static List<String[]> rows(String resource, int columns) {
        List<String[]> out = new ArrayList<>();
        try (InputStream is = OracleKit.class.getResourceAsStream(resource);
            BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.charAt(0) == '#' || line.startsWith("id\t")) {
                    continue;
                }
                String[] f = line.split("\t", -1);
                assertThat(f.length).as("battery row fields: %s", line).isEqualTo(columns);
                out.add(f);
            }
        } catch (IOException e) {
            throw new IllegalStateException(resource + " unreadable", e);
        }
        assertThat(out).as("battery rows").isNotEmpty();
        return out;
    }

    /** The battery input column's escapes: {@code \n} → line feed, {@code \s} → space. */
    public static String unescape(String input) {
        return input.replace("\\s", " ").replace("\\n", "\n");
    }

    /** The facade flag bits → the same reading's java.util.regex bits. */
    public static int jurFlags(int flags) {
        int jf = (flags & Pattern.CASE_INSENSITIVE) != 0 ? java.util.regex.Pattern.CASE_INSENSITIVE : 0;
        jf |= (flags & Pattern.DOTALL) != 0 ? java.util.regex.Pattern.DOTALL : 0;
        jf |= (flags & Pattern.MULTILINE) != 0 ? java.util.regex.Pattern.MULTILINE : 0;
        jf |= (flags & Pattern.UNICODE_CHARACTER_CLASS) != 0 ? java.util.regex.Pattern.UNICODE_CHARACTER_CLASS : 0;
        return jf;
    }

    /** Line terminators made visible, for assertion descriptions. */
    public static String esc(String s) {
        return s.replace("\r", "\\r").replace("\n", "\\n").replace("\u0085", "\\N").replace("\u2028", "\\L")
            .replace("\u2029", "\\P");
    }
}
