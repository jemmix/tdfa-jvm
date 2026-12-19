package io.github.jemmix.tdfa.core.engine;

import io.github.jemmix.tdfa.core.emit.EmittedSurface;

/**
 * Per-matcher scratch carrier: the mutable buffers a single match operation
 * borrows — the walk register file ({@code regs}) and the multi-state
 * simulation buffers ({@code live}/{@code next} bitsets, {@code origin}/
 * {@code originNext} tracking). The java.util.regex/re2j shape: the stateful
 * {@link Matcher} owns one carrier for its lifetime and hands it down the
 * match ladder, so the buffers are reused across {@code find()} iterations,
 * shared by the interpreter and the generated tier, and released with the
 * matcher — no {@code ThreadLocal} retention on any thread (retaining grown
 * per-thread scratch would keep ~2 MB alive per thread after one 234 K-state
 * DFA, and virtual threads would pay a fresh Scratch + ThreadLocal entry
 * each).
 *
 * <p><b>Lifecycle.</b> One carrier per {@link Matcher} whose engines want
 * one (see {@code RegexEngine.wantsScratch()}) — carrier-free engines get a
 * {@code null} field and run their whole ladder without a scratch
 * allocation, the carrier-consuming fallbacks allocating a fresh carrier on
 * demand. Callers without a matcher may pass {@code null} down the engine
 * entries for the same effect. Either way the carrier is single-threaded,
 * non-reentrant, and its contents are undefined between operations.
 *
 * <p><b>Correctness contract.</b> Contents are undefined on take — callers
 * fill {@code [0, n)} before reading — and callers must clone before an
 * array escapes (walks clone into their result holder on success). The
 * returned arrays may be longer than {@code n} (grown by a capture-heavier
 * pattern or a larger DFA earlier in the carrier's life); only
 * {@code [0, n)} is meaningful, and downstream consumers (MatchHolder /
 * MatchResult) index within the pattern's sizes, never the array length.
 * Sizes are re-validated on every take; the carrier grows to the largest
 * need seen and never shrinks.
 *
 * <p><b>No nested aliasing.</b> A holder of pooled regs never calls another
 * taker while reading its own {@code [0, n)} window — the one re-entry
 * (the fast walk's non-ASCII fallback into the generic walk) returns the
 * callee's result immediately, and every taker refills before use.
 */
@EmittedSurface // class-level: generated wrappers link the no-arg ctor by descriptor
public final class MatchScratch {

    private int[] regs;
    private int[] live, next, origin, originNext;
    private TagTree tree;

    /**
     * The {@code \G} base (java's {@code oldLast} protocol): the effective
     * previous-match-end the current operation anchors {@code \G} against —
     * the op's start when no previous match, the last match's end otherwise,
     * unchanged by failed searches. Set by the machinery matcher before
     * each engine call; read by walks whose masks consult
     * {@code Tnfa.PREV_MATCH_END} (those artifacts always run with a
     * carrier — the base is the one carrier field that is SEMANTIC).
     */
    public int prevMatchEnd;

    /**
     * The {@code \b{g}} scan origin (java's {@code matcher.last}, the
     * PREVIOUS op's end — 0-clamped like java's reset value). Set beside
     * {@link #prevMatchEnd}; read by walks whose masks consult
     * {@code Tnfa.GRAPH_BOUNDARY} (the cluster scan runs forward from
     * here, java's own operational shape).
     */
    public int gbOrigin;

    /**
     * E5 (docs/grapheme-scan-ladder.md): the FIRST cluster boundary after
     * {@link #gbOrigin} over the current op's text — the precomposed form
     * of the {@code \b{g}} predicate's origin scan, lazily computed by the
     * runner on its first consult of the op and reset to -1 wherever
     * {@code gbOrigin} is written (the origin is op-constant, so the value
     * is too). The ladder's mask machinery reads it in O(1) instead of
     * re-scanning a cluster per gated step.
     */
    public int gbFirstB = -1;

    /**
     * Grow-only register file: returns an array of at least {@code n} ints,
     * cached in this carrier. Contents undefined; refill {@code [0, n)}
     * before reading.
     */
    public int[] takeRegs(int n) {
        int[] r = regs;
        if (r == null || r.length < n) {
            r = new int[n];
            regs = r;
        }
        return r;
    }

    /**
     * Multi-valued tag tree (BT22 &sect;3.1), reset to empty on every take:
     * the caller's walk starts from a clean sequence space and appends as
     * its register ops execute. One grow-only carrier instance, shared by
     * the interpreter and the generated tier exactly like {@link #takeRegs};
     * heads from earlier walks are invalid after the reset by construction.
     */
    public TagTree takeTree() {
        TagTree t = tree;
        if (t == null) {
            t = tree = new TagTree();
        }
        t.reset();
        return t;
    }

    /**
     * Live-set bitset buffer ({@code n} = words, not states): at least
     * {@code n} ints, cached. Contents undefined; zero/fill before use.
     */
    public int[] takeLive(int n) {
        int[] r = live;
        if (r == null || r.length < n) {
            r = new int[n];
            live = r;
        }
        return r;
    }

    /**
     * Second live-set buffer (double-buffered step set of {@link #takeLive}):
     * at least {@code n} ints, cached. Contents undefined; zero before use.
     */
    public int[] takeNext(int n) {
        int[] r = next;
        if (r == null || r.length < n) {
            r = new int[n];
            next = r;
        }
        return r;
    }

    /**
     * Per-state origin tracking buffer ({@code n} = state count): at least
     * {@code n} ints, cached. Contents undefined; seed before use.
     */
    public int[] takeOrigin(int n) {
        int[] r = origin;
        if (r == null || r.length < n) {
            r = new int[n];
            origin = r;
        }
        return r;
    }

    /**
     * Second origin buffer (double-buffered with {@link #takeOrigin}): at
     * least {@code n} ints, cached. Contents undefined; written under bit
     * cover of the paired step set, never read stale.
     */
    public int[] takeOriginNext(int n) {
        int[] r = originNext;
        if (r == null || r.length < n) {
            r = new int[n];
            originNext = r;
        }
        return r;
    }
}
