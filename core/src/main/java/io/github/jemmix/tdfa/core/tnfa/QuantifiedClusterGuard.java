package io.github.jemmix.tdfa.core.tnfa;

import io.github.jemmix.tdfa.core.ast.Ast;
import io.github.jemmix.tdfa.core.budget.UnsupportedPatternException;

import java.util.List;

/**
 * The cluster composition guard: REFUSES a pattern whose {@code \X} atom
 * sits where the flat DFA cannot tell two invocations of the atom apart —
 * the fork-grammar boundary (docs/fuzz-jur-2026-11-25.md, the
 * truncated-exit family and the 2026-12-24 soak's cross-invocation
 * residue).
 *
 * <p>Why refusal and not a fix: the engine's {@code \X} atom is the
 * grapheme automaton expanded at compile time, lowered as an atomic
 * construct; java's atom is one node that never stops inside a cluster
 * and is entered afresh by every backtracking path. In the subset
 * construction two threads of the SAME construct — a loop's next
 * iteration beside its own earlier exit, or a second path's fresh entry
 * beside the first path's completed exit — land on the same NFA states
 * carrying the same two fork bits, and no compile-time rule and no
 * stateless walk can tell which invocation a config belongs to (the
 * kernel merge is the wall: four measured attempts are in the triage
 * record; the 2026-12-24 trail added the per-invocation fresh-entry
 * bit, rejected by the same merge). The flat-DFA design has no third
 * construction, so these patterns are refused: java.util.regex supports
 * them, this engine does not.
 *
 * <p>The detector is structural, on the resolved tree. A refusal shape is
 * a {@code \X} wrap ({@link Ast.Atomic#cutReject}) in either of two
 * positions:
 * <ul>
 *   <li><b>Under a quantifier, with anything after it</b> — {@code \X+a},
 *       {@code (?:\X)+a}, {@code \X{1,2}\X\X}, {@code \X?\b{g}\XZ}.
 *       The loop's fallback exit and the truncated exit share their bits
 *       (the 2026-12-24 soak: {@code \X+a} on {@code " a\u0301"} under
 *       {@code (?m)}, on a non-String input and in the multi-valued
 *       compile found nothing where java matches {@code [0,2)}; the E7
 *       cluster-cut check, keyed on those bits, rejects the legitimate
 *       fallback). Quantifier-final shapes ({@code \X+}, {@code \X{1,2}})
 *       are exact and not refused.</li>
 *   <li><b>After a construct of variable length</b> — {@code .*\XZ},
 *       {@code a?\Xb}, {@code (?:ab|a)\Xb}, {@code a{0,2}\Xb}. Two
 *       paths reach the atom at one position, one already inside it: the
 *       step-time give-back, fired by one invocation's body, drops the
 *       other's completed exit (all four walks find nothing where java
 *       matches). A fixed-length prefix — a literal, an anchor, an
 *       equal-length alternation, a preceding unquantified {@code \X} —
 *       puts one thread at the entry and stays exact.</li>
 * </ul>
 *
 * <p>Not refused: the unquantified compositions with fixed-length
 * prefixes ({@code \X\X} on {@code "a\u0301"} — with no re-entry the
 * step-time give-back fires and the E7/E9 accept-level checks hold the
 * line, measured at parity) and every quantifier-final shape.
 */
final class QuantifiedClusterGuard {
    /**
     * Cluster-continuation probe code points: Extend (U+0301), ZWJ
     * (U+200D), VARIATION SELECTOR-16 (U+FE0F), regional indicator A
     * (U+1F1E6). Kept for the message's diagnosis of a following
     * construct that can ride a truncated cluster exit.
     */
    private static final int[] CONTINUATION_PROBES = {0x0301, 0x200D, 0xFE0F, 0x1F1E6};

    private QuantifiedClusterGuard() {
    }

    /**
     * @param ast the meaning-resolved tree
     * @throws UnsupportedPatternException when a {@code \X} composition
     *         the flat DFA cannot answer exactly is detected
     */
    static void check(Ast ast) {
        Shape found = scan(ast, null, null, false);
        if (found != null) {
            throw new UnsupportedPatternException(found.message());
        }
    }

    /** The refusal found, with the shape it was found in. */
    private static final class Shape {
        private final boolean quantified;
        private final boolean ridable;

        private Shape(boolean quantified, boolean ridable) {
            this.quantified = quantified;
            this.ridable = ridable;
        }

