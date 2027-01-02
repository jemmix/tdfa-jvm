package io.github.jemmix.tdfa.core.dfa;

import io.github.jemmix.tdfa.core.budget.Budgets;
import io.github.jemmix.tdfa.core.budget.UnsupportedPatternException;
import io.github.jemmix.tdfa.core.budget.WorkMeter;
import io.github.jemmix.tdfa.core.determinize.Determinizer;
import io.github.jemmix.tdfa.core.parser.PatternSyntaxException;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;
import io.github.jemmix.tdfa.core.unicode.UnicodeProviders;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The artifact checks over the suites' pattern corpus. The structural walk
 * ({@link TdfaArtifactVerifier}) used to run inside the {@code Tdfa}
 * constructor on every compile, re-checking the compiler's own output; it
 * now runs here instead. The corpus is every string literal of the test
 * sources of the unit suite and the two parity suites (most patterns the
 * suites compile are literals there; the generated ones draw from the same
 * vocabulary). Each literal goes through the determinizer entries the
 * pipeline has — pruned, multi-valued, whole-side, leftmost-longest,
 * unpruned — for the plain pattern and then under case-insensitive folding.
 * Rejections (syntax, budget) are skipped; a malformed artifact fails.
 *
 * <p>The corpus holds the suites' deliberate compile-time bombs (nested
 * counted repeats with tens of thousands of states, seconds per compile).
 * A literal that has already spent {@link #LANE_CAP_NANOS} on its lanes
 * keeps the artifacts checked so far and skips the rest, so the bombs cost
 * their first lane or two, not seven.
 */
class TdfaArtifactSweepTest {

    /** The per-compile work budget, as the pipeline's own default. */
    private static final Supplier<WorkMeter> METER = () -> new WorkMeter(Budgets.compileComputeTicks());

    private static final long LANE_CAP_NANOS = 150_000_000L;

    private static final Pattern LITERAL = Pattern.compile("\"(?:\\\\.|[^\"\\\\\n])*\"");

    @Test
    void everyCorpusArtifactIsWellFormed() throws IOException {
        Set<String> corpus = corpus();
        assertThat(corpus).as("distinct literals harvested from the test sources").hasSizeGreaterThan(2000);
        int[] compiled = {0};
        int[] rejected = {0};
        List<String> failures = new ArrayList<>();
        for (String lit : corpus) {
            long t0 = System.nanoTime();
            for (boolean folded : new boolean[]{false, true}) {
                String src = folded ? "(?i)" + lit : lit;
                Tnfa nfa;
                try {
                    nfa = Tnfa.compile(src, false, false, UnicodeProviders.get(), null, METER.get());
                } catch (PatternSyntaxException | UnsupportedPatternException e) {
                    rejected[0]++;
                    continue;
                }
                Tnfa parsed = nfa;
                for (Supplier<Tdfa> lane : lanes(src, parsed, folded)) {
                    check(lane, src, compiled, rejected, failures);
                    if (System.nanoTime() - t0 > LANE_CAP_NANOS) {
                        break;
                    }
                }
            }
        }
        assertThat(compiled[0]).as("artifacts checked").isGreaterThan(5000);
        assertThat(failures).as("malformed artifacts (pattern -> verifier failure)").isEmpty();
        System.out.println("artifact sweep: " + corpus.size() + " literals, " + compiled[0] + " artifacts verified, "
            + rejected[0] + " rejected compiles");
    }

    /** The determinizer entries in the pipeline's order of use; the pruned
     *  and multi-valued ones repeat under folding. */
    private static List<Supplier<Tdfa>> lanes(String src, Tnfa nfa, boolean folded) {
        List<Supplier<Tdfa>> out = new ArrayList<>();
        out.add(() -> Determinizer.compile(nfa, false, null, METER.get()));
        out.add(() -> {
            Tnfa multi = Tnfa.compileMulti(src, false, UnicodeProviders.get(), null, METER.get());
            return Determinizer.compile(multi, false, null, METER.get());
        });
        if (!folded) {
            out.add(() -> Determinizer.compileWithWholeSide(nfa, false, null, METER.get()));
            out.add(() -> Determinizer.compile(nfa, true, null, METER.get()));
            out.add(() -> Determinizer.compileUnpruned(nfa, false, null, METER.get()));
        }
        return out;
    }

    /** One lane: a rejected compile (budget, a lane-specific limit) has no
     *  artifact to check; anything else propagates. */
    private static void check(Supplier<Tdfa> lane, String src, int[] compiled, int[] rejected, List<String> failures) {
        Tdfa t;
        try {
            t = lane.get();
        } catch (PatternSyntaxException | UnsupportedPatternException e) {
            rejected[0]++;
            return;
        }
        compiled[0]++;
        try {
            TdfaArtifactVerifier.verify(t);
        } catch (RuntimeException e) {
            failures.add(src + " -> " + e);
        }
    }

    /** Every string literal in the unit and parity suites' test sources (and
     *  their small text resources), Java-unescaped, in first-seen order. */
    private static Set<String> corpus() throws IOException {
        Set<String> out = new LinkedHashSet<>();
        for (String root : new String[]{//
            "src/test/java", "../parity/re2j/src/test/java", "../parity/rebar/src/test/java", //
            "src/test/resources", "../parity/re2j-suite/src/test/resources"}) {
            Path dir = Paths.get(root);
            if (!Files.isDirectory(dir)) {
                continue;
            }
            List<Path> files = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(f -> Files.isRegularFile(f)).forEach(files::add);
            }
            Collections.sort(files);
            for (Path f : files) {
                String name = f.getFileName().toString();
                if (!(name.endsWith(".java") || name.endsWith(".tsv") || name.endsWith(".dat"))) {
                    continue;
                }
                Matcher m = LITERAL.matcher(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
                while (m.find()) {
                    out.add(unescape(m.group()));
                }
            }
        }
        return out;
    }

    /** The Java escapes that change what the pattern text is. */
    private static String unescape(String quoted) {
        String s = quoted.substring(1, quoted.length() - 1);
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                b.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 'n' :
                    b.append('\n');
                    break;
                case 't' :
                    b.append('\t');
                    break;
                case 'r' :
                    b.append('\r');
                    break;
                case 'f' :
                    b.append('\f');
                    break;
                case 'b' :
                    b.append('\b');
                    break;
                case 'u' :
                    if (i + 4 < s.length()) {
                        b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                        i += 4;
                    } else {
                        b.append('u');
                    }
                    break;
                default :
                    b.append(n); // \\ \" \' and everything else: drop the backslash
            }
        }
        return b.toString();
    }
}
