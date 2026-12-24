package io.github.jemmix.tdfa.asm;

import io.github.jemmix.tdfa.core.dfa.StreamEngine;
import io.github.jemmix.tdfa.core.dfa.StreamMatcher;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.emit.EmittedSurface;
import io.github.jemmix.tdfa.core.engine.ChunkSource;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import io.github.jemmix.tdfa.core.engine.MatchScratch;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.engine.WholeEngine;

import java.util.Map;

/**
 * The shared superclass of every generated engine class — the cold,
 * pattern-independent method family every generated class carried as
 * emitted forwarding bytecode before it lived here. The generated class
 * (one per pattern, {@code io.github.jemmix.tdfa.gen.GenN}) extends this,
 * contributes {@code <init>} (and, in INLINED mode, its per-pattern hot
 * paths), and inherits the rest: per-compile emission drops the whole
 * cold family — the region/bounds delegates, the metadata trio, the
 * streaming forward — from every generated classfile (one classload per
 * pattern still; this base is loaded once with the backend).
 *
 * <p>Every method forwards to the embedded {@link TdfaRunner} — exactly
 * the body the emitter wrote for DELEGATE-mode classes and for the cold
 * methods of INLINED ones ({@code TdfaAsmBackend.genMatches},
 * {@code genFind}, {@code genRegionDelegates}, {@code genStreaming},
 * {@code genMetadataMethods}): the runner owns the strategy, the
 * generated class adds nothing inlining these could buy. The three
 * predicate probes forward to the runner's field-read implementations —
 * the same constants the emitter once baked per class (the runner reads
 * them off the same artifact).
 *
 * <p>Match-time shape is unchanged: the shells dispatch on the generated
 * class's own (final) type, so the monomorphic call sites the concrete
 * wiring buys keep their target; an inherited forward and an emitted
 * forward are the same four instructions. {@code public} for linkage
 * only — generated classes ({@code io.github.jemmix.tdfa.gen}) resolve
 * their superclass across packages — but machinery-internal otherwise:
 * never shipped API (the facade types wrap results, never this).
 */
@EmittedSurface
public abstract class DelegateEngineBase implements RegexEngine, WholeEngine, StreamEngine {

    /** The embedded strategy brain — hot INLINED ladders call back into it
     *  for their cold fallbacks. Protected: emitted subclass bytecode reads
     *  it by name ({@code GETFIELD} on this class). */
    @EmittedSurface
    protected final TdfaRunner runner;

    /** Build the base with the embedded runner over the one artifact. */
    protected DelegateEngineBase(Tdfa tdfa) {
        this.runner = new TdfaRunner(tdfa);
    }

    @Override
    public boolean matches(CharSequence input) {
        return runner.matches(input);
    }

    @Override
    public boolean find(CharSequence input) {
        return runner.find(input);
    }

    @Override
    public MatchResult match(CharSequence input, int from, MatchScratch sc) {
        return runner.match(input, from, sc);
    }

    @Override
    public MatchResult matchWhole(CharSequence input, MatchScratch sc) {
        return runner.matchWhole(input, sc);
    }

    @Override
    public MatchResult matchRegion(CharSequence input, int regionFrom, int scanFrom, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch scratch) {
        return runner.matchRegion(input, regionFrom, scanFrom, to, anchoringBounds, transparentBounds, scratch);
    }

    @Override
    public MatchResult matchRegionLookingAt(CharSequence input, int from, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch scratch) {
        return runner.matchRegionLookingAt(input, from, to, anchoringBounds, transparentBounds, scratch);
    }

    @Override
    public MatchResult matchRegionWhole(CharSequence input, int from, int to, boolean anchoringBounds,
        boolean transparentBounds, MatchScratch scratch) {
        return runner.matchRegionWhole(input, from, to, anchoringBounds, transparentBounds, scratch);
    }

    @Override
    public int probeEndFlags(CharSequence input, int from, int to, boolean anchoringBounds, boolean transparentBounds,
        int matchStart, int matchEnd, boolean matched, boolean anchoredOp, boolean wholeOp, int gBase, int gbO) {
        return runner.probeEndFlags(input, from, to, anchoringBounds, transparentBounds, matchStart, matchEnd, matched,
            anchoredOp, wholeOp, gBase, gbO);
    }

    @Override
    public boolean usesPositionPredicates() {
        return runner.usesPositionPredicates();
    }

    @Override
    public boolean usesPrevMatchEnd() {
        return runner.usesPrevMatchEnd();
    }

    @Override
    public boolean usesGraphemeBounds() {
        return runner.usesGraphemeBounds();
    }

    @Override
    public boolean usesDollarEnds() {
        return runner.usesDollarEnds();
    }

    @Override
    public StreamMatcher streamingMatcher(ChunkSource source) {
        return runner.streamingMatcher(source);
    }

    @Override
    public int groupCount() {
        return runner.groupCount();
    }

    @Override
    public Map<String, Integer> namedGroups() {
        return runner.namedGroups();
    }

    @Override
    public int programSize() {
        return runner.programSize();
    }
}