        private String message() {
            return quantified
                ? "pattern unsupported: a quantified \\X is followed by a construct"
                    + (ridable
                        ? " its truncated-exit continuation can ride — deciding it needs unbounded lookahead over the"
                            + " cluster continuation"
                        : " — the loop's fallback exit and the truncated exit are one config to the flat DFA")
                    + " (java.util.regex supports this pattern, this engine does not; see"
                    + " docs/fuzz-jur-2026-11-25.md, the truncated-exit family)"
                : "pattern unsupported: \\X follows a construct of variable length — two paths enter the atom at"
                    + " one position and the flat DFA cannot tell their invocations apart (java.util.regex"
                    + " supports this pattern, this engine does not; see docs/fuzz-jur-2026-11-25.md, the"
                    + " truncated-exit family)";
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
     * @param variableBefore whether a construct of variable length
     *                  precedes on this path (an earlier sibling at this
     *                  or an enclosing Concat level)
     * @return the refusal shape found, or null
     */
    private static Shape scan(Ast node, Ast.Repeat enclosing, Ast following, boolean variableBefore) {
        if (node instanceof Ast.Atomic) {
            Ast.Atomic a = (Ast.Atomic) node;
            if (a.cutReject) {
                if (enclosing != null && following != null) {
                    return new Shape(true, canRide(following));
                }
                if (variableBefore) {
                    return new Shape(false, false);
                }
                return null;
            }
            return scan(a.body, enclosing, following, variableBefore);
        }
        if (node instanceof Ast.Concat) {
            List<Ast> ch = ((Ast.Concat) node).children;
            // The flag an ATOM sees is "variable length strictly before
            // it": walk the children with a running prefix.
            boolean prefixVariable = variableBefore;
            for (int i = 0; i < ch.size(); i++) {
                Ast child = ch.get(i);
                Ast follow = i + 1 < ch.size() ? ch.get(i + 1) : following;
                Shape found = scan(child, enclosing, follow, prefixVariable);
                if (found != null) {
                    return found;
                }
                if (width(child, true) < 0) {
                    prefixVariable = true;
                }
            }
            return null;
        }
        if (node instanceof Ast.Alt) {
            // Alternatives share the alt's own continuation and its
            // prefix; a later alternative is an alternative, not a
            // following construct.
            for (Ast c : ((Ast.Alt) node).children) {
                Shape found = scan(c, enclosing, following, variableBefore);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }
        if (node instanceof Ast.Repeat) {
            Ast.Repeat r = (Ast.Repeat) node;
            // Inside the quantifier the external following is what the
            // loop's exit reaches; the next-iteration arm is the body
            // itself (exact when nothing follows).
            return scan(r.body, r, following, variableBefore);
        }
        return null;
    }

    /** The construct's width in code points, or -1 when it varies
     *  (the variable-length test of the second refusal shape). A
     *  {@link Ast.Atomic#cutReject} wrap is one unit when
     *  {@code clusterIsUnit} (one cluster: its own alternatives commit, one
     *  thread leaves); its body's width otherwise. */
    static long width(Ast node, boolean clusterIsUnit) {
        if (node instanceof Ast.Empty || node instanceof Ast.Assertion || node instanceof Ast.Tag) {
            return 0;
        }
        if (node instanceof Ast.Symbol || node instanceof Ast.Dot || node instanceof Ast.FoldLiteral
            || node instanceof Ast.Shorthand || node instanceof Ast.ClassExpr) {
            return 1;
        }
        if (node instanceof Ast.Atomic) {
            Ast.Atomic a = (Ast.Atomic) node;
            if (a.cutReject && clusterIsUnit) {
                return 1;
            }
            return width(a.body, clusterIsUnit);
        }
        if (node instanceof Ast.Concat) {
            long sum = 0;
            for (Ast c : ((Ast.Concat) node).children) {
                long w = width(c, clusterIsUnit);
                if (w < 0) {
                    return -1;
                }
                sum += w;
            }
            return sum;
        }
        if (node instanceof Ast.Alt) {
            long width = -1;
            for (Ast c : ((Ast.Alt) node).children) {
                long w = width(c, clusterIsUnit);
                if (w < 0 || (width >= 0 && w != width)) {
                    return -1;
                }
                width = w;
            }
            return width;
        }
        if (node instanceof Ast.Repeat) {
            Ast.Repeat r = (Ast.Repeat) node;
            long w = width(r.body, clusterIsUnit);
            if (w == 0) {
                return 0; // a zero-width body consumes nothing, however often it repeats
            }
            if (w < 0 || r.min != r.max || r.max == Integer.MAX_VALUE) {
                return -1;
            }
            return w * r.min;
        }
        return -1;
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
                } else {
                    // A nested class asks the same question of itself.
                    if (canRide(((Ast.ClassExpr.Nested) item).expr)) {
                        return true;
                    }
                }
            }
            if (ce.intersect != null) {
                // Over-approximate: a probe hit in any && operand counts.
                for (List<Ast.ClassExpr.Item> operand : ce.intersect) {
                    if (canRide(new Ast.ClassExpr(operand, false, ce.ci, ce.uni))) {
                        return true;
                    }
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
