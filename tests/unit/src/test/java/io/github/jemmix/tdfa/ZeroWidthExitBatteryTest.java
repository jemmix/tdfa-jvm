package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.asm.TdfaAsmBackend;
import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.compile.PatternMatcher;
import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.determinize.Determinizer;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.engine.WholeEngine;
import io.github.jemmix.tdfa.core.report.CompileObserver;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;
import io.github.jemmix.tdfa.core.unicode.UnicodeProviders;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Finding 2 (campaign 2026-10-16) spec + corpus — the bounded-quantifier
 * zero-width-exit rule. java.util.regex compiles {@code {n,m}} / {@code {n,}}
 * over a body that can match empty through a choice point as
 * {@code Prolog}+{@code Loop}; the Loop guard {@code i > locals[begin]}
 * forces the loop to EXIT after any zero-width iteration — even under
 * {@code cmin} (the count check sits inside the guard, so exiting with
 * fewer iterations is legal). The structural desugar's concatenated copies
 * admit {@code [ε, consume]} paths java's backtracker never explores —
 * the {@code (\A|.?o*.){3}} matches() divergences. The fix
 * ({@code Ast.Repeat.zeroWidthExit} → the NFA builder's BOUNDED_ZWE
 * split) re-routes each copy's pure-ε completions to the quantifier exit.
 * The battery in {@code zwexit-battery.tsv} is the replayable
 * expected-value data: ε-able branch first/last &times; {@code \b}-omni
 * &times; {@code {2}}/{@code {3}}/{@code {0,2}}/{@code {1,2}}/
 * {@code {2,3}}/{@code {2,4}} &times; lazy &times; non-capturing/nested
 * &times; consuming-body and all-zero-width-deterministic controls
 * (java's GroupCurly COMMITS those — no guard), each row carrying the
 * JUR protocol (recorded from a live JDK) and the RE2 protocol (recorded
 * from the re2j surface, both tiers agreeing). Contracts, mirroring
 * {@link Family6BatteryTest}:
 *
 * <ul>
 * <li><b>The data is the live JDK.</b> The recorded JUR column is
 *     re-verified against a live {@code java.util.regex} on every run.</li>
 * <li><b>Both facade lanes are pinned.</b> The shipped default answers
 *     exactly the recorded JUR column, the re2j surface exactly the
 *     recorded RE2 column — on BOTH tiers (and CharSequence wrappers).
 *     The RE2 column IS the lane-unchanged contract: the re2j surface's
 *     structural reading keeps the permissive copies, so its artifacts
 *     stay bit-identical through the fix.</li>
 * <li><b>The JUR lane holds on every rung.</b> Forced-strategy audit:
 *     every battery row through ORIGIN_SIM/RAW_SCAN/WALK_RESTART.</li>
 * </ul>
 */
class ZeroWidthExitBatteryTest {

    record Row(String id, String pattern, String input, String jur, String re2) {
    }

    static Stream<Row> rows() {
        List<Row> out = new ArrayList<>();
        for (String[] f : OracleKit.rows("/zwexit-battery.tsv", 5)) {
            out.add(new Row(f[0], f[1], OracleKit.unescape(f[2]), f[3], f[4]));
        }
        return out.stream();
    }

    // ===== 1. the data is the live JDK =====

    @ParameterizedTest
    @MethodSource("rows")
    void recordedJurColumnMatchesTheLiveJdk(Row r) {
        assertThat(OracleKit.battery(java.util.regex.Pattern.compile(r.pattern), r.input))
            .as("%s: live JDK vs recorded JUR column /%s/", r.id, r.pattern).isEqualTo(r.jur);
    }

    // ===== 2. both facade lanes are pinned on both tiers =====

    @ParameterizedTest
    @MethodSource("rows")
    void facadeDefaultPinsTheJurProtocol(Row r) {
        OracleKit.assertFacadeBattery(r.id, "default", "JUR", r.pattern,
            pattern -> (TDFAPattern) io.github.jemmix.tdfa.Pattern.compile(pattern),
            pattern -> (TDFAPattern) io.github.jemmix.tdfa.Pattern.compile(pattern, 0, TdfaRunner::new), r.input,
            r.jur);
    }

    @ParameterizedTest
    @MethodSource("rows")
    void re2SurfacePinsTheRecordedProtocol(Row r) {
        OracleKit.assertFacadeBattery(r.id, "RE2", "RE2", r.pattern,
            pattern -> (TDFAPattern) io.github.jemmix.tdfa.re2j.Pattern.compile(pattern),
            pattern -> (TDFAPattern) io.github.jemmix.tdfa.re2j.Pattern.compile(pattern, 0, TdfaRunner::new), r.input,
            r.re2);
    }

    // ===== 3. the JUR lane holds on every rung =====

    @ParameterizedTest
    @MethodSource("rows")
    void jurLaneRungAndWrapperAudit(Row r) {
        OracleKit.auditBattery(r.id, r.pattern, r.input);
    }
}
