package io.github.jemmix.tdfa.bench;

import io.github.jemmix.tdfa.core.dfa.TdfaRunner;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Compile-latency macrobenchmark: {@code Pattern.compile()} per pattern across four engines
 * (tdfa VM, tdfa ASM, java.util.regex, re2j) — the table BENCHMARKS.md §6 quotes.
 *
 * <p>Plain main (QuickBench convention — not JMH). Three readings:
 * <ul>
 *   <li><b>cold</b> — each pattern's first compile in a fresh JVM: the mean over the mix, and
 *   the very first one (classloading and first-time setup included). One child JVM per
 *   engine, so no engine pays for another's start-up.</li>
 *   <li><b>warm, the mix</b> — per engine, the fastest of {@value #ROUNDS} measured rounds of
 *   {@value #MIX_COMPILES} compiles cycling the patterns, after {@value #WARMUP} unmeasured
 *   rounds. Rounds are interleaved engine-round-robin (thermal fairness, RebarBench's rule).</li>
 * </ul>
 *
 * <p>This library's warm compile cost is not a plateau: it bottoms out a few thousand compiles
 * into a JVM and then drifts up. The headline is the fastest round of the first {@value #ROUNDS}
 * measured ones; {@value #TRAJECTORY} further rounds are printed after it, round by round, so
 * the artifact shows that drift instead of asserting it.
 *
 * <p>Run like RebarBench: {@code scripts/bench-rebar.sh} classpath, then
 * {@code java ...io.github.jemmix.tdfa.bench.CompileLatencyMacro}. The one-argument form
 * ({@code CompileLatencyMacro <engine>}) is the child-JVM cold reading the parent spawns.
 */
public final class CompileLatencyMacro {

    static final int WARMUP = 5;
    static final int ROUNDS = 5;
    static final int MIX_COMPILES = 500;
    static final int TRAJECTORY = 7;

    record Row(String slug, String regex) {
    }

    /** The {@code SafeReCompileBench} shapes plus QuickBench's compile pattern. */
    static final List<Row> MIX = List.of(new Row("alt", "(a|b)*c"), new Row("two", "(\\w+)\\s+(\\w+)"),
        new Row("ip", "(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)"), new Row("caseiLit", "(?i)sherlock"),
        new Row("dates", "\\d{2}/\\d{2}/\\d{4}"),
        new Row("email-hex-word", "(\\w+)@(\\w+)\\.(com|org|net)|#([0-9a-f]{6})|\\bword\\b"));

    record Engine(String name, Function<String, Object> compile) {
    }

    static final List<Engine> ENGINES =
        List.of(new Engine("tdfa VM", r -> io.github.jemmix.tdfa.Pattern.compile(r, 0, TdfaRunner::new)),
            new Engine("tdfa ASM", io.github.jemmix.tdfa.Pattern::compile),
            new Engine("java.util.regex", java.util.regex.Pattern::compile),
            new Engine("re2j", com.google.re2j.Pattern::compile));

    /** Keeps every compiled pattern live to the end of its loop iteration. */
    private static volatile Object sink;

    private CompileLatencyMacro() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1) {
            cold(engine(args[0]));
            return;
        }
        System.out.println("CompileLatencyMacro: Pattern.compile across four engines. cold = each pattern's first"
            + " compile in a fresh JVM (mean over the mix; first = the very first one), one child JVM per engine."
            + " warm = us/pattern, the fastest of " + ROUNDS + " measured rounds after " + WARMUP + " warm-up rounds,"
            + " rounds interleaved engine-round-robin: " + MIX_COMPILES + " compiles a round cycling the patterns.");
        for (Row row : MIX) {
            System.out.println("  mix " + row.slug() + "  " + row.regex());
        }
        System.out.println("== cold: each pattern's first compile in a fresh JVM ==");
        System.out.printf(Locale.ROOT, "%-18s %12s %12s%n", "engine", "cold-mean", "first");
        System.out.printf(Locale.ROOT, "%-18s %12s %12s%n", "", "us/pattern", "us");
        for (Engine engine : ENGINES) {
            for (String line : coldInFreshJvm(engine.name())) {
                System.out.println(line);
            }
        }
        warmTheMix();
    }

    /** This JVM's cold reading of one engine — all it does, so nothing warms the engine first. */
    private static void cold(Engine engine) {
        long sum = 0;
        double first = 0;
        for (int i = 0; i < MIX.size(); i++) {
            long t0 = System.nanoTime();
            sink = engine.compile().apply(MIX.get(i).regex());
            long ns = System.nanoTime() - t0;
            if (i == 0) {
                first = ns / 1e3;
            }
            sum += ns;
        }
        // tab-prefixed: the parent keeps exactly these lines of the child's output
        System.out.printf(Locale.ROOT, "\t%-18s %12.1f %12.1f%n", engine.name(), sum / 1e3 / MIX.size(), first);
    }

    private static List<String> coldInFreshJvm(String engineName) throws IOException, InterruptedException {
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
            System.getProperty("java.class.path"), CompileLatencyMacro.class.getName(), engineName)
            .redirectErrorStream(true).start();
        String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!child.waitFor(2, TimeUnit.MINUTES) || child.exitValue() != 0) {
            throw new IllegalStateException("cold reading of " + engineName + " failed:\n" + output);
        }
        List<String> lines = new ArrayList<>();
        for (String line : output.split("\\R")) {
            if (line.startsWith("\t")) {
                lines.add(line.substring(1));
            }
        }
        if (lines.size() != 1) {
            throw new IllegalStateException("cold reading of " + engineName + " printed no result:\n" + output);
        }
        return lines;
    }

    private static void warmTheMix() {
        long[][] rounds = new long[ENGINES.size()][ROUNDS + TRAJECTORY];
        for (int r = -WARMUP; r < ROUNDS + TRAJECTORY; r++) {
            for (int e = 0; e < ENGINES.size(); e++) {
                long t0 = System.nanoTime();
                for (int i = 0; i < MIX_COMPILES; i++) {
                    sink = ENGINES.get(e).compile().apply(MIX.get(i % MIX.size()).regex());
                }
                long ns = System.nanoTime() - t0;
                if (r >= 0) {
                    rounds[e][r] = ns;
                }
            }
        }
        System.out.println("== warm: the mix, the fastest of " + ROUNDS + " measured rounds x " + MIX_COMPILES
            + " compiles after " + WARMUP + " warm-up rounds ==");
        System.out.printf(Locale.ROOT, "%-18s %12s%n", "engine", "warm");
        System.out.printf(Locale.ROOT, "%-18s %12s%n", "", "us/pattern");
        for (int e = 0; e < ENGINES.size(); e++) {
            System.out.printf(Locale.ROOT, "%-18s %12.1f%n", ENGINES.get(e).name(), fastest(rounds[e]));
        }
        System.out
            .println("== warm, round by round (us/pattern; the first " + ROUNDS + " rounds are the table above) ==");
        System.out.printf(Locale.ROOT, "%-18s", "engine");
        for (int r = 1; r <= ROUNDS + TRAJECTORY; r++) {
            System.out.printf(Locale.ROOT, "%9s", "r" + r);
        }
        System.out.println();
        for (int e = 0; e < ENGINES.size(); e++) {
            System.out.printf(Locale.ROOT, "%-18s", ENGINES.get(e).name());
            for (int r = 0; r < ROUNDS + TRAJECTORY; r++) {
                System.out.printf(Locale.ROOT, "%9.1f", rounds[e][r] / 1e3 / MIX_COMPILES);
            }
            System.out.println();
        }
    }

    /** The fastest of the first {@value #ROUNDS} rounds, in microseconds. */
    private static double fastest(long[] rounds) {
        long best = Long.MAX_VALUE;
        for (int r = 0; r < ROUNDS; r++) {
            best = Math.min(best, rounds[r]);
        }
        return best / 1e3 / MIX_COMPILES;
    }

    private static Engine engine(String name) {
        return ENGINES.stream().filter(engine -> engine.name().equals(name)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("unknown engine: " + name));
    }
}
