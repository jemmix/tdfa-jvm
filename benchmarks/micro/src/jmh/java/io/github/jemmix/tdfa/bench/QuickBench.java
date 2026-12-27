package io.github.jemmix.tdfa.bench;

import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * Fast regression signal — no JMH. Plain main, ~15 s total.
 *
 * <p>Measures the same op families as {@link RegressionBench} (anchored, extract,
 * long-scan no-match, findAll dense/sparse, compile) on 16 KB haystacks. Each op:
 * auto-calibrated iteration count, ~300 ms warmup, then min-of-3 reps of ~200 ms
 * (min is robust against GC outliers). A checksum is accumulated and printed so
 * the JIT can't dead-code-eliminate the work.
 *
 * <p>Writes JMH-schema JSON ({@code [{"benchmark":..., "primaryMetric":{"score":...}}]},
 * score in ns/op) so {@code scripts/bench-compare.py} compares quick runs and full
 * JMH runs interchangeably — but never mix harnesses in one comparison: numbers
 * are only comparable within the same harness. Quick baselines are stored as
 * {@code <host>-quick.json} by {@code scripts/bench-regression.sh}.
 *
 * <p>Usage: {@code QuickBench <output.json>}
 */
public final class QuickBench {

    static final String DENSE_INPUT = rep("running singing hopping jumping coding ", 1 << 14);
    static final String SPARSE_INPUT = rep("lorem ipsum dolor sit z123q amet consec z987q tetur elit ", 1 << 14);
    static final String LATIN1_INPUT = rep(
        "d\u00e9veloppement \u00e9tablissement \u00e9v\u00e9nement diff\u00e9rent \u00e0 c\u00f4t\u00e9 engagement ",
        1 << 14);

    // Codepoint-lane rows (compiled through the :re2j surface — the only lane
    // that routes ORIGIN_SIM / triggerScan / scanSkipsPairs): wide classes,
    // dense hits and a dense no-match scan, supplementary letters included
    // (Deseret). No ASCII 'x' anywhere, so \p{L}{2,}x cannot match by
    // construction — the no-match row's expected count must NOT be priced
    // with the jur oracle (jur is quadratic on exactly this shape).
    static final String WIDE_RE2J_INPUT = rep(
        "\u0441\u043b\u043e\u0432\u043e \u0437\u0430\u043f\u0430\u0441 \uD801\uDC00\uD801\uDC01 \u043e\u0431\u0441\u0442\u043e\u044f\u0442\u0435\u043b\u044c\u043d\u043e ",
        1 << 14);

    static final List<Row> ROWS = List.of(
        new Row("info.anchored", "(\\w+)\\s+(\\w+)", "hello brave new world 42", Kind.MATCHES, false, true),
        new Row("info.extract", "(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)", "ip=192.168.1.77 rest", Kind.FIND, false, true),
        // scanNoMatch: 0 by construction
        new Row("scanNoMatch", "[a-z]+qrst", rep("the quick brown fox jumps over lazy dogs 0123 ", 1 << 14) + "tail",
            Kind.FIND, false, false),
        new Row("findAllDense", "[a-z]+ing", DENSE_INPUT, Kind.FIND_ALL, false, true),
        new Row("findAllSparse", "z[0-9]{3}q", SPARSE_INPUT, Kind.FIND_ALL, false, true),
        new Row("findAllLatin1", "[a-zA-Z\u00e0-\u00ff]+ement", LATIN1_INPUT, Kind.FIND_ALL, false, true),
        // v2 prefix chains: fold steps before the case-stable needle run
        // (no ip= anywhere — indexOf '=' at vector speed vs the old
        // trigger-sim ladder) and word-gated chains (dense hits with gate
        // walks + budget fallback, and a no-hit scan)
        new Row("prefixFoldNoMatch", "(?i)ip=\\d+", DENSE_INPUT, Kind.FIND, false, true),
        new Row("prefixWordDense", "\\bsinging\\b", DENSE_INPUT, Kind.FIND_ALL, false, true),
        new Row("prefixWordNoMatch", "\\bxylophone\\b", DENSE_INPUT, Kind.FIND, false, true),
        // Codepoint lane: same shapes compiled through the :re2j surface so
        // the gate sees ORIGIN_SIM / the codepoint triggerScan / pair-interior
        // skips — the rungs the C6–C9 folds touch (review item C46).
        new Row("re2jFindAllWide", "\\p{L}{2,}", WIDE_RE2J_INPUT, Kind.FIND_ALL, true, true),
        new Row("re2jScanWideNoMatch", "\\p{L}{2,}x", WIDE_RE2J_INPUT, Kind.FIND, true, false));

