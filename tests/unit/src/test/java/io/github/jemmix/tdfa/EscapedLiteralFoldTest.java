package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A literal read through an escape folds under {@code (?i)} exactly as the
 * raw literal does — every escape spelling, both fold universes, both
 * engine tiers, each cell also asked of the live {@code java.util.regex}.
 * Before the fix the escape paths built a plain atom and skipped the
 * fold: {@code (?i)\u0041} did not match {@code "a"} (5 880 of the JDK's
 * CaseFoldingTest errors — docs/jdk-suite-triage.md, G7).
 */
class EscapedLiteralFoldTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** The spellings of one code point java's escapes allow. */
    private static List<String> spellings(int cp) {
        String hex2 = String.format("%02x", cp);
        String hex4 = String.format("%04X", cp);
        List<String> out = new ArrayList<>(List.of("\\x" + hex2, "\\x{" + Integer.toHexString(cp) + "}"));
        if (cp <= 0xFFFF) {
            out.add("\\u" + hex4);
        } else {
            // the two-unit spelling of a supplementary
            out.add("\\u" + String.format("%04X", (int) Character.highSurrogate(cp)) + "\\u"
                + String.format("%04X", (int) Character.lowSurrogate(cp)));
        }
        if (cp > 0x7F) {
            // an identity escape; the ASCII letters are escapes/anchors of their own
            out.add("\\" + new String(Character.toChars(cp)));
        }
        return out;
    }

    /** A code point, its folding partner, and a character outside the orbit. */
    record Orbit(int cp, int partner, int outside) {
        @Override
        public String toString() {
            return "U+" + Integer.toHexString(cp).toUpperCase();
        }
    }

    static Stream<Arguments> cells() {
        List<Orbit> orbits =
            List.of(new Orbit(0x41, 0x61, 0x62), new Orbit(0x5A, 0x7A, 0x62), new Orbit(0xC0, 0xE0, 0x62),
                new Orbit(0x141, 0x142, 0x62), new Orbit(0x107, 0x106, 0x62), new Orbit(0x3A9, 0x3C9, 0x62),
                new Orbit(0x1E9E, 0xDF, 0x62), new Orbit(0x3C3, 0x3C2, 0x62), new Orbit(0x130, 0x69, 0x62),
                new Orbit(0x10400, 0x10428, 0x62), new Orbit(0x1F600, 0x1F600, 0x62), new Orbit(0x30, 0x30, 0x62));
        List<Arguments> cells = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (Orbit orbit : orbits) {
                for (String spelling : spellings(orbit.cp)) {
                    for (String flags : List.of("", "i", "iu")) {
                        cells.add(Arguments.of(new Cell("(?" + flags + ")" + spelling, orbit), factory));
                    }
                }
            }
        }
        return cells.stream();
    }

    record Cell(String pattern, Orbit orbit) {
        @Override
        public String toString() {
            return pattern + " (" + orbit + ")";
        }
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("cells")
    void foldsAsTheRawLiteralDoes(Cell cell, RegexEngineFactory factory) {
        String partner = new String(Character.toChars(cell.orbit().partner()));
        String outside = new String(Character.toChars(cell.orbit().outside()));
        java.util.regex.Pattern oracle = java.util.regex.Pattern.compile(cell.pattern());
        boolean live = oracle.matcher(partner).matches();
        // A raw non-alphanumeric has no orbit; the digits have none either.
        assertThat(Pattern.compile(cell.pattern(), 0, factory).matcher(partner).matches()).as("partner of " + cell)
            .isEqualTo(live);
        assertThat(Pattern.compile(cell.pattern(), 0, factory).matcher(outside).matches())
            .as("outside the orbit of " + cell).isEqualTo(oracle.matcher(outside).matches());
    }
}
