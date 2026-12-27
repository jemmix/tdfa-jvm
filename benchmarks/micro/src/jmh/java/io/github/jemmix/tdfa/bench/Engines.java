package io.github.jemmix.tdfa.bench;

import com.datadoghq.reggie.Reggie;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;

import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

/**
 * The shared fixtures of the engine head-to-head benches: the engine lanes
 * (each a compiled-pattern factory under its {@code @Param} spelling) and the
 * slug tables (regex + input per {@code @Param} slug). A bench's state
 * resolves its lane and slug through these once, at trial setup; every lane
 * keeps the exact call shape it measured before (Pattern/Matcher String API,
 * Reggie's own {@code find(String)}).
 */
final class Engines {

    /** One slug: its pattern and its input. */
    record Case(String regex, String input) {
    }

    /** Anchored short-input matches() slugs (ParameterizedShortInputBench, SafeReAnchoredBench). */
    static final Map<String, Case> MATCH = Map.of("alt", new Case("(a|b)*c", "aabbc"), "two",
        new Case("(\\w+)\\s+(\\w+)", "hello world"), "ip", new Case("(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)", "192.168.1.1"),
        "lit", new Case("abc", "abc"), "redos", new Case("(a+)+b", "aaaaaaaaaaaaaaaaaaaac"));

    /** Unanchored short-input find() slugs (ShortFindBench, SafeReFindBench). */
    static final Map<String, Case> FIND = Map.ofEntries(
        Map.entry("litFind", new Case("Twain", "The adventures of Tom Sawyer and Huckleberry Finn, by Mark Twain.")),
        Map.entry("caseiLit", new Case("(?i)sherlock", "Mr Sherlock Holmes, the consulting detective, walked in.")),
        Map.entry("wordB", new Case("\\bword\\b", "a short sentence with word inside the text here")),
        Map.entry("wordUnicodeCls", new Case("\\p{L}{2,}", "Привет мир, вот тестовое предложение короткое")),
        Map.entry("lettersRu", new Case("[а-яА-ЯёЁ]{4,}", "Привет мир, вот тестовое предложение короткое")),
        Map.entry("boundedSpan", new Case("\"[^\"]{5,20}\"", "He said \"hello world\" today and left quite quietly")),
        Map.entry("ipExtract",
            new Case("(\\d+)\\.(\\d+)\\.(\\d+)\\.(\\d+)", "connecting from ip=192.168.1.77 port 443 ok")),
        Map.entry("alternation", new Case("(a|b)*c", "aabbaabbc")),
        Map.entry("emailNoMatch",
            new Case("\\w+@\\w+\\.(com|org|net)", "no addresses anywhere in this particular line at all")),
        Map.entry("litNoMatch", new Case("zzqqxv", "The adventures of Tom Sawyer and Huckleberry Finn, by Mark.")));

    /** {@code Pattern.compile()} per engine lane — the SafeReCompileBench subject. */
    static final Map<String, Function<String, Object>> COMPILE =
        Map.of("jur", java.util.regex.Pattern::compile, "re2j", com.google.re2j.Pattern::compile, "safere",
            org.safere.Pattern::compile, "vm", r -> io.github.jemmix.tdfa.Pattern.compile(r, 0, TdfaRunner::new), "asm",
            io.github.jemmix.tdfa.Pattern::compile);

    private Engines() {
    }

    /** An anchored {@code matches()} predicate per engine lane. */
    static Predicate<String> matches(String engine, String regex) {
        switch (engine) {
            case "jur" : {
                var pattern = java.util.regex.Pattern.compile(regex);
                return s -> pattern.matcher(s).matches();
            }
            case "re2j" : {
                var pattern = com.google.re2j.Pattern.compile(regex);
                return s -> pattern.matcher(s).matches();
            }
            case "safere" : {
                var pattern = org.safere.Pattern.compile(regex);
                return s -> pattern.matcher(s).matches();
            }
            case "reggie" : {
                return Reggie.compile(regex)::matches;
            }
            case "tdfa" :
            case "vm" : {
                return io.github.jemmix.tdfa.Pattern.compile(regex, 0, TdfaRunner::new)::matches;
            }
            case "asmc" :
            case "asm" : {
                return io.github.jemmix.tdfa.Pattern.compile(regex)::matches;
            }
            default :
                throw new UnsupportedOperationException("unknown engine: " + engine);
        }
    }

    /** An unanchored first-{@code find()} predicate per engine lane. */
    static Predicate<String> findOnce(String engine, String regex) {
        switch (engine) {
            case "jur" : {
                var p = java.util.regex.Pattern.compile(regex);
                return s -> {
                    var m = p.matcher(s);
                    return m.find();
                };
            }
            case "re2j" : {
                var p = com.google.re2j.Pattern.compile(regex);
                return s -> {
                    var m = p.matcher(s);
                    return m.find();
                };
            }
            case "safere" : {
                var p = org.safere.Pattern.compile(regex);
                return s -> {
                    var m = p.matcher(s);
                    return m.find();
                };
            }
            case "reggie" : {
                var p = Reggie.compile(regex);
                return s -> p.find(s);
            }
            case "vm" : {
                var p = io.github.jemmix.tdfa.Pattern.compile(regex, 0, TdfaRunner::new);
                return s -> {
                    var m = p.matcher(s);
                    return m.find();
                };
            }
            case "asm" : {
                var p = io.github.jemmix.tdfa.Pattern.compile(regex);
                return s -> {
                    var m = p.matcher(s);
                    return m.find();
                };
            }
            default :
                throw new UnsupportedOperationException(engine);
        }
    }

    /** A find-all match counter over the engine's String Pattern/Matcher API. */
    static Function<CharSequence, Integer> count(String engine, String regex) {
        switch (engine) {
            case "jur" : {
                var p = java.util.regex.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n++;
                    }
                    return n;
                };
            }
            case "re2j" : {
                var p = com.google.re2j.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n++;
                    }
                    return n;
                };
            }
            case "safere" : {
                var p = org.safere.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n++;
                    }
                    return n;
                };
            }
            case "vm" : {
                var p = io.github.jemmix.tdfa.Pattern.compile(regex, 0, TdfaRunner::new);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n++;
                    }
                    return n;
                };
            }
            case "asm" : {
                var p = io.github.jemmix.tdfa.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n++;
                    }
                    return n;
                };
            }
            default :
                throw new UnsupportedOperationException(engine);
        }
    }

    /** A find-all {@code group(1)} length summer (the log-extraction idiom). */
    static ToIntFunction<CharSequence> captureSum(String engine, String regex) {
        switch (engine) {
            case "jur" : {
                var p = java.util.regex.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n += m.group(1).length();
                    }
                    return n;
                };
            }
            case "re2j" : {
                var p = com.google.re2j.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n += m.group(1).length();
                    }
                    return n;
                };
            }
            case "safere" : {
                var p = org.safere.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n += m.group(1).length();
                    }
                    return n;
                };
            }
            case "vm" : {
                var p = io.github.jemmix.tdfa.Pattern.compile(regex, 0, TdfaRunner::new);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n += m.group(1).length();
                    }
                    return n;
                };
            }
            case "asm" : {
                var p = io.github.jemmix.tdfa.Pattern.compile(regex);
                return s -> {
                    int n = 0;
                    var m = p.matcher(s);
                    while (m.find()) {
                        n += m.group(1).length();
                    }
                    return n;
                };
            }
            default :
                throw new UnsupportedOperationException(engine);
        }
    }
}