    private QuickBench() {
    }

    record Op(String name, LongSupplier fn) {
    }

    public static void main(String[] args) throws Exception {
        List<double[]> scores = new ArrayList<>(); // [index, score]
        List<Op> ops = buildOps();
        Map<String, Long> expected = expectedCounts();
        // warm the control (its own JIT + the thread) so the FIRST op's
        // normalization isn't skewed by a cold ~4x-slower control readout
        for (int i = 0; i < 3; i++) {
            measureControl();
        }
        // TWO passes over all ops, keeping the per-op minimum of
        // (raw / control-before-op): sustained-load frequency drift moves op and
        // control together (the ratio is stable where raw ns/op swings 30-60% on
        // a thermally-throttling laptop), and the two passes cancel per-op wobble
        // (JIT deopt of one op's batch, a stray GC, control outlier). The control
        // is a branch-free char-sum loop over the haystack — engine-independent.
        double[] norm = new double[ops.size()];
        double[] rawBest = new double[ops.size()];
        Arrays.fill(norm, Double.MAX_VALUE);
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < ops.size(); i++) {
                Op op = ops.get(i);
                double control = measureControl();
                double nsPerOp = measure(op.fn(), op.name(), expected.get(op.name()));
                double n = nsPerOp * 1000.0 / control; // x1000: keep %.3f resolution
                if (n < norm[i]) {
                    norm[i] = n;
                    rawBest[i] = nsPerOp;
                }
            }
        }
        long sink = 0;
        for (int i = 0; i < ops.size(); i++) {
            scores.add(new double[]{i, norm[i]});
            sink ^= (long) rawBest[i];
            System.err.printf(Locale.ROOT, "%-34s raw %10.1f ns  norm %8.2f%n", ops.get(i).name(), rawBest[i], norm[i]);
        }
        System.err.println("(sink " + sink + ")");

        StringBuilder json = new StringBuilder("[\n");
        for (int k = 0; k < scores.size(); k++) {
            Op op = ops.get((int) scores.get(k)[0]);
            json.append(String.format(Locale.ROOT,
                "  {\"benchmark\":\"io.github.jemmix.tdfa.bench.QuickBench.%s\",\"primaryMetric\":{\"score\":%.3f}}%s%n",
                op.name(), scores.get(k)[1], k < scores.size() - 1 ? "," : ""));
        }
        json.append("]");
        String out = args.length > 0 ? args[0] : "quickbench.json";
        Path outPath = Path.of(out);
        if (outPath.getParent() != null) {
            Files.createDirectories(outPath.getParent());
        }
        Files.write(outPath, json.toString().getBytes());
        System.err.println("written: " + out);
    }

    // ===== ops (mirror RegressionBench families) =====

    /** What an op does with its pattern: anchored matches(), one find(),
     *  or the find-all count. */
    enum Kind {
        MATCHES, FIND, FIND_ALL
    }

    /** One op row: its name stem, pattern, haystack, shape, and surface
     *  (the :re2j lane rows compile through io.github.jemmix.tdfa.re2j).
     *  {@code jurOracle} = java.util.regex may price the expected result;
     *  the rows whose shape jur cannot price carry the pinned 0. Both the
     *  op list and the expectation table are built from this one table. */
    record Row(String stem, String regex, String input, Kind kind, boolean re2j, boolean jurOracle) {
    }

    static List<Op> buildOps() {
        String compileRe = "(\\w+)@(\\w+)\\.(com|org|net)|#([0-9a-f]{6})|\\bword\\b";

        List<Op> ops = new ArrayList<>();
        for (Row row : ROWS) {
            for (int vm = 0; vm < 2; vm++) {
                boolean isVm = vm == 0;
                String name = row.stem() + (isVm ? ".vm" : ".asm");
                String regex = row.regex();
                String input = row.input();
                Kind kind = row.kind();
                LongSupplier fn;
                if (row.re2j()) {
                    io.github.jemmix.tdfa.re2j.Pattern p =
                        isVm ? io.github.jemmix.tdfa.re2j.Pattern.compile(regex, 0, TdfaRunner::new)
                            : io.github.jemmix.tdfa.re2j.Pattern.compile(regex);
                    fn = kind == Kind.FIND_ALL ? () -> findAll(p, input) : () -> p.matcher(input).find() ? 1 : 0;
                } else {
                    Pattern p = isVm ? Pattern.compile(regex, 0, TdfaRunner::new) : Pattern.compile(regex);
                    fn = switch (kind) {
                        case MATCHES -> () -> p.matches(input) ? 1 : 0;
                        case FIND -> () -> p.matcher(input).find() ? 1 : 0;
                        default -> () -> findAll(p, input);
                    };
                }
                ops.add(new Op(name, fn));
            }
        }
        ops.add(new Op("compile.vm", () -> System.identityHashCode(Pattern.compile(compileRe, 0, TdfaRunner::new))));
        ops.add(new Op("compile.asm", () -> System.identityHashCode(Pattern.compile(compileRe))));
        // re2j shim compile: eager find engine + eagerly compiled anchored-both engine
        ops.add(
            new Op("compile.re2j", () -> System.identityHashCode(io.github.jemmix.tdfa.Pattern.compile(compileRe))));
        return ops;
    }

    static int findAll(Pattern r, String in) {
        int n = 0;
        for (io.github.jemmix.tdfa.core.engine.Matcher m = r.matcher(in); m.find();) {
            n++;
        }
        return n;
    }

    static int findAll(io.github.jemmix.tdfa.re2j.Pattern r, String in) {
        int n = 0;
        for (io.github.jemmix.tdfa.core.engine.Matcher m = r.matcher(in); m.find();) {
            n++;
        }
        return n;
    }

    static String rep(String unit, int len) {
        StringBuilder b = new StringBuilder(len + unit.length());
        while (b.length() < len) {
            b.append(unit);
        }
        return b.toString();
    }

    // ===== measurement =====

    static double measure(LongSupplier op, String name, Long expected) {
        // calibrate: one timed call
        long t0 = System.nanoTime();
        long first = op.getAsLong();
        double single = System.nanoTime() - t0;
        if (expected != null && first != expected) {
            throw new IllegalStateException("WRONG RESULT for " + name + ": " + first + " != expected " + expected);
        }
        int iters = (int) Math.max(1, 2_000_000.0 / Math.max(single, 1)); // ~2 ms worth
        // batches must be >= 0.5 ms so a timer-granularity misread can't zero
        // a micro-batch and poison the min (seen on a 17 ns op: raw "0.0")
        while (iters > 1 && iters * single < 500_000.0) {
            iters *= 2;
        }
        // warmup ~300 ms; verify the count every batch
        runFor(op, iters, 300_000_000L, name, expected);
        // 5 reps ~300 ms, keep the best (lowest per-op time); slow ops get
        // longer batches for stability
        double best = Double.MAX_VALUE;
        for (int r = 0; r < 5; r++) {
            double per = runFor(op, iters, 300_000_000L, name, expected);
            best = Math.min(best, per);
        }
        return best;
    }

    /** Run batches of {@code iters} until {@code budgetNs} elapsed; returns ns/op of the fastest batch. */
    static double runFor(LongSupplier op, int iters, long budgetNs, String name, Long expected) {
        double best = Double.MAX_VALUE;
        int valid = 0;
        int it = iters;
        long start = System.nanoTime();
        long sink = 0;
        while (System.nanoTime() - start < budgetNs) {
            long t0 = System.nanoTime();
            for (int i = 0; i < it; i++) {
                sink ^= op.getAsLong();
            }
            double perBatch = System.nanoTime() - t0;
            if (perBatch < 100_000) {
                // sub-0.1ms batch: either timer noise or the op sped up
                // under JIT past the cold-calibrated batch size — GROW the
                // batch instead of skipping it (the cold single-call
                // calibration in measure() can overshoot iters by 5-10x
                // once warm; skipping every batch then fails the whole
                // measurement, seen on a 15 us op on an M-series Air).
                it = (int) Math.min(1 << 20, it * 2L);
                continue;
            }
            valid++;
            best = Math.min(best, perBatch / it);
            long check = op.getAsLong();
            if (expected != null && check != expected) {
                throw new IllegalStateException(
                    "WRONG RESULT for " + name + " during measurement: " + check + " != " + expected);
            }
        }
        if (sink == 42) {
            System.err.print("");
        } // keep sink alive
        if (valid == 0) {
            // Every batch was skipped as sub-0.1 ms timer noise: reporting the
            // Double.MAX_VALUE sentinel would poison the row (and, in a gated
            // position, the landing baseline) with an unmeasured score.
            throw new IllegalStateException(
                "no valid batch >= 0.1 ms for " + name + " (iters=" + iters + ", budget=" + budgetNs + " ns)");
        }
        return best;
    }

    /**
     * Control workload: sum chars of the haystack in batches sized to ~1-2 ms.
     * JIT-stable, branch-free, engine-independent — used to normalize op scores
     * against machine-frequency drift (see main).
     */
    static double measureControl() {
        String data = SPARSE_INPUT;
        // calibrate batch count for ~1 ms
        long t0 = System.nanoTime();
        long sink = sumChars(data, 8);
        double per8 = System.nanoTime() - t0;
        int batches = (int) Math.max(4, Math.min(2048, 1_000_000.0 / Math.max(per8 / 8, 1) / 8));
        for (int i = 0; i < 20; i++) {
            sink ^= sumChars(data, batches);
        } // warm
        double best = Double.MAX_VALUE;
        for (int r = 0; r < 5; r++) {
            long t1 = System.nanoTime();
            sink ^= sumChars(data, batches);
            double per = (System.nanoTime() - t1) / (double) batches;
            best = Math.min(best, per);
        }
        if (sink == 42) {
            System.err.print("");
        }
        return best; // ns per one haystack pass
    }

    static long sumChars(String s, int batches) {
        long sum = 0;
        for (int b = 0; b < batches; b++) {
            for (int i = 0; i < s.length(); i++) {
                sum += s.charAt(i);
            }
        }
        return sum;
    }

    /** Expected op results (match counts etc.) computed with java.util.regex as the oracle. */
    static Map<String, Long> expectedCounts() {
        Map<String, Long> m = new HashMap<>();
        for (Row row : ROWS) {
            Long expected;
            if (!row.jurOracle()) {
                expected = 0L;
            } else {
                switch (row.kind()) {
                    case MATCHES -> expected =
                        java.util.regex.Pattern.compile(row.regex()).matcher(row.input()).matches() ? 1L : 0L;
                    case FIND_ALL -> expected = jurFindAll(row.regex(), row.input());
                    default -> expected = jurFind(row.regex(), row.input());
                }
            }
            m.put(row.stem() + ".vm", expected);
            m.put(row.stem() + ".asm", expected);
        }
        return m;
    }

    static long jurFind(String re, String in) {
        return java.util.regex.Pattern.compile(re).matcher(in).find() ? 1L : 0L;
    }

    static long jurFindAll(String re, String in) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(re).matcher(in);
        long n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }
}
