package io.github.jemmix.tdfa.core.engine;

import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * A compiled, immutable matching engine: compile once, match many.
 *
 * <p>This is the core-tier interface of the TDFA pipeline — a tagged DFA
 * (Borsotti–Trofimovich 2022 TDFA(1), paper Algorithm 3) fronted by an
 * execution strategy. The reference implementation is the table interpreter
 * ({@code TdfaRunner}); the ASM module generates a dedicated class per
 * pattern implementing this interface. Third parties may supply their own
 * implementations via {@link io.github.jemmix.tdfa.core.compile.RegexEngineFactory}.
 *
 * <p>The surface is find-shaped: {@link #find}, {@link #match} and
 * {@link #findAll} run leftmost-first (or leftmost-longest, per the
 * compile) search semantics over the engine's artifact, plus the boolean
 * whole-input probe {@link #matches}. Exact whole-input matching with
 * captures is a facade concern: the facade's one artifact is whole-exact
 * (its pike cut never fired, or its partial-whole side table recorded
 * the uncut continuations) and
 * {@code Pattern.compile(...).matcher(...).matches()} walks it through
 * the narrow {@link WholeEngine} seam (find-only facade compiles —
 * {@code FIND_ONLY} — refuse that surface instead of walking);
 * implementors of this interface carry no whole-match obligation beyond
 * {@link #matches}'s documented contract.
 *
 * <p>Implementations must be effectively immutable and safe for concurrent
 * use from multiple threads (per-match state lives in the returned
 * {@link MatchResult} and the caller's {@link MatchScratch} carrier, not in
 * the engine).
 */
public interface RegexEngine {

    /** {@link #probeEndFlags} bit: the search engine hit the end of the
     *  region (more input could change the result). */
    int PROBE_HIT_END = 1;

    /** {@link #probeEndFlags} bit: more input could UNDO the reported
     *  result (an end-anchor or past-end word boundary carried it). */
    int PROBE_REQUIRE_END = 2;

    /**
     * Match the entire input (anchored both ends).
     *
     * <p><b>Artifact contract.</b> Exact over artifacts whose transitions
     * keep whole-match continuations: both-ends-anchored artifacts,
     * cut-free (unpruned) artifacts, and any pruned artifact whose
     * compile-time pike cut never fired. Over a pruned UNANCHORED artifact
     * where the cut deleted continuations (e.g. find compiles of
     * {@code (a|ab)}-class patterns), this may reject an input the pattern
     * whole-matches — the boolean walk shares the whole-engine artifact
     * requirement; use the facade's {@code Pattern.matcher().matches()},
     * which always carries a whole-exact engine.
     */
    boolean matches(CharSequence input);

    /** Whether any match exists anywhere in the input. */
    boolean find(CharSequence input);

    /**
     * Find the leftmost match starting at or after {@code from}, returning
     * its capture registers, or {@code null} if none.
     *
     * <p>Contract: {@code from} must lie in {@code [0, input.length()]} and
     * {@code input} must be non-null — otherwise implementations throw
     * {@link IndexOutOfBoundsException} / {@link NullPointerException}
     * respectively. Both tiers enforce the bounds check before the walk
     * (the interpreter inline, the generated ladder via an emitted check
     * that delegates the identical throw), so an out-of-range {@code from}
     * never surfaces as a corrupt match or a wrong {@code null}. The input
     * must not be mutated during the call.
     *
     * <p>The caller's {@link MatchScratch} holds the reusable per-match
     * buffers (register file, simulation sets), so a {@link Matcher}
     * iterating {@code find()} over one input pools them across calls
     * instead of allocating per call. {@code null} is allowed — engines
     * allocate a carrier on demand at the (cold) points that consume one,
     * so carrier-free engines ({@link #wantsScratch()} {@code false}) pay
     * nothing on their hot paths. A non-null carrier is never retained
     * beyond the call, and is a pure reuse hint — never semantic.
     */
    MatchResult match(CharSequence input, int from, MatchScratch scratch);

    /** Number of capturing groups (excluding group 0). */
    int groupCount();

    /** Unmodifiable name&rarr;index map for named capturing groups. */
    Map<String, Integer> namedGroups();

    /** Cost estimate: the number of states in the compiled DFA. */
    int programSize();

    /**
     * Whether this engine's hot paths consume the caller's {@link MatchScratch}
     * carrier. Used by {@link Matcher} to skip carrier allocation entirely for
     * engines that don't want one (the ASM tier's zero-register leaves borrow
     * nothing on their hot paths — only cold fallback strategies need a
     * carrier, and those allocate on demand). A pure hint for allocation:
     * the carrier is never semantic either way.
     */
    default boolean wantsScratch() {
        return true;
    }

    /**
     * Region-confined search — the {@code java.util.regex.Matcher} bounds
     * family: the leftmost match with its start in {@code [from, to)},
     * position predicates evaluated under the bounds flags (anchoring:
     * {@code ^}/{@code $}/{@code \A}/{@code \Z}/{@code \z} anchor at the
     * region edges vs the true text edges; transparent: {@code \b}/{@code \B}
     * read their neighbors beyond the region edges vs treating it as the
     * whole text). Result positions are ABSOLUTE input positions.
     *
     * <p>Cold-path machinery (matcher regions are a cold API): the built-in
     * tiers implement it natively ({@code TdfaRunner}); a third-party engine
     * that does not override rejects loudly rather than answering a region
     * query over the wrong bounds. The default-bounds region combo
     * (anchoring on, transparent off) needs no special support — the
     * matcher serves it through {@link #match} over a subSequence view.
     */
    default MatchResult matchRegion(CharSequence input, int regionFrom, int scanFrom, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch scratch) {
        throw new UnsupportedOperationException("region bounds are not supported by engine " + getClass().getName()
            + " — override RegexEngine.matchRegion to serve them");
    }

    /**
     * Region-confined lookingAt — the anchored-at-{@code from} twin of
     * {@link #matchRegion} (see there; same bounds-flag contract).
     */
    default MatchResult matchRegionLookingAt(CharSequence input, int from, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch scratch) {
        throw new UnsupportedOperationException("region bounds are not supported by engine " + getClass().getName()
            + " — override RegexEngine.matchRegionLookingAt to serve them");
    }

    /**
     * Region-confined WHOLE match — {@code Matcher.matches()}'s discipline
     * under the bases contract of {@link #matchRegion} (the accept must
     * land at {@code to}). Served by the machinery only for regions the
     * subSequence view cannot express faithfully (the cut-pair region —
     * see {@code TdfaRunner.matchRegionWhole}); third-party engines that
     * do not override reject loudly.
     */
    default MatchResult matchRegionWhole(CharSequence input, int from, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch scratch) {
        throw new UnsupportedOperationException("region bounds are not supported by engine " + getClass().getName()
            + " — override RegexEngine.matchRegionWhole to serve them");
    }

    /**
     * The end-state probe behind the matcher's {@code hitEnd()}/
     * {@code requireEnd()} — a cold, tagless re-derivation over the
     * engine's artifact (the flags java's nodes record during the walk;
     * {@code TdfaRunner} documents the exact correspondence). Returns
     * {@code 0} or {@code PROBE_HIT_END | PROBE_REQUIRE_END}-composed
     * bits.
     *
     * <p>Contract mirrors {@link #matchRegion} for the bounds flags;
     * third-party engines that do not override reject loudly.
     *
     * <p>{@code anchoredOp} names the operation the flags are derived
     * for, mirroring java's per-operation reset: {@code false} is
     * {@code find()} (an unanchored search — java's {@code Start}-node
     * scan rule applies on failure), {@code true} is
     * {@code matches()}/{@code lookingAt()} (java's {@code match()}
     * entry — the anchored walk's own flags only; a failed anchored op
     * never reports the scan rule). Consulted on the failure path only;
     * the success replay is the winning walk either way.
     *
     * <p>{@code wholeOp} names the tail discipline of a matched
     * {@code anchoredOp}: {@code true} for {@code matches()} (the accept
     * must land at {@code to} — java's ENDANCHOR backtracker explores
     * the alternatives that find() and lookingAt() cut as leftmost-first
     * dead markers, so the replay and the failure walk read the
     * artifact's uncut whole relation), {@code false} for the rest.
     */
    default int probeEndFlags(CharSequence input, int from, int to, boolean anchoringBounds, boolean transparentBounds,
        int matchStart, int matchEnd, boolean matched, boolean anchoredOp, boolean wholeOp, int gBase, int gbO) {
        throw new UnsupportedOperationException("hitEnd/requireEnd probing is not supported by engine "
            + getClass().getName() + " — override RegexEngine.probeEndFlags to serve it");
    }

    /**
     * Whether the artifact consults ANY position predicate ({@code ^},
     * {@code \A}, {@code $}, {@code \z}, {@code \b} …): the matcher's
     * region routing needs it — a predicate-free artifact answers a
     * subSequence view identically under every bounds-flag combo, a
     * predicate-carrying one only under the default combo.
     */
    default boolean usesPositionPredicates() {
        return true;
    }

    /**
     * Whether this artifact consults the previous-match base ({@code \G}).
     * Such artifacts serve through the machinery matcher — its ops ARM the
     * carrier's base — and the run ladder routes them through the
     * region-generalized walk; the emitted shells read this to route their
     * hot methods to the machinery implementations (emission-time
     * selection, no runtime check).
     */
    default boolean usesPrevMatchEnd() {
        return false;
    }

    /**
     * Whether this artifact consults the grapheme-cluster boundary
     * ({@code \b{g}}) — the boundary scan reads the carrier's origin, so
     * such artifacts serve through the machinery (emission-time routing,
     * the {@code \G} posture).
     */
    default boolean usesGraphemeBounds() {
        return false;
    }

    /**
     * Whether this artifact consults the {@code $} end-anchor family —
     * plain {@code $}, {@code \Z}, {@code (?m)$} and their scoped
     * {@code (?-d)} twins. java's {@code Dollar} refuses the position
     * between {@code \r} and {@code \n} by reading the character BEFORE
     * the position against the full text, under every bounds combo; a
     * region view that starts at that {@code \n} cannot see the
     * {@code \r}, so the matcher routes such regions through the region
     * seam (full input, the same read java makes).
     */
    default boolean usesDollarEnds() {
        return false;
    }

    /**
     * Iterate all non-overlapping matches, advancing past each; zero-width
     * matches advance by one position. The returned iterable is lazy and
     * single-use per {@code iterator()} call; each element is an independent
     * {@link MatchResult} snapshot.
     *
     * <p>The iteration pools one scratch carrier across its elements (when
     * the engine {@link #wantsScratch() wants} one), so a full scan pays the
     * register/buffer growth once instead of per match.
     */
    default Iterable<MatchResult> findAll(CharSequence input) {
        return () -> new Iterator<MatchResult>() {
            private int from = 0;
            private final MatchScratch sc = wantsScratch() ? new MatchScratch() : null;
            private MatchResult next = advance();

            private MatchResult advance() {
                if (from > input.length()) {
                    return null;
                }
                MatchResult m = match(input, from, sc);
                if (m == null) {
                    return null;
                }
                from = (m.end(0) == m.start(0)) ? m.end(0) + 1 : m.end(0);
                return m;
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public MatchResult next() {
                MatchResult r = next;
                if (r == null) {
                    throw new NoSuchElementException();
                }
                next = advance();
                return r;
            }
        };
    }
}
