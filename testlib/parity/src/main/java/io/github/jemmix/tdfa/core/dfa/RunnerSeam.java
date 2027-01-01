package io.github.jemmix.tdfa.core.dfa;

import io.github.jemmix.tdfa.core.ast.Alphabet;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner.Seam;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner.Strategy;
import io.github.jemmix.tdfa.core.engine.MatchScratch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The runner's test seam: the two instruments the test suites fit into the
 * shipped interpreter, which {@link TdfaRunner#trace} and its String
 * {@code find()}/{@code match()} entries consult through
 * {@code TdfaRunner.SEAM}. Lives in this package (test sources only) so it
 * can call the runner's walk and scan rungs; the shipped runner carries
 * nothing but the null check. Never installed outside a test JVM.
 *
 * <ul>
 *   <li><b>Strategy trace</b> (StrategyConformanceTest, PrefixScanTest, the
 *       fuzzers): records which branch of the search ladder served each
 *       entry call. Enabled by {@code -Dtdfa.trace.strategy=true} at startup
 *       or at runtime through {@link #setTracing(boolean)}; read and cleared
 *       per thread with {@link #traceSnapshot()}.</li>
 *   <li><b>Forced rung</b> (the fuzzers' cross-rung differential): starts the
 *       VM search ladder AT a given rung instead of at the top — every rung at
 *       or above the forced one is skipped, rungs below it still run (their
 *       natural fall-through, budgets included). Only the three
 *       complete-search rungs are forceable: any of them can answer any
 *       find() alone, so a forced run must return exactly what the natural
 *       ladder returns — the invariant the fuzzer checks per case. ORIGIN_SIM
 *       is valid only on fastPath DFAs (mask-free simulation) and degrades to
 *       the trigger scan otherwise. The ASM tier ignores the hook entirely:
 *       its emitted ladder is frozen at compile time, and parity is preserved
 *       because both ladders must agree with the oracle anyway.</li>
 * </ul>
 */
public final class RunnerSeam implements Seam {

    /** Origin-sim budget before falling back to the trigger/restart ladder
     *  below it (the natural ladder's {@code LSS_BUDGET_CHARS}). */
    private static final int LSS_BUDGET_CHARS = 4096;

    private static final RunnerSeam INSTANCE = new RunnerSeam();

    private static final AtomicBoolean TRACING = new AtomicBoolean(Boolean.getBoolean("tdfa.trace.strategy"));

    private static final ThreadLocal<ArrayList<Strategy>> TRACE_BUF = ThreadLocal.withInitial(ArrayList::new);

    private static final ThreadLocal<Strategy> FORCED = new ThreadLocal<>();

    static {
        if (TRACING.get()) {
            install();
        }
    }

    private RunnerSeam() {
    }

    /** Arm the runner's seam (idempotent; stays armed for the JVM's life). */
    private static void install() {
        TdfaRunner.SEAM = INSTANCE;
    }

    /** Enable/disable strategy tracing at runtime (conformance-test hook). */
    public static void setTracing(boolean on) {
        TRACING.set(on);
        install();
    }

    /** Snapshot and clear this thread's recorded strategy sequence. */
    public static List<Strategy> traceSnapshot() {
        ArrayList<Strategy> buf = TRACE_BUF.get();
        List<Strategy> out = Collections.unmodifiableList(new ArrayList<>(buf));
        buf.clear();
        return out;
    }

    /**
     * Force this thread's VM search entries to start at {@code s} (null =
     * natural ladder). Not consulted by the ASM backend or the anchored
     * entries ({@code matches()}/{@code lookingAt()}); callers must clear it
     * in a {@code finally}.
     */
    public static void setForcedStrategy(Strategy s) {
        if (s != null) {
            install();
        }
        FORCED.set(s);
    }

    @Override
    public void trace(Strategy s) {
        if (TRACING.get()) {
            TRACE_BUF.get().add(s);
        }
    }

    @Override
    public Strategy forced() {
        return FORCED.get();
    }

    /**
     * Forced-strategy search: answers the same question as the two natural
     * String ladders but ENTERS at the forced rung, keeping the natural
     * fall-through below it. Every path must return exactly what the
     * natural ladder returns — the equivalence the fuzzer asserts per case.
     * ({@code force} is non-null: the runner calls only after {@link #forced}
     * named a rung.)
     */
    @Override
    public MatchHolder search(TdfaRunner runner, String input, int from, int to, MatchScratch sc) {
        Strategy force = FORCED.get();
        if (sc == null) {
            sc = new MatchScratch();
        }
        switch (force) {
            case ORIGIN_SIM -> {
                if (runner.fastPath && runner.scanSkipsPairs) {
                    // Verbatim rung 2 of runStringExtractFast: budgeted sim
                    // with the live-set handoff to the trigger on exhaustion
                    // (one pass, see originSimRungTop), exact walk, defensive
                    // restart. (The prefix/candidate scans above it are
                    // skipped — the sim is a complete search on its own.)
                    TdfaRunner.trace(Strategy.ORIGIN_SIM);
                    int leftmost = runner.originSimRungTop(input, from, to, LSS_BUDGET_CHARS, sc);
                    if (leftmost < 0) {
                        return null;
                    }
                    MatchHolder h = runner.tryStartFast(input, leftmost, to, sc);
                    if (h != null) {
                        return h;
                    }
                    TdfaRunner.trace(Strategy.WALK_RESTART);
                    return runner.restartExtract(input, leftmost + 1, to, from, sc);
                }
                // The mask-free sim is fastPath-only; degrade to the trigger
                // scan (the generic ladder's complete search).
                return rawScan(runner, input, from, to, sc);
            }
            case RAW_SCAN -> {
                return rawScan(runner, input, from, to, sc);
            }
            default -> {
                return forcedRestart(runner, input, from, to, sc);
            }
        }
    }

    private static MatchHolder rawScan(TdfaRunner runner, String input, int from, int to, MatchScratch sc) {
        // The lane's own trigger rung: the codepoint memo under
        // CODEPOINT_BOUNDARIES, the unit raw scan (interior seeds, see
        // unitTrigger) under unit semantics — both bound the restart loop to
        // the kill-point window below, mirroring the natural ladder's routing.
        int w =
            runner.scanSkipsPairs ? runner.triggerScan(input, from, to, sc) : runner.unitTrigger(input, from, to, sc);
        if (w < 0) {
            return null;
        }
        // The caller's `from` gets the same unguarded exact walk the natural
        // ladders give it first (mid-pair starts included — find(int) can
        // land there); the restart loop then resumes at max(from+1, w),
        // mirroring the generic ladder's `from = w-1; loop from from+1` —
        // which never walks w-1 itself, a potential pair interior.
        TdfaRunner.trace(Strategy.EXACT_FROM);
        MatchHolder h =
            runner.fastPath ? runner.tryStartFast(input, from, to, sc) : runner.extractFrom(input, from, to, sc);
        if (h != null) {
            return h;
        }
        TdfaRunner.trace(Strategy.WALK_RESTART);
        return windowedRestarts(runner, input, from, w, runner.absBeginBound ? from : to, to, sc);
    }

    /**
     * The restart floor under a forced entry: an exact walk at every viable
     * start. {@code from} itself is walked even when it sits inside a
     * surrogate pair, mirroring the EXACT_FROM-at-from call every natural
     * ladder makes; later starts keep the pair-interior guard. Viable is
     * decided by the kill-point window — the same scan every natural restart
     * site consults (triggerScan/unitTrigger, the #76/#77 bound): no accept
     * live anywhere proves no match at all, and every surviving configuration
     * started at or after {@code W}, so starts below {@code W} are provably
     * dead walks. Without it the floor is n restarts x O(n) walks — the
     * campaign 2026-10-24 finding-4 family ($/\B/^ gates after unbounded
     * class-plus on stretched no-match inputs) spent 20–36 s here per find,
     * tripping the 10 s watchdog as HANG_ENGINE; the windowed floor answers
     * in one scan plus the surviving window's walks.
     */
    private static MatchHolder forcedRestart(TdfaRunner runner, String input, int from, int to, MatchScratch sc) {
        TdfaRunner.trace(Strategy.WALK_RESTART);
        MatchHolder h =
            runner.fastPath ? runner.tryStartFast(input, from, to, sc) : runner.extractFrom(input, from, to, sc);
        int maxStart = runner.absBeginBound ? from : to;
        if (h != null || maxStart == from) {
            return h;
        }
        int w =
            runner.scanSkipsPairs ? runner.triggerScan(input, from, to, sc) : runner.unitTrigger(input, from, to, sc);
        return w < 0 ? null : windowedRestarts(runner, input, from, w, maxStart, to, sc);
    }

    /** Exact walks from every viable start of the kill-point window —
     *  {@code [max(from + 1, w), maxStart]}, the pair-interior guard kept
     *  (the forced entries' restart loop). */
    private static MatchHolder windowedRestarts(TdfaRunner runner, String input, int from, int w, int maxStart, int to,
        MatchScratch sc) {
        for (int s = Math.max(from + 1, w); s <= maxStart; s++) {
            if (!runner.scanSkipsPairs || !Alphabet.pairInterior(input, s)) {
                MatchHolder h = runner.extractWalkAt(input, s, to, sc);
                if (h != null) {
                    return h;
                }
            }
        }
        return null;
    }
}
