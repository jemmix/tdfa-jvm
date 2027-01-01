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
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The matcher's exception texts and types are java.util.regex's, verbatim
 * (docs/jdk-suite-triage.md, G11): {@code find(n)}'s "Illegal start
 * index", {@code region()}'s "start"/"end"/"start > end", "No match
 * found" before a match, "No group N" for a group the pattern does not
 * have, "No group with name&lt;x&gt;". Each call is made on a live JDK
 * matcher and on ours, and the thrown exception's class and message must
 * be equal, on both tiers.
 */
class MatcherMessagesTest {

    private static final List<RegexEngineFactory> TIERS = Stream.<RegexEngineFactory>of(null, TdfaRunner::new).toList();

    /** A call on the matcher, named. */
    record Call(String name, Consumer<Object> op) {
        @Override
        public String toString() {
            return name;
        }
    }

    static List<Call> calls() {
        return List.of(new Call("find(-1)", m -> find(m, -1)), new Call("find(4)", m -> find(m, 4)),
            new Call("find(3)", m -> find(m, 3)), new Call("region(-1,2)", m -> region(m, -1, 2)),
            new Call("region(0,4)", m -> region(m, 0, 4)), new Call("region(2,1)", m -> region(m, 2, 1)),
            new Call("start() before a match", m -> start(m, 0)), new Call("start(2) before a match", m -> start(m, 2)),
            new Call("group(-1)", m -> group(m, -1)), new Call("group(5)", m -> group(m, 5)),
            new Call("group(\"nope\")", m -> group(m, "nope")));
    }

    static Stream<Arguments> cells() {
        List<Arguments> out = new ArrayList<>();
        for (RegexEngineFactory factory : TIERS) {
            for (Call call : calls()) {
                out.add(Arguments.of(call, factory));
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("cells")
    void throwsWhatJavaThrows(Call call, RegexEngineFactory factory) {
        String live = outcome(java.util.regex.Pattern.compile("a").matcher("abc"), call);
        String ours = outcome(((TDFAPattern) Pattern.compile("a", 0, factory)).matcher("abc"), call);
        assertThat(ours).as(call.toString()).isEqualTo(live);
    }

    /** The call's answer: a return value, or the exception's class and message. */
    private static String outcome(Object m, Call call) {
        try {
            call.op().accept(m);
            return "ok";
        } catch (RuntimeException e) {
            return e.getClass().getName() + ": " + e.getMessage();
        }
    }

    // the calls, spelled once for either matcher through its common interface

    private static void find(Object m, int n) {
        if (m instanceof java.util.regex.Matcher j) {
            j.find(n);
        } else {
            ((io.github.jemmix.tdfa.core.engine.Matcher) m).find(n);
        }
    }

    private static void region(Object m, int a, int b) {
        if (m instanceof java.util.regex.Matcher j) {
            j.region(a, b);
        } else {
            ((io.github.jemmix.tdfa.core.engine.Matcher) m).region(a, b);
        }
    }

    private static void start(Object m, int g) {
        if (m instanceof java.util.regex.Matcher j) {
            j.start(g);
        } else {
            ((io.github.jemmix.tdfa.core.engine.Matcher) m).start(g);
        }
    }

    private static void group(Object m, int g) {
        if (m instanceof java.util.regex.Matcher j) {
            j.group(g);
        } else {
            ((io.github.jemmix.tdfa.core.engine.Matcher) m).group(g);
        }
    }

    private static void group(Object m, String name) {
        if (m instanceof java.util.regex.Matcher j) {
            j.group(name);
        } else {
            ((io.github.jemmix.tdfa.core.engine.Matcher) m).group(name);
        }
    }
}
