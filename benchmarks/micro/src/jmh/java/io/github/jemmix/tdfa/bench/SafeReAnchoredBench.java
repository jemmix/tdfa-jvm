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
 * Anchored short-input matches() head-to-head vs SafeRE: same shapes as
 * {@code ParameterizedShortInputBench} (alt / two-words / IPv4 / literal /
 * ReDoS probe), with the SafeRE lane added. Per-single-match time via
 * {@code @OperationsPerInvocation}. Setup verifies every engine agrees on
 * match presence — including the ReDoS row, where java.util.regex pays its
 * quadratic backtracking (~2 us) and the linear engines do not.
 */
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 3)
@Measurement(iterations = 8)
@Fork(1)
@OperationsPerInvocation(SafeReAnchoredBench.ITERS)
public class SafeReAnchoredBench {

    static final int ITERS = 1_000_000;

    @State(Scope.Benchmark)
    public static class BenchState {
        @Param({"jur", "re2j", "safere", "vm", "asm"})
        public String engine;

        @Param({"alt", "two", "ip", "lit", "redos"})
        public String regexSlug;

        public String in;
        Predicate<String> matches;

        @Setup(Level.Trial)
        public void setUp() {
            Engines.Case c = Engines.MATCH.get(regexSlug);
            if (c == null) {
                throw new UnsupportedOperationException("unknown regexSlug: " + regexSlug);
            }
            in = c.input();
            matches = Engines.matches(engine, c.regex());

            boolean expect = "redos".equals(regexSlug) ? false : true;
            if (matches.test(in) != expect) {
                throw new IllegalStateException("presence mismatch for " + engine + "/" + regexSlug);
            }
        }
    }

    @Benchmark
    public void bench(BenchState bs, Blackhole bh) {
        for (int i = 0; i < ITERS; i++) {
            bh.consume(bs.matches.test(bs.in));
        }
    }
}
