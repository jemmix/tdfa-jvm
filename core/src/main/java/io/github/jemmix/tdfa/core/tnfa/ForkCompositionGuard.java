package io.github.jemmix.tdfa.core.tnfa;

import io.github.jemmix.tdfa.core.ast.Ast;
import io.github.jemmix.tdfa.core.budget.UnsupportedPatternException;

import java.util.ArrayList;
import java.util.List;

/**
 * The fork composition guard: REFUSES the atomic-group and possessive
 * shapes the flat DFA cannot answer exactly — the non-{@code \X} face of
 * the kernel-merge wall (docs/fuzz-jur-2026-11-25.md, the truncated-exit
 * family; {@link QuantifiedClusterGuard} owns the {@code \X} face).
 *
 * <p>A fork's two commit rules — the closure's alternation commit and
 * the step's give-back — read only the fork's two bits. They are exact
 * for one invocation of the construct; the shapes below put two
 * invocations, or a completion and a zero-width exit, on one kernel.
 *
 * <ul>
 *   <li><b>Empty-capable body, then a position-local assertion</b> —
 *       {@code a?+\b}, {@code a*+\b}, {@code (?>a|)\b}, {@code (?>a*)\b}
 *       on {@code "ab"}: the skip exit's continuation accepts at the
 *       very position where the body is still trying, and the walk
 *       records that accept before the body steps; java never does (the
 *       greedy body is tried first and the possessive commit forbids the
 *       return). Measured: {@code [0,0) [2,2)} against java's
 *       {@code [2,2)}; the same for {@code \B}, {@code \A} and the
 *       multiline {@code ^}. The end anchors ({@code $}, {@code \Z},
 *       {@code \z}) and {@code \b{g}} cannot hold where the body still
 *       has input to take, and stay exact.</li>
 *   <li><b>An all-zero-width atomic body</b> that asserts on every path
 *       and is empty-capable or carries a capture ({@code (?>(\b){1,2})x}
 *       on {@code "x"} reports the group's span where java leaves it
 *       unset) —
 *       {@code (?>(\b){0,2})x} on {@code "ax"}, {@code (?>(\b)*)x},
 *       {@code (?>\b|x)x)}: the body never steps, so the step-time
 *       give-back never fires and the skip exit rides every
 *       continuation; java matches {@code [1,2)}, the engine nothing
 *       (the quantifier-final spellings report the group's own span
 *       on the quantifier-final spellings). A zero-width body that must match,
 *       capture-free
 *       ({@code (?>\b)x}, {@code (?>\b+)x}) is exact, and so is one
 *       whose empty alternative comes first ({@code (?>|\b)x}: it
 *       commits before any assertion).</li>
 *   <li><b>An atomic body with a tail</b>, when an alternative carries
 *       an assertion after a consuming step ({@code (?>a\b|\w)x} on
 *       {@code "ax"}: it dies at the assertion after stepping, and its
 *       step dropped the lower alternative's completed exit); when an
 *       alternative is two or more code points longer than a later one,
 *       or of a width the tree cannot pin ({@code (?>..\w|\w)x} on
 *       {@code "abx"}: the higher alternative steps at the lower one's
 *       completion and fails later); when the alternatives mix zero-width
 *       and consuming; or when a construct of variable length precedes a
 *       body that takes more than one step ({@code a?(?>..)xy} on
 *       {@code "abxy"}, {@code a?(?>..|a)b} on {@code "abb"}: a second
 *       path's entry beside the first path's completed exit, then the
 *       first path's consumed thread stepping where the second's exit
 *       continuation stands). Without such a prefix the same bodies are
 *       exact ({@code (?>ab|a)c}: a one-point-longer alternative
 *       completes or dies before its next step; {@code (?>a|ab)c}), and
 *       so is any body after a fixed-length prefix; possessive loops
 *       after a variable-length prefix are exact too ({@code .?a++bcd}).
 * </ul>
 *
 * <p>The detector is structural, on the parse tree (the shapes it reads
 * are parse facts).
 */
final class ForkCompositionGuard {
    private ForkCompositionGuard() {
    }

    /**
     * @param ast the parse tree
     * @throws UnsupportedPatternException when one of the shapes is found
     */
    static void check(Ast ast) {
        String why = scan(ast, null, false);
        if (why != null) {
            throw new UnsupportedPatternException("pattern unsupported: " + why
                + " (java.util.regex supports this pattern, this engine does not; see docs/fuzz-jur-2026-11-25.md,"
                + " the truncated-exit family)");
        }
    }

