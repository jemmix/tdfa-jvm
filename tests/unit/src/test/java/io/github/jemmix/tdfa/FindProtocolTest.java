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
            // an explicit start rewinds (reset(), a new region and a new input
            // rewind too — those rows come with the flags-after-reset fix)
            new Script("\\$0", msg, "find(20) find"), new Script("x", "abc", "find(1) find"),
            // a successful whole match leaves the cursor at its end
            new Script("a", "a", "matches find"), new Script("a", "a", "lookingAt find"),
            // the empty match at the end: bump, stay put, stay put
            new Script("", "", "find find find"), new Script("", "12 a", "find find find find find find find"),
            new Script("(a)?", "aa", "find find find find"), new Script("$", "ab", "find find find"),
            new Script("\\b", "b", "find find find"), new Script("a|", "x", "find find"));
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
        String live = run(java.util.regex.Pattern.compile(script.pattern()).matcher(script.input()), script.input(),
            script.ops());
        TDFAPattern compiled = (TDFAPattern) Pattern.compile(script.pattern(), 0, factory);
        assertThat(run(compiled.matcher(script.input()), script.input(), script.ops())).as(script.toString())
            .isEqualTo(live);
    }

    /** Runs the script; one line per operation: its answer, then the state. */
    private static String run(java.util.regex.Matcher m, String input, String ops) {
        StringBuilder sb = new StringBuilder();
        for (String op : ops.split(" ")) {
            String answer;
            switch (op) {
                case "find" :
                    answer = String.valueOf(m.find());
                    break;
                case "matches" :
                    answer = String.valueOf(m.matches());
                    break;
                case "lookingAt" :
                    answer = String.valueOf(m.lookingAt());
                    break;
                case "find(20)" :
                    answer = String.valueOf(m.find(20));
                    break;
                case "find(1)" :
                    answer = String.valueOf(m.find(1));
                    break;
                default :
                    throw new IllegalArgumentException(op);
            }
            sb.append(answer).append(" hasMatch=").append(m.hasMatch()).append(" group=").append(group(m))
                .append(" start=").append(start(m)).append(" hitEnd=").append(m.hitEnd()).append(" requireEnd=")
                .append(m.requireEnd()).append('\n');
        }
        return sb.toString();
    }

    private static String run(io.github.jemmix.tdfa.core.engine.Matcher m, String input, String ops) {
        StringBuilder sb = new StringBuilder();
        for (String op : ops.split(" ")) {
            String answer;
            switch (op) {
                case "find" :
                    answer = String.valueOf(m.find());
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
                case "find(20)" :
                    answer = String.valueOf(m.find(20));
                    break;
                case "find(1)" :
                    answer = String.valueOf(m.find(1));
                    break;
                case "region(0,22)" :
                    m.region(0, 22);
                    answer = "region";
                    break;
                case "region(5,20)" :
                    m.region(5, 20);
                    answer = "region";
                    break;
                case "region(11,22)" :
                    m.region(11, 22);
                    answer = "region";
                    break;
                case "region(20,22)" :
                    m.region(20, 22);
                    answer = "region";
                    break;
                default :
                    throw new IllegalArgumentException(op);
            }
            sb.append(answer).append(" hasMatch=").append(m.hasMatch()).append(" group=").append(group(m))
                .append(" start=").append(start(m)).append(" hitEnd=").append(m.hitEnd()).append(" requireEnd=")
                .append(m.requireEnd()).append('\n');
        }
        return sb.toString();
    }

    private static String group(Object m) {
        try {
            return String.valueOf(m instanceof java.util.regex.Matcher j ? j.group()
                : ((io.github.jemmix.tdfa.core.engine.Matcher) m).group());
        } catch (IllegalStateException e) {
            return "ISE";
        }
    }

    private static String start(Object m) {
        try {
            return String.valueOf(m instanceof java.util.regex.Matcher j ? j.start()
                : ((io.github.jemmix.tdfa.core.engine.Matcher) m).start());
        } catch (IllegalStateException e) {
            return "ISE";
        }
    }
}
