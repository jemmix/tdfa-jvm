package io.github.jemmix.tdfa.core.tnfa;

import io.github.jemmix.tdfa.core.ast.Ast;
import io.github.jemmix.tdfa.core.budget.UnsupportedPatternException;

import java.util.List;

/**
 * The quantified-cluster composition guard: REFUSES a pattern whose
 * {@code \X} atom sits under a quantifier with a following construct its
 * truncated continuation can ride — the superexponential class of the
 * fork-grammar boundary (docs/fuzz-jur-2026-11-25.md, the truncated-exit
 * family).
 *
 * <p>Why refusal and not a fix: the engine's {@code \X} atom is the
 * grapheme automaton expanded at compile time, so a mid-cluster exit is
 * a real path of the flat DFA. java's atom is one node that never stops
 * inside a cluster; when a quantifier's exit races the cluster
 * continuation, telling the engine's truncated exit from the loop's
 * legitimate backtrack fallback requires knowing whether the cluster
 * CONTINUES — unbounded lookahead over the input's future. The
 * compile-time fork rule cannot decide it (the kernel-split landing's
 * measured trade-off: every kill timing trades wrong answers for wrong
 * answers), and the runtime walk cannot see it without per-path state.
 * The flat-DFA design has no third construction, so the pattern is
 * refused: java.util.regex supports it, this engine does not.
 *
 * <p>The detector is structural, on the resolved tree: a cutReject atom
 * (a {@code \X} wrap) under a {@link Ast.Repeat} with a following
 * construct, plus one of
 * <ul>
 *   <li>the repeat is bounded-counted — the desugared-copy shapes
 *       ({@code \X{1,2}\X\X}'s family: the exit-after-k fallback dies to
 *       the step-time give-back regardless of what follows; measured
 *       {@code \X{1,2}x} on {@code "a\u0301x\u0301"}), or</li>
 *   <li>the following construct can consume a cluster-CONTINUATION code
 *       point — a combining mark, a ZWJ, a variation selector, a regional
 *       indicator. The truncated exit's continuation survives only
 *       through such a construct: another {@code \X}, a negated class, a
 *       dot. A literal tail like {@code \X+x} dies at the first mark and
 *       stays correct — not refused.</li>
 * </ul>
 *
 * <p>Not refused: unquantified compositions ({@code \X\X} on
 * {@code "a\u0301"} — with no re-entry the step-time give-back fires and
 * the E7/E9 accept-level checks hold the line, measured at parity) and
 * every quantifier-final shape ({@code \X+}, {@code \X{1,2}} — the
 * pattern's end is exactly what the E7 check guards).
 */
final class QuantifiedClusterGuard {
    /**
     * Cluster-continuation probe code points: Extend (U+0301), ZWJ
     * (U+200D), VARIATION SELECTOR-16 (U+FE0F), regional indicator A
     * (U+1F1E6). A construct whose symbol set contains any of these can
     * ride a truncated cluster exit.
     */
    private static final int[] CONTINUATION_PROBES = {0x0301, 0x200D, 0xFE0F, 0x1F1E6};

    private QuantifiedClusterGuard() {
    }

    /**
     * @param ast the meaning-resolved tree
     * @throws UnsupportedPatternException when a quantified {@code \X}
     *         composition is detected
     */
    static void check(Ast ast) {
        if (scan(ast, null, null)) {
            throw new UnsupportedPatternException("pattern unsupported: a quantified \\X is followed by a construct its"
                + " truncated-exit continuation can ride — deciding it needs unbounded lookahead over the cluster"
                + " continuation (java.util.regex supports this pattern, this engine does not; see"
                + " docs/fuzz-jur-2026-11-25.md, the truncated-exit family)");
        }
    }

