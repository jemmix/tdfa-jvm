package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.Pattern;
import io.github.jemmix.tdfa.core.compile.RegexEngineFactory;
import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * java.util.regex's find() protocol: where the next find() starts, and what
 * the matcher reports after each operation. A failed find() leaves java's
 * {@code last} where the last SUCCESS left it — it resumes from there and
 * fails again, never rescanning what came before. (It used to restart from
 * 0: three find()s on {@code \$0} over "This is 40 $0 message." answered
 * true, false, TRUE — the JDK's own findFromTest, docs/jdk-suite-triage.md
 * G2.) A find() that bumps past the end after an empty match returns false
 * and leaves the previous match current, with group() null.
 *
 * <p>Each script is a row of operations; after every one the operation's
 * answer and the matcher's state are rendered, on a live java.util.regex
 * matcher and on ours (both engine tiers), and the two renderings must be
 * equal.
 */
class FindProtocolTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** One script: the pattern, the input, the operations. */
    record Script(String pattern, String input, String ops) {
        @Override
        public String toString() {
            return "/" + pattern + "/ on \"" + input + "\": " + ops;
        }
    }

    static Stream<Arguments> scripts() {
        String msg = "This is 40 $0 message.";
        List<Script> scripts = List.of(
            // the JDK's findFromTest (4945394): true, false, false
            new Script("\\$0", msg, "find find find"),
            // a failed find() resumes at the last match's end and fails again
            new Script("a", "ba", "find find find"), new Script("a*", "b", "find find find find"),
            new Script("zz", "azzb", "find find find find"), new Script("", "ab", "find find find find find"),
            // ... whatever ran in between: a failed anchored op does not rewind
            new Script("\\$0", msg, "find matches find"), new Script("\\$0", msg, "find find matches find"),
            new Script("\\$0", msg, "find find lookingAt find"), new Script("x", "abc", "find matches find"),
            // ... and a fresh matcher's failed anchored op is no rewind either (last is 0)
            new Script("\\$0", msg, "matches find"), new Script("\\$0", msg, "lookingAt find"),
            new Script("ab", "xab", "lookingAt find"), new Script("b", "ab", "lookingAt find find find"),
            // an explicit start, a reset, a new region or a new input rewinds
            new Script("\\$0", msg, "find(20) find"), new Script("\\$0", msg, "find find reset find"),
            new Script("\\$0", msg, "find find resetInput find"),
            new Script("\\$0", msg, "find find region(0,22) find"), new Script("x", "abc", "find(1) find"),
            // a successful whole match leaves the cursor at its end
            new Script("a", "a", "matches find"), new Script("a", "a", "lookingAt find"),
            // the empty match at the end: bump, stay put, stay put
            new Script("", "", "find find find"), new Script("", "12 a", "find find find find find find find"),
            new Script("(a)?", "aa", "find find find find"), new Script("$", "ab", "find find find"),
            new Script("\\b", "b", "find find find"), new Script("a|", "x", "find find"),
            // regions
            new Script("\\$0", msg, "region(5,20) find find"), new Script("\\$0", msg, "region(11,22) find find"),
            new Script("\\$0", msg, "region(20,22) find find"),
            // hitEnd/requireEnd belong to the last EXECUTED search: a reset, a
            // new region or a new input does not touch them (java's reset does
            // not), and a matcher that never searched answers false. The probe
            // used to re-derive them from the cleared state — a region() after
            // an exhausted iteration then threw (G10).
            new Script("\\$0", msg, "reset"), new Script("\\$0", msg, "matches reset"),
            new Script("a", "ba", "find find reset"), new Script("$", "ab\n", "find resetInput"),
            new Script("$", "ab\n", "find reset"), new Script("\\b", "12 a", "find find find find region(3,4)"),
            new Script("\\d+", "12 a", "find find find region(0,3)"),
            new Script("\\$0", "AaA", "find find find region(2,2)"), new Script("$", "ab", "find find region(0,1)"));
        List<Arguments> out = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (Script s : scripts) {
                out.add(Arguments.of(s, factory));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("scripts")
    void answersAsJavaDoes(Script script, RegexEngineFactory factory) {
        String live = run(of(java.util.regex.Pattern.compile(script.pattern()).matcher(script.input())), script.input(),
            script.ops());
        TDFAPattern compiled = (TDFAPattern) Pattern.compile(script.pattern(), 0, factory);
        assertThat(run(of(compiled.matcher(script.input())), script.input(), script.ops())).as(script.toString())
            .isEqualTo(live);
    }

    /** One matcher, either engine's, with the operations a script names. */
    private interface M {

        boolean find();

        boolean find(int start);

        boolean matches();

        boolean lookingAt();

        void reset();

        void reset(CharSequence input);

        void region(int a, int b);

        boolean hasMatch();

        String group();

        int start();

        boolean hitEnd();

        boolean requireEnd();
    }

    /** Runs the script; one line per operation: its answer, then the state. */
    private static String run(M m, String input, String ops) {
        StringBuilder sb = new StringBuilder();
        for (String op : ops.split(" ")) {
            int c = op.indexOf('(');
            String name = c < 0 ? op : op.substring(0, c);
            String arg = c < 0 ? "" : op.substring(c + 1, op.length() - 1);
            String answer;
            switch (name) {
                case "find" :
                    answer = String.valueOf(c < 0 ? m.find() : m.find(Integer.parseInt(arg)));
                    break;
                case "matches" :
                    answer = String.valueOf(m.matches());
                    break;
                case "lookingAt" :
                    answer = String.valueOf(m.lookingAt());
                    break;
                case "reset" :
                    m.reset();
                    answer = "reset";
                    break;
                case "resetInput" :
                    m.reset(input);
                    answer = "resetInput";
                    break;
                case "region" :
                    String[] ab = arg.split(",");
                    m.region(Integer.parseInt(ab[0]), Integer.parseInt(ab[1]));
                    answer = "region";
                    break;
                default :
                    throw new IllegalArgumentException(op);
            }
            sb.append(answer).append(" hasMatch=").append(m.hasMatch()).append(" group=").append(quiet(m::group))
                .append(" start=").append(quietInt(m::start)).append(" hitEnd=").append(m.hitEnd())
                .append(" requireEnd=").append(m.requireEnd()).append('\n');
        }
        return sb.toString();
    }

    private static M of(java.util.regex.Matcher m) {
        return new M() {
            public boolean find() {
                return m.find();
            }

            public boolean find(int start) {
                return m.find(start);
            }

            public boolean matches() {
                return m.matches();
            }

            public boolean lookingAt() {
                return m.lookingAt();
            }

            public void reset() {
                m.reset();
            }

            public void reset(CharSequence input) {
                m.reset(input);
            }

            public void region(int a, int b) {
                m.region(a, b);
            }

            public boolean hasMatch() {
                return m.hasMatch();
            }

            public String group() {
                return m.group();
            }

            public int start() {
                return m.start();
            }

            public boolean hitEnd() {
                return m.hitEnd();
            }

            public boolean requireEnd() {
                return m.requireEnd();
            }
        };
    }

    private static M of(io.github.jemmix.tdfa.core.engine.Matcher m) {
        return new M() {
            public boolean find() {
                return m.find();
            }

            public boolean find(int start) {
                return m.find(start);
            }

            public boolean matches() {
                return m.matches();
            }

            public boolean lookingAt() {
                return m.lookingAt();
            }

            public void reset() {
                m.reset();
            }

            public void reset(CharSequence input) {
                m.reset(input);
            }

            public void region(int a, int b) {
                m.region(a, b);
            }

            public boolean hasMatch() {
                return m.hasMatch();
            }

            public String group() {
                return m.group();
            }

            public int start() {
                return m.start();
            }

            public boolean hitEnd() {
                return m.hitEnd();
            }

            public boolean requireEnd() {
                return m.requireEnd();
            }
        };
    }

    private static String quiet(Supplier<String> s) {
        try {
            return String.valueOf(s.get());
        } catch (IllegalStateException e) {
            return "ISE";
        }
    }

    private static String quietInt(IntSupplier s) {
        try {
            return String.valueOf(s.getAsInt());
        } catch (IllegalStateException e) {
            return "ISE";
        }
    }
}
