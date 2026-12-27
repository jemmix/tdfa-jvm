package io.github.jemmix.tdfa.parity;

import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

/**
 * Backreference parity: re2j has no backreferences (linear-time engine), and
 * neither do we — every backref spelling must reject in BOTH engines at
 * compile time, never parse as something else. The adjacent non-reject
 * surface is pinned too: multi-digit and octal escapes ({@code \10},
 * {@code \12}) stay octal character escapes regardless of how many groups
 * precede them, and {@code \8}/{@code \9} (never backrefs in any engine)
 * reject.
 *
 * <p>Jur twins: the JDK oracle ACCEPTS backreferences — the rejections pin
 * as the documented accept/reject divergence (DFA discipline,
 * {@link JurOracle#assertDivergentReject}), and the jur lane now applies
 * java's own digit-escape PRECEDENCE (live-JDK probed): every
 * {@code \1}-{\@code \9}-led escape is the backreference reading there
 * ({@code (a)\10} = backref-1 + literal {@code 0}; even dangling
 * {@code (a)\2}, {@code \8} compile), so all of them reject loudly as
 * unsupported — the octal fallback for the multi-digit spellings stays on
 * the :re2j facade only, and in a class the JDK rejects every digit
 * escape except the {@code \0}-led octal forms (bare {@code [\0]} is an
 * octal error there — mirrored).
 */
class BackrefParityTest {

    /** [name, pattern, input, re2j lane, jur lane]: each lane names the
     *  assertion the cell runs there (see {@link ParityCells#check}), {@code "-"} when
     *  the cell is not pinned on that lane; no jur column = both lanes alike. */
    static final String[][] CELLS = {
        // ---- every backref spelling rejects in both engines ----
        {"plainBackrefRejects#1", "(a)\\1", "", "reject", "divReject"}, // JDK: backref; us: reject
        {"plainBackrefRejects#2", "(a)\\1x", "", "reject", "-"},
        {"backrefBeyondGroupCountRejects#1", "(a)\\2", "", "reject", "-"},
        {"backrefBeyondGroupCountRejects#2", "((a)\\2)", "", "reject", "-"},
        {"forwardBackrefRejects#1", "\\1(a)", "", "reject", "divReject"}, // JDK compiles (forward ref)
        {"forwardBackrefRejects#2", "(?:\\1a)*", "", "reject", "-"},
        {"multipleBackrefsReject", "(a)(b)\\2\\1", "", "reject", "divReject"},
        {"quantifiedBackrefRejects#1", "(a)\\1?", "", "reject", "divReject"},
        {"quantifiedBackrefRejects#2", "(a)\\1*", "", "reject", "-"}, {"backrefInClassRejects", "[\\1]", "", "reject"},
        {"namedBackrefRejects#1", "(?<n>a)\\k<n>", "", "reject", "divReject"}, // \k<n>: JDK rejects too — but as a
        {"namedBackrefRejects#2", "\\k<n>", "", "reject"}, // shared malformed spelling
        {"namedBackrefRejects#3", "(a)\\k<n>", "", "reject", "-"},
        {"gEscapeBackrefRejects#1", "\\g{1}", "", "reject", "-"},
        {"gEscapeBackrefRejects#2", "(a)\\g{1}", "", "reject", "-"},
        // ---- the octal fallback next to capturing groups ----
        // \1..\7 always reject (above); \10 and up never become "backref 1
        // followed by literal" or "group 10" — they are octal character escapes
        // exactly when re2j says so, groups present or not.
        {"multiDigitEscapeStaysOctal#1", "(a)\\10", "a\b", "find", "divReject"}, // \10 = octal 8 = backspace | JDK: backref-1 + '0'
        {"multiDigitEscapeStaysOctal#2", "(a)\\10", "a\n", "find", "-"}, // not newline: no match
        {"multiDigitEscapeStaysOctal#3", "(a)(b)\\12", "ab\n", "find", "divReject"}, // \12 = octal 10 = \n | JDK: backref-1 + '2'
        {"eightAndNineReject#1", "\\8", "", "reject", "divReject"}, // no group, no octal: invalid | JDK: backref-8; us: reject
        {"eightAndNineReject#2", "\\9", "", "reject", "divReject"},
        {"nulEscapeMatchesNul", "\\0", "\0", "find", "reject"},
        // ---- jur-lane-only cells ----
        /**
        * Jur twin: the JDK accepts every backref spelling (divergence pinned);
        * the named-backref {@code \k<n>} spelling it shares with re2j — both
        * reject; the octal fallback agrees except the {@code (a)\10} reading
        * (the JDK prefers the backref-1 + literal interpretation there, so
        * those cells stay RE2-lane-pinned).
        */
        {"jurTwin#1", "\\101", "", "-", "divReject"}, // JDK: backref-1 + "01"
        /** Jur class twins (live-JDK probed): java rejects every digit escape
        *  in a class except the {@code \0}-led octal forms — {@code [\1]},
        *  {@code [\10]}, {@code [\8]} and bare {@code [\0]} are all illegal
        *  there. The re2j facade keeps its octal/NUL readings (pinned above
        *  via the re2j oracle). */
        {"jurClassDigitEscapesMirrorTheJdk#1", "[\\10]", "", "-", "reject"},
        {"jurClassDigitEscapesMirrorTheJdk#2", "[\\77]", "", "-", "reject"},
        {"jurClassDigitEscapesMirrorTheJdk#3", "[\\8]", "", "-", "reject"},
        {"jurClassDigitEscapesMirrorTheJdk#4", "[\\0]", "", "-", "reject"}, // java: illegal octal escape
        {"jurClassDigitEscapesMirrorTheJdk#5", "[\\05]", "\u0005", "-", "find"}, // \0-led octal agrees
        {"jurClassDigitEscapesMirrorTheJdk#6", "[\\012]", "\n", "-", "find"},};

    /** Every {@link #CELLS} row pinned on the re2j lane, each on both engine factories. */
    static Stream<Arguments> re2jCells() {
        return ParityCells.grid(CELLS, false);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("re2jCells")
    void re2jLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        ParityCells.check(false, kind, pattern, input, factory);
    }

    /** Every {@link #CELLS} row pinned on the jur lane, each on both engine factories. */
    static Stream<Arguments> jurCells() {
        return ParityCells.grid(CELLS, true);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("jurCells")
    void jurLane(String name, String pattern, String input, String kind, RegexEngineFactory factory) {
        ParityCells.check(true, kind, pattern, input, factory);
    }
}