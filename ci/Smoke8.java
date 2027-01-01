import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.asm.TdfaAsmBackend;
import io.github.jemmix.tdfa.core.compile.PatternMatcher;
import io.github.jemmix.tdfa.core.determinize.Determinizer;
import io.github.jemmix.tdfa.core.dfa.StreamMatcher;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.engine.ChunkSources;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import io.github.jemmix.tdfa.core.engine.MatchScratch;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

/**
 * JDK 8 runtime smoke for the Java 8 floor modules (CI job jars-and-tests).
 * Compiled AND run on a real JDK 8 against the
 * core, asm, facade, and re2j-surface jars — the four modules that ship
 * Java 8 bytecode. The facade's and the re2j surface's only runtime
 * dependencies are core and asm (plus asm 9.9.1 itself, major 49), so the
 * whole public API loads and runs on 8: the user tier
 * (Pattern/PatternMatcher, both surfaces — default engine path generates
 * the per-pattern ASM shell on the JDK 8 runtime, emitted V1_8) plus the
 * core-tier pipeline directly (parse/TNFA/TDFA, the table interpreter
 * TdfaRunner). the testlib pikesim reference and the unicode data modules ship Java 25
 * bytecode and cannot load on 8 by design. Exits non-zero on any mismatch.
 *
 * <p>Deliberately plain Java 8: no var, no records, no factory methods.
 */
public class Smoke8 {

    private static int failures = 0;

    public static void main(String[] args) {
        System.out.println("java.version = " + System.getProperty("java.version"));
        // CI runs this on a real JDK 8; the guard makes any accidental
        // modern-JVM run LOUD. -Dsmoke8.relax=true is for local dry-runs only.
        boolean relaxed = Boolean.getBoolean("smoke8.relax");
        if (!relaxed && !System.getProperty("java.specification.version").startsWith("1.8")) {
            throw new IllegalStateException("this smoke must run on a JDK 8 runtime");
        }

        // Core-tier pipeline: parse -> TNFA -> TDFA (leftmost-first).
        Tnfa nfa = Tnfa.compile("(\\w+)-(\\d+)");
        Tdfa tdfa = Determinizer.compile(nfa);
        expect("groupCount", tdfa.groupCount(), 2);

        // --- interpreter tier (core) ---
        smoke(new TdfaRunner(tdfa), "interp");

        // --- ASM tier: generated per-pattern class on a JDK 8 runtime ---
        RegexEngine generated = TdfaAsmBackend.generate(tdfa);
        smoke(generated, "asm");

        // --- case folding path ((?i) inline-flag prefix, core tables) ---
        RegexEngine ci = new TdfaRunner(Determinizer.compile(Tnfa.compile("(?i)stra\u00dfe")));
        expect("ci real", ci.matches("STRA\u00dfE"), true);
        expect("ci neg", ci.matches("strasse"), false);

        // --- findAll iteration (default method over match()) ---
        int count = 0;
        for (MatchResult m : generated.findAll("a-1 b-22 c-333")) {
            count++;
        }
        expect("findAll count", count, 3);

        // --- facade tier: the public Pattern API on a JDK 8 runtime ---
        // Default compile path emits the per-pattern ASM shell HERE, inside
        // Pattern.compile() — so this also proves generated shells link and
        // run against the Java 8 facade classes.
        Pattern p = Pattern.compile("(\\w+)-(\\d+)");
        PatternMatcher m = p.matcher("order-77!");
        expect("facade find", m.find(), true);
        expect("facade g1", m.group(1), "order");
        expect("facade g2", m.group(2), "77");
        expect("facade matches", Pattern.matches("[a-z]+-\\d+", "abc-9"), true);
        expect("facade matches neg", Pattern.matches("[a-z]+-\\d+", "x abc-9"), false);
        expect("facade programSize", p.programSize() > 0, true);
        // Same output java.util.regex gives: the matches are consumed as
        // separators, so the segments are "", " ", " " (trailing "" dropped).
        String[] parts = p.split("a-1 b-22 c-333");
        expect("facade split len", parts.length, 3);
        expect("facade split [0]", parts.length > 0 ? parts[0] : null, "");
        expect("facade split [1]", parts.length > 1 ? parts[1] : null, " ");
        expect("facade split [2]", parts.length > 2 ? parts[2] : null, " ");

        // --- re2j surface tier: the other Pattern, same runtime ---
        // The RE2-lineage reading is baked in (no preset bits): a$ matches
        // at end of text only — the jur facade default below answers the
        // java.util.regex reading (before a final terminator too).
        io.github.jemmix.tdfa.re2j.Pattern r = io.github.jemmix.tdfa.re2j.Pattern.compile("a$");
        expect("re2j find eot", r.matcher("a\n").find(), false);
        expect("re2j find", r.matcher("a").find(), true);
        PatternMatcher rm = io.github.jemmix.tdfa.re2j.Pattern.compile("(\\w+)-(\\d+)").matcher("order-77!");
        expect("re2j find g", rm.find(), true);
        expect("re2j g1", rm.group(1), "order");
        expect("re2j jur contrast", io.github.jemmix.tdfa.Pattern.compile("a$").matcher("a\n").find(), true);

        // --- streaming input: chunked matching over a UTF-8 stream ---
        // The streaming surface runs on the Java 8 floor end-to-end:
        // adapter (incremental decode), both facades, both engine tiers.
        ByteArrayInputStream utf8 = new ByteArrayInputStream("id-42, key-7!".getBytes(StandardCharsets.UTF_8));
        StreamMatcher sm = p.streamingMatcher(ChunkSources.utf8(utf8, 3));
        int streamMatches = 0;
        String firstGroup = null;
        while (sm.next()) {
            if (streamMatches == 0) {
                firstGroup = sm.group(1);
            }
            streamMatches++;
        }
        expect("stream matches", streamMatches, 2);
        expect("stream group", firstGroup, "id");
        StreamMatcher smVm = io.github.jemmix.tdfa.re2j.Pattern.compile("(\\w+)-(\\d+)")
            .streamingMatcher(ChunkSources.of(new StringBuilder("order-77!")));
        expect("re2j stream find", smVm.next(), true);
        expect("re2j stream g1", smVm.group(1), "order");
        expect("re2j stream end", smVm.next(), false);

        if (failures > 0) {
            System.err.println("SMOKE8 FAILURES: " + failures);
            System.exit(1);
        }
        System.out.println("SMOKE8 OK");
    }

    /** Same battery against both engine implementations. */
    private static void smoke(RegexEngine e, String tag) {
        expect(tag + " find", e.find("order-77!"), true);
        expect(tag + " find neg", e.find("no dash here"), false);
        expect(tag + " matches", e.matches("abc-9"), true);
        expect(tag + " matches neg", e.matches("x abc-9"), false);
        MatchResult m = e.match("id-42!", 0, new MatchScratch());
        expect(tag + " match nonnull", m != null, true);
        if (m != null) {
            expect(tag + " g1", sub("id-42!", m.start(1), m.end(1)), "id");
            expect(tag + " g2", sub("id-42!", m.start(2), m.end(2)), "42");
        }
        expect(tag + " programSize", e.programSize() > 0, true);
    }

    private static String sub(String s, int start, int end) {
        return s.substring(start, end);
    }

    private static void expect(String what, Object actual, Object expected) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            failures++;
            System.err.println("FAIL " + what + ": expected " + expected + ", got " + actual);
        }
    }
}
