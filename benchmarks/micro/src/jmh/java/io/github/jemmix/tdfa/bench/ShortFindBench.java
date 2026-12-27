package io.github.jemmix.tdfa.bench;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Short-input find() across 5 engines (JMH, ns/op per single call via
 * {@code @OperationsPerInvocation}). Complements ParameterizedShortInputBench
 * (which only measures anchored matches()): this covers the unanchored-search
 * per-call path on short strings — Matcher allocation + scan + extraction —
 * where fixed per-call overheads dominate and java.util.regex's lazy NFA
 * often wins against eager DFA engines.
 *
 * <p>Slugs target the measured rebar loss clusters vs java.util.regex:
 * case-insensitive literals, word boundaries, Unicode letter classes,
 * bounded-repeat spans, literal find, alternation, no-match scan.
 *
 * <p>All engines go through their Pattern/Matcher API (the drop-in shape a
 * user would call). Setup verifies every engine agrees on match presence.
 */
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 3)
@Measurement(iterations = 8)
@Fork(1)
@OperationsPerInvocation(ShortFindBench.ITERS)
public class ShortFindBench {

    static final int ITERS = 2_000_000;

    @State(Scope.Benchmark)
    public static class BenchState {
        @Param({"jur", "re2j", "reggie", "vm", "asm"})
        public String engine;

        @Param({"litFind", "caseiLit", "wordB", "wordUnicodeCls", "lettersRu", "boundedSpan", "ipExtract",
            "alternation", "emailNoMatch", "litNoMatch"})
        public String slug;

        String input;
        Predicate<String> findOnce;

        @Setup(Level.Trial)
        public void setUp() {
            Engines.Case c = Engines.FIND.get(slug);
            if (c == null) {
                throw new UnsupportedOperationException(slug);
            }
            input = c.input();
            final String in = input;
            findOnce = Engines.findOnce(engine, c.regex());
            boolean expect = switch (slug) {
                case "emailNoMatch", "litNoMatch" -> false;
                default -> true;
            };
            if (findOnce.test(in) != expect) {
                throw new IllegalStateException("count mismatch for " + engine + "/" + slug);
            }
        }
    }

    @Benchmark
    public void bench(BenchState bs, Blackhole bh) {
        for (int i = 0; i < ITERS; i++) {
            bh.consume(bs.findOnce.test(bs.input));
        }
    }
}
