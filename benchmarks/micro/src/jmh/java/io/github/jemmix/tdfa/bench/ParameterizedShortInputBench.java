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
 * Tight-loop short-input benchmark. Uses @OperationsPerInvocation(10_000) so JMH reports
 * per-single-match time, not per-batch. This eliminates per-call harness overhead from the
 * measurement, isolating the regex machinery cost.
 */
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
@Fork(2)
@OperationsPerInvocation(ParameterizedShortInputBench.ITERS)
public class ParameterizedShortInputBench {

    static final int ITERS = 50_000_000;

    @State(Scope.Benchmark)
    public static class BenchState {
        @Param({"tdfa", "asmc", "jur", "re2j", "reggie"})
        public String engine;

        @Param({"alt", "two", "ip", "lit", "redos"})
        public String regexSlug;

        public String in;
        public Predicate<String> matches;

        @Setup(Level.Trial)
        public void setUp() {
            Engines.Case c = Engines.MATCH.get(regexSlug);
            if (c == null) {
                throw new UnsupportedOperationException("unknown regexSlug: " + regexSlug);
            }
            in = c.input();
            matches = Engines.matches(engine, c.regex());
        }
    }

    @Benchmark
    public void bench(BenchState bs, Blackhole bh) {
        for (int i = 0; i < ITERS; i++) {
            bh.consume(bs.matches.test(bs.in));
        }
    }
}