    /**
     * @param node      the subtree
     * @param enclosing the nearest enclosing Repeat (null outside any)
     * @param following the construct following the CURRENT subtree — the
     *                  next sibling at each enclosing Concat level, the
     *                  repeat's external following inside a loop body's
     *                  tail, the alt's continuation for alternatives;
     *                  null when the subtree ends the pattern
     * @return true when a refusal shape was found
     */
    private static boolean scan(Ast node, Ast.Repeat enclosing, Ast following) {
        if (node instanceof Ast.Atomic) {
            Ast.Atomic a = (Ast.Atomic) node;
            if (a.cutReject) {
                return enclosing != null && following != null && (boundedCounted(enclosing) || canRide(following));
            }
            return scan(a.body, enclosing, following);
        }
        if (node instanceof Ast.Concat) {
            List<Ast> ch = ((Ast.Concat) node).children;
            for (int i = 0; i < ch.size(); i++) {
                Ast follow = i + 1 < ch.size() ? ch.get(i + 1) : following;
                if (scan(ch.get(i), enclosing, follow)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof Ast.Alt) {
            // Alternatives share the alt's own continuation; a later
            // alternative is an alternative, not a following construct.
            for (Ast c : ((Ast.Alt) node).children) {
                if (scan(c, enclosing, following)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof Ast.Repeat) {
            Ast.Repeat r = (Ast.Repeat) node;
            // Inside the quantifier the external following is what the
            // loop's exit reaches; the next-iteration arm is the body
            // itself (covered by the E7 check when nothing follows).
            return scan(r.body, r, following);
        }
        return false;
    }

    /**
     * The desugared-copy shapes: a body repeated a counted number of
     * times ({@code {n,m}}, {@code {n,}} with {@code n >= 2}, {@code
     * {2,}}) — their exit-after-k fallback dies to the step-time
     * give-back with ANY tail. The QUESTION ({@code ?}, min 0 max 1) and
     * the open loops ({@code * +}, min <= 1 max unbounded) keep the
     * tail-compatibility test.
     */
    private static boolean boundedCounted(Ast.Repeat r) {
        return (r.max >= 2 && r.max != Integer.MAX_VALUE) || r.min >= 2;
    }

    /**
     * Whether the construct can consume a cluster-CONTINUATION code
     * point (one of the probes) — the truncated exit's continuation
     * survives only through such a construct. Deliberately
     * over-approximate on alternations, concatenations and repeats: a
     * probe hit anywhere under the node counts.
     */
    private static boolean canRide(Ast node) {
        if (node instanceof Ast.Atomic) {
            Ast.Atomic a = (Ast.Atomic) node;
            // A \X can start on a continuation-led arm; a plain atomic
            // group is its body.
            return a.cutReject || canRide(a.body);
        }
        if (node instanceof Ast.Concat) {
            for (Ast c : ((Ast.Concat) node).children) {
                if (canRide(c)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof Ast.Alt) {
            for (Ast c : ((Ast.Alt) node).children) {
                if (canRide(c)) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof Ast.Repeat) {
            return canRide(((Ast.Repeat) node).body);
        }
        if (node instanceof Ast.Dot) {
            return true; // the dot matches marks (dotall aside, 0x0301 passes)
        }
        if (node instanceof Ast.Symbol) {
            int cp = ((Ast.Symbol) node).c;
            for (int p : CONTINUATION_PROBES) {
                if (cp == p) {
                    return true;
                }
            }
            return false;
        }
        if (node instanceof Ast.ClassExpr) {
            Ast.ClassExpr ce = (Ast.ClassExpr) node;
            if (ce.negated) {
                return true; // [^x] admits every continuation code point
            }
            for (Ast.ClassExpr.Item item : ce.items) {
                if (item instanceof Ast.ClassExpr.Member) {
                    Ast.ClassExpr.Member m = (Ast.ClassExpr.Member) item;
                    for (int p : CONTINUATION_PROBES) {
                        if (p >= m.lo && p <= m.hi) {
                            return true;
                        }
                    }
                } else if (item instanceof Ast.ClassExpr.Table) {
                    int[] rs = ((Ast.ClassExpr.Table) item).ranges;
                    for (int i = 0; i + 1 < rs.length; i += 2) {
                        for (int p : CONTINUATION_PROBES) {
                            if (p >= rs[i] && p <= rs[i + 1]) {
                                return true;
                            }
                        }
                    }
                } else if (item instanceof Ast.ClassExpr.Shorthand) {
                    if (((Ast.ClassExpr.Shorthand) item).negated) {
                        return true;
                    }
                    // \d \w \s contain no continuation code point
                }
            }
            return false;
        }
        if (node instanceof Ast.Shorthand) {
            // Negated shorthands (\D \W \S) admit marks; \d \w \s do not.
            return ((Ast.Shorthand) node).negated;
        }
        if (node instanceof Ast.FoldLiteral) {
            // A case-folded literal: marks have no case orbit, so a
            // folded literal is never a continuation code point.
            return false;
        }
        // Assertions, tags, empty: consume nothing.
        return false;
    }
}