    /**
     * @param node the subtree
     * @param following the construct following this subtree (null at the pattern's end)
     * @param variableBefore whether a construct of variable length precedes on this path
     * @return the refusal's reason, or null
     */
    private static String scan(Ast node, Ast following, boolean variableBefore) {
        if (node instanceof Ast.Atomic) {
            Ast.Atomic a = (Ast.Atomic) node;
            if (a.cutReject) {
                return null; // \X: the cluster guard's
            }
            if (zeroWidthOnly(a.body) && assertsOnEveryPath(a.body) && (nullable(a.body) || hasTag(a.body))) {
                return "an atomic group's body is empty-capable and all zero-width — it never steps, so the"
                    + " step-time give-back never fires and the skip exit rides every continuation";
            }
            if (nullable(a.body) && following != null && startsPositionLocal(following)) {
                return "an empty-capable atomic body is followed by a position-local assertion — the skip"
                    + " exit's accept rides the position where the body is still trying";
            }
            if (following != null) {
                Ast.Alt alt = firstAlternation(a.body);
                if (alt != null) {
                    String why = alternationShape(alt);
                    if (why != null) {
                        return why;
                    }
                }
                if (variableBefore && width(a.body) != 1) {
                    return "an atomic group whose body takes more than one step follows a construct of variable"
                        + " length — two paths enter it at one position and the flat DFA cannot tell their"
                        + " invocations apart";
                }
            }
            return scan(a.body, following, variableBefore);
        }
        if (node instanceof Ast.Repeat) {
            Ast.Repeat r = (Ast.Repeat) node;
            if (r.possessive && r.min == 0 && following != null && startsPositionLocal(following)) {
                return "an empty-capable possessive quantifier is followed by a position-local assertion — the"
                    + " skip exit's accept rides the position where the body is still trying";
            }
            return scan(r.body, following, variableBefore);
        }
        if (node instanceof Ast.Concat) {
            List<Ast> ch = ((Ast.Concat) node).children;
            boolean prefixVariable = variableBefore;
            for (int i = 0; i < ch.size(); i++) {
                Ast child = ch.get(i);
                Ast follow = i + 1 < ch.size() ? ch.get(i + 1) : following;
                String why = scan(child, follow, prefixVariable);
                if (why != null) {
                    return why;
                }
                if (width(child) < 0) {
                    prefixVariable = true;
                }
            }
            return null;
        }
        if (node instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) node).children) {
                String why = scan(c, following, variableBefore);
                if (why != null) {
                    return why;
                }
            }
            return null;
        }
        return null;
    }

    /**
     * The refusal reason of a multi-alternative atomic body, or null when the alternation is exact (see the class
     * doc).
     */
    private static String alternationShape(Ast.Alt alt) {
        List<Ast> alts = alt.children;
        for (int i = 0; i < alts.size(); i++) {
            Ast ci = alts.get(i);
            if (assertionAfterConsuming(ci, false)) {
                return "an atomic alternative carries an assertion after a consuming step — it dies there after"
                    + " stepping, and its step dropped a lower alternative's completed exit";
            }
            if (i + 1 < alts.size() && zeroWidthOnly(ci) && assertsOnEveryPath(ci)) {
                // (?>\b|)x, (?>\b|x)x on "ax": java matches [1,2), the
                // engine nothing — the mandatory assertion's exit rides
                // the kernel where its alternative stands.
                return "an atomic alternative that is a mandatory assertion has another alternative after it"
                    + " — its exit rides the kernel where that alternative stands";
            }
            for (int j = i + 1; j < alts.size(); j++) {
                Ast cj = alts.get(j);
                // The higher alternative can only be stepping where the
                // lower one completed if both can start on the same code
                // point ((?>..\w|\w), (?>a..|\w)) — not when their
                // first units are disjoint ((?>a(?>b|bc)c|d)).
                long wi = width(ci);
                long wj = width(cj);
                if ((wi < 0 || (wj >= 0 && wi >= wj + 2)) && mayShareFirst(ci, cj)) {
                    return "an atomic alternative can outstep a later one's completed exit — it steps there and"
                        + " can fail later";
                }
            }
        }
        return null;
    }

    /** Whether a capture group's tag pair sits under the construct (a quantified capture: {@code (?>(
     * \b){1,2})x} reports the group's span where java leaves it unset). */
    private static boolean hasTag(Ast e) {
        if (e instanceof Ast.Tag) {
            return true;
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                if (hasTag(c)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) e).children) {
                if (hasTag(c)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof Ast.Repeat) {
            return hasTag(((Ast.Repeat) e).body);
        }
        return false;
    }

    /**
     * Whether every match of the zero-width construct passes through an assertion — {@code \b}, {@code (?:\b)} — as
     * opposed to one that succeeds unconditionally ({@code (), (?:|\b)}).
     */
    private static boolean assertsOnEveryPath(Ast e) {
        if (e instanceof Ast.Assertion) {
            return true;
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                if (assertsOnEveryPath(c)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) e).children) {
                if (!assertsOnEveryPath(c)) {
                    return false;
                }
            }
            return true;
        }
        if (e instanceof Ast.Repeat) {
            return assertsOnEveryPath(((Ast.Repeat) e).body);
        }
        if (e instanceof Ast.Atomic) {
            return assertsOnEveryPath(((Ast.Atomic) e).body);
        }
        return false;
    }

    /**
     * Whether the two constructs can start on the same code point. Conservative: true unless both first units are
     * literal code points or positive literal ranges that are disjoint.
     */
    private static boolean mayShareFirst(Ast a, Ast b) {
        long[] ua = firstUnit(a);
        long[] ub = firstUnit(b);
        if (ua == null || ub == null) {
            return true;
        }
        for (int i = 0; i < ua.length; i += 2) {
            for (int j = 0; j < ub.length; j += 2) {
                if (ua[i] <= ub[j + 1] && ub[j] <= ua[i + 1]) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * The code point ranges the construct's first consuming unit can match — {@code {lo, hi, …}} — or null when that
     * set is not a list of positive literal ranges (a negated class, a shorthand, the dot).
     */
    private static long[] firstUnit(Ast e) {
        if (e instanceof Ast.Symbol) {
            int c = ((Ast.Symbol) e).c;
            return new long[]{c, c};
        }
        if (e instanceof Ast.FoldLiteral) {
            int c = ((Ast.FoldLiteral) e).cp;
            return new long[]{c, c};
        }
        if (e instanceof Ast.ClassExpr && !((Ast.ClassExpr) e).negated) {
            List<Long> out = new ArrayList<>();
            for (Ast.ClassExpr.Item item : ((Ast.ClassExpr) e).items) {
                if (item instanceof Ast.ClassExpr.Member) {
                    Ast.ClassExpr.Member m = (Ast.ClassExpr.Member) item;
                    out.add((long) m.lo);
                    out.add((long) m.hi);
                } else if (item instanceof Ast.ClassExpr.Table) {
                    int[] rs = ((Ast.ClassExpr.Table) item).ranges;
                    for (int r : rs) {
                        out.add((long) r);
                    }
                } else {
                    return null;
                }
            }
            long[] arr = new long[out.size()];
            for (int i = 0; i < arr.length; i++) {
                arr[i] = out.get(i);
            }
            return arr;
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                if (!zeroWidthOnly(c)) {
                    return firstUnit(c);
                }
            }
            return null;
        }
        return null;
    }

    /** The outermost alternation under {@code e}, not looking into a nested atomic group (its own scan). */
    private static Ast.Alt firstAlternation(Ast e) {
        if (e instanceof Ast.Alt) {
            return (Ast.Alt) e;
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                Ast.Alt a = firstAlternation(c);
                if (a != null) {
                    return a;
                }
            }
            return null;
        }
        if (e instanceof Ast.Repeat) {
            return firstAlternation(((Ast.Repeat) e).body);
        }
        return null;
    }

    /** Whether some path under {@code e} has a consuming step and then an assertion ({@code a\b}, {@code (?:x|y)$}). */
    private static boolean assertionAfterConsuming(Ast e, boolean consumed) {
        if (e instanceof Ast.Assertion) {
            return consumed;
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                if (assertionAfterConsuming(c, consumed)) {
                    return true;
                }
                consumed |= !zeroWidthOnly(c);
            }
            return false;
        }
        if (e instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) e).children) {
                if (assertionAfterConsuming(c, consumed)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof Ast.Repeat) {
            return assertionAfterConsuming(((Ast.Repeat) e).body, consumed);
        }
        if (e instanceof Ast.Atomic) {
            return assertionAfterConsuming(((Ast.Atomic) e).body, consumed);
        }
        return false;
    }

    /**
     * The assertions that can hold at a position where an empty-capable possessive body still has input to take, and
     * fail after it takes it: the word pair and the begin anchors.
     */
    private static boolean positionLocal(Ast.AssertionKind kind) {
        return kind == Ast.AssertionKind.WORD_BOUNDARY || kind == Ast.AssertionKind.NON_WORD_BOUNDARY
            || kind == Ast.AssertionKind.TEXT_START || kind == Ast.AssertionKind.LINE_START
            || kind == Ast.AssertionKind.LINE_END;
    }

    /** Whether the construct's first unit on some path is an assertion of {@link #positionLocal}. */
    private static boolean startsPositionLocal(Ast e) {
        if (e instanceof Ast.Assertion) {
            return positionLocal(((Ast.Assertion) e).kind);
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                if (startsPositionLocal(c)) {
                    return true;
                }
                if (!nullable(c)) {
                    return false;
                }
            }
            return false;
        }
        if (e instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) e).children) {
                if (startsPositionLocal(c)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof Ast.Repeat) {
            return startsPositionLocal(((Ast.Repeat) e).body);
        }
        if (e instanceof Ast.Atomic) {
            return startsPositionLocal(((Ast.Atomic) e).body);
        }
        return false;
    }

    /**
     * Whether the construct can succeed without consuming — the skip-exit reading: an assertion does not qualify (it
     * may fail; {@code (?>\b)} has no skip exit).
     */
    private static boolean nullable(Ast e) {
        if (e instanceof Ast.Empty || e instanceof Ast.Tag) {
            return true;
        }
        if (e instanceof Ast.Atomic) {
            return nullable(((Ast.Atomic) e).body);
        }
        if (e instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) e).children) {
                if (nullable(c)) {
                    return true;
                }
            }
            return false;
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                if (!nullable(c)) {
                    return false;
                }
            }
            return true;
        }
        if (e instanceof Ast.Repeat) {
            Ast.Repeat r = (Ast.Repeat) e;
            return r.min == 0 || nullable(r.body);
        }
        return false;
    }

    /** Whether every match of the construct consumes nothing. */
    private static boolean zeroWidthOnly(Ast e) {
        if (e instanceof Ast.Empty || e instanceof Ast.Assertion || e instanceof Ast.Tag) {
            return true;
        }
        if (e instanceof Ast.Atomic) {
            return zeroWidthOnly(((Ast.Atomic) e).body);
        }
        if (e instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) e).children) {
                if (!zeroWidthOnly(c)) {
                    return false;
                }
            }
            return true;
        }
        if (e instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) e).children) {
                if (!zeroWidthOnly(c)) {
                    return false;
                }
            }
            return true;
        }
        if (e instanceof Ast.Repeat) {
            return zeroWidthOnly(((Ast.Repeat) e).body);
        }
        return false;
    }

    /** The construct's width in code points, or -1 when it varies. */
    private static long width(Ast e) {
        if (e instanceof Ast.Empty || e instanceof Ast.Assertion || e instanceof Ast.Tag) {
            return 0;
        }
        if (e instanceof Ast.Symbol || e instanceof Ast.Dot || e instanceof Ast.FoldLiteral
            || e instanceof Ast.Shorthand || e instanceof Ast.ClassExpr) {
            return 1;
        }
        if (e instanceof Ast.Atomic) {
            return width(((Ast.Atomic) e).body);
        }
        if (e instanceof Ast.Concat) {
            long sum = 0;
            for (Ast c : ((Ast.Concat) e).children) {
                long w = width(c);
                if (w < 0) {
                    return -1;
                }
                sum += w;
            }
            return sum;
        }
        if (e instanceof Ast.Alt) {
            long same = -1;
            for (Ast c : ((Ast.Alt) e).children) {
                long w = width(c);
                if (w < 0 || (same >= 0 && w != same)) {
                    return -1;
                }
                same = w;
            }
            return same;
        }
        if (e instanceof Ast.Repeat) {
            Ast.Repeat r = (Ast.Repeat) e;
            long w = width(r.body);
            if (w == 0) {
                return 0;
            }
            if (w < 0 || r.min != r.max || r.max == Integer.MAX_VALUE) {
                return -1;
            }
            return w * r.min;
        }
        return -1;
    }
}
