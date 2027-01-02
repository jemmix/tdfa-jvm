package io.github.jemmix.tdfa.core.engine;

import io.github.jemmix.tdfa.core.emit.EmittedSurface;

import java.nio.charset.StandardCharsets;
import java.util.Spliterator;
import java.util.Spliterators.AbstractSpliterator;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Stateful matcher over one input: find-iteration, group access, and the
 * full replacement machinery ({@code replaceAll}/{@code replaceFirst}/
 * {@code appendReplacement}/{@code appendTail}), mirroring the re2j /
 * {@code java.util.regex.Matcher} surface on top of a {@link RegexEngine}
 * — the {@code java.util.regex} region/bounds family
 * ({@code region}/{@code useTransparentBounds}/
 * {@code useAnchoringBounds}/{@code hitEnd}/{@code requireEnd}) beside
 * it (both facades' matchers share this class; the jur facade is the
 * one that claims the family). Implements
 * {@link java.util.regex.MatchResult} so the matcher works wherever the
 * JDK interface is expected.
 *
 * <p><b>Shell contract.</b> This class is also the base for per-pattern
 * generated matchers (ASM tier): the bookkeeping state below is
 * {@code protected}, and the three hot entry points — {@link #find()},
 * {@link #matches()}, {@link #lookingAt()} — are overridable. A generated
 * subclass inlines the bookkeeping and calls its engine directly with a
 * statically-known receiver type, so the call chain devirtualizes
 * end-to-end; all cold machinery is inherited unchanged (one brain, thin
 * generated hot paths). This matcher also owns the {@link #scratch}
 * carrier the generated shells hand to their carrier-aware engine calls
 * (register/buffer reuse across find iterations, released with the
 * matcher).
 */
public class Matcher implements java.util.regex.MatchResult {

    /** Mutable ONLY through {@code PatternMatcher.usePattern} (machinery-tier matchers). */
    private RegexEngine engine;

    /** Mutable ONLY through {@code PatternMatcher.usePattern} (machinery-tier matchers). */
    private WholeEngine wholeEngine;

    @EmittedSurface // the 7 fields below are linked by name from generated shells
    protected CharSequence input;

    @EmittedSurface
    protected int inputLength;

    @EmittedSurface
    protected MatchResult match;

    @EmittedSurface
    protected boolean hasMatch;

    @EmittedSurface
    protected int lastMatchStart;

    @EmittedSurface
    protected int lastMatchEnd;

    @EmittedSurface
    protected int appendPos;

    /**
     * This matcher's scratch carrier (register file + simulation buffers),
     * reused across every match operation on this matcher and freed with it
     * — the re2j {@code Matcher} shape: the stateful matcher owns the
     * mutable buffers, the engine stays immutable and thread-safe. Allocated
     * only when one of this matcher's engines {@link RegexEngine#wantsScratch()
     * wants} a carrier; otherwise {@code null}, and the engines allocate on
     * demand at their (cold) carrier-consuming fallbacks — carrier-free
     * engines then run this matcher's whole ladder without a single scratch
     * allocation.
     */
    @EmittedSurface // emitted shells read this field (carrier-aware engine calls)
    protected MatchScratch scratch;

    // ---- region bounds (the java.util.regex Matcher family) ----

    /** Region start; {@code 0} while inactive (see {@link #regionTo}). */
    @EmittedSurface // emitted find()/matches()/lookingAt() bail to super when a region is active
    protected int regionFrom;

    /** Region end (exclusive); {@code -1} = no region (the full input). */
    @EmittedSurface
    protected int regionTo = -1;

    /** Whether {@code ^}/{@code $}/{@code \A}/{@code \Z}/{@code \z} anchor at the region edges (java's default). */
    @EmittedSurface
    protected boolean anchoringBounds = true;

    /** Whether {@code \b}/{@code \B} read their neighbors beyond the region edges (java's default: opaque). */
    @EmittedSurface
    protected boolean transparentBounds;

    /** Whether the LAST match operation was an anchored one
     * ({@code matches()}/{@code lookingAt()}) vs an unanchored
     * {@code find()} — the one fact the cold {@code hitEnd}/
     * {@code requireEnd} derivation needs to mirror java's
     * per-operation flag reset (a failed anchored op reports the
     * anchored walk's flags only, never the failed-search scan rule).
     * Emitted shells maintain it in their inlined fast paths. */
    @EmittedSurface // emitted find()/matches()/lookingAt() store their op mode
    protected boolean lastOpAnchored;

    /** Whether the LAST operation was {@code matches()} — the whole-tail
     *  discipline. The cold derivation replays a winning walk on the
     *  artifact's UNcut whole relation for it (java's ENDANCHOR
     *  backtracker explores the alternatives that find() and lookingAt()
     *  cut as leftmost-first dead markers) and on the pruned relation
     *  otherwise. Emitted shells maintain it beside
     *  {@link #lastOpAnchored}. */
    @EmittedSurface // emitted find()/matches()/lookingAt() store their op mode
    protected boolean lastOpWhole;

    /** The start position of the LAST find()'s search (the failed-search
     *  probe's scan origin — java's {@code Start} scan began there, not
     *  at the region head). Maintained by {@link #find()} only; the
     *  anchored ops always start at the region head. */
    @EmittedSurface // emitted find() stores its search start
    protected int lastSearchFrom;

    /** The last {@code find()} returned WITHOUT executing a search (the
     *  continuation start passed the region end — java's
     *  {@code nextSearchIndex > to} early return): hitEnd/requireEnd
     *  still belong to the LAST EXECUTED search, so the cold probe
     *  derives from the previous match instead of a failed scan. Emitted
     *  shells maintain it in their inlined fast paths. */
    @EmittedSurface // emitted find()/matches()/lookingAt() maintain it
    protected boolean searchSkipped;

    /**
     * The find() that bumps past the input after an empty match (java's
     * {@code nextSearchIndex > to}): it returns false and executes no
     * search, and java leaves the previous match current — {@code hasMatch}
     * true, {@code start()}/{@code end()} as they were, the flags as they
     * were — while {@code group()} answers {@code null}. Read by
     * {@link #group(int)}; written by {@link #find()} here and by the
     * emitted shells' inlined copy of it.
     */
    @EmittedSurface // emitted find()/matches()/lookingAt() maintain it
    protected boolean bumpedOut;

    /** Whether a search has EXECUTED since the last {@link #reset()} — the
     *  hitEnd/requireEnd flags belong to the last executed search, and
     *  java's reset() does not touch them: after a reset (a region(), a
     *  find(int), a reset(input)) they still answer for the search before
     *  it, and a matcher that never searched answers false. Set by every
     *  executing operation; the bump-past-the-end early return executes
     *  nothing and leaves it. */
    @EmittedSurface // emitted find()/matches()/lookingAt() set it
    protected boolean searchExecuted;

    // The probe inputs of the last EXECUTED search, kept across reset().

    private boolean probeKept;
    private boolean kMatched, kAnchored, kWhole, kAnchoringBounds, kTransparentBounds;
    private int kFrom, kTo, kStart, kEnd, kGBase, kGbOrigin;
    /** The text the kept inputs index — reset(CharSequence) swaps the
     *  input BEFORE the reset, and java's flags answer for the search
     *  over the OLD text. */
    private CharSequence kInput;

    /**
     * The lane's find() resume rule ({@link io.github.jemmix.tdfa.core.tnfa.Semantics#isFindRestartsFromBeginning()}):
     * set when the RE2 lineage's reading applies — a {@code find()} with no
     * match to continue from scans from the beginning — read by
     * {@link #nextSearchIndex()} and by the emitted shells' inlined copy.
     * Unset: java.util.regex's reading, resume at the last match's end.
     */
    @EmittedSurface // emitted find() reads the field
    protected boolean findRestartsFromBeginning;

    /** The lane's replacement grammar ({@link PatternMatcher} reads it off
     *  the pattern): java's rejects a stray {@code '$'} and a trailing
     *  {@code '\\'}; the re2j lineage reads both literally. */
    @EmittedSurface // set by PatternMatcher's constructor, read at replacement time
    protected boolean strictReplacement;

    /** The {@code \G} base — java's {@code oldLast} protocol, source-pinned
     *  (vendored Matcher.search/match): a match operation has executed
     *  since the last reset ({@code reset()}, and {@code region()}/
     *  {@code find(int)} through it) or not. When one has, the base is
     *  {@link #lastMatchEnd} — java's end-of-op {@code oldLast = last},
     *  success and failure alike ({@code last} only moves on success);
     *  read lazily at the NEXT op's arming so it is the post-op value.
     *  When none has, the base is the op's own start (java's
     *  {@code oldLast < 0} sentinel). Skipped searches (the early
     *  return) never arm, exactly like java's. Machinery-only: emitted
     *  fast paths never serve {@code \G} artifacts (the shell routes
     *  those ops here — the base is matcher state the inlined lanes
     *  cannot arm). */
    private boolean gBaseSet;

    /** The base the LAST EXECUTED operation armed — the cold end-flag
     *  probe's replay input. */
    private int lastOpGBase;

    public Matcher(RegexEngine engine, WholeEngine wholeEngine, CharSequence input) {
        this.engine = engine;
        this.wholeEngine = wholeEngine;
        this.input = input;
        this.inputLength = input.length();
        // The whole engine is always also a RegexEngine by construction
        // (runner or generated class); a carrier-free one says so through
        // that side of its type.
        boolean wholeWants = wholeEngine instanceof RegexEngine && ((RegexEngine) wholeEngine).wantsScratch();
        this.scratch = engine.wantsScratch() || wholeWants ? new MatchScratch() : null;
    }

    /**
     * Rebind the serving engines — {@code usePattern}'s one mutation,
     * confined to the machinery matcher tier (the generated per-pattern
     * matchers bake their engine's concrete type and refuse the
     * operation instead). Public-but-internal.
     */
    protected final void rebindEngines(RegexEngine engine, WholeEngine wholeEngine) {
        this.engine = engine;
        this.wholeEngine = wholeEngine;
    }

    public Matcher reset() {
        keepProbeInputs();
        searchExecuted = false;
        hasMatch = false;
        match = null;
        appendPos = 0;
        lastOpAnchored = false;
        lastOpWhole = false;
        lastSearchFrom = 0;
        searchSkipped = false;
        // java.util.regex: reset() returns the matcher to the DEFAULT
        // region (the whole input); the bounds flags are NOT reset.
        // first/last mirror the JDK's reset values — lastMatchEnd's 0 is
        // what a subsequent failed op writes into the \G base (java's
        // `oldLast = last` end-of-op rule).
        lastMatchStart = -1;
        lastMatchEnd = 0;
        bumpedOut = false;
        gBaseSet = false;
        regionFrom = 0;
        regionTo = -1;
        return this;
    }

    /** JDK 20+ interface default override: whether the last match
     *  operation succeeded (a matcher's own view of the same flag the
     *  snapshot exposes). */
    public boolean hasMatch() {
        return hasMatch;
    }

    /** JDK 20+ interface default override: whether the pattern has a
     *  capture group at {@code group} (index {@code 0} is the whole
     *  match). */
    public boolean hasGroup(int group) {
        return group >= 0 && group <= engine.groupCount();
    }

    public Matcher reset(CharSequence input) {
        // The last executed search ran over the OLD text: keep its probe
        // inputs before the swap (java's flags answer for that search).
        keepProbeInputs();
        searchExecuted = false;
        this.input = input;
        this.inputLength = input.length();
        return reset();
    }

    /** Reset with UTF-8-decoded bytes as the new input (re2j's {@code MatcherInput.utf8}). */
    public Matcher reset(byte[] bytes) {
        return reset(new String(bytes, StandardCharsets.UTF_8));
    }

    // ---- match operations ----

    /** Arm the carrier's {@code \G} base for an operation starting at
     *  {@code opFrom}: the effective java-oldLast reading (the sentinel
     *  takes the op's own start), recorded for the end-flag probe and the
     *  walk's carrier. The "an op executed" fact flips here — arming is
     *  the op's first act, and the skipped-search early return never
     *  reaches it. */
    private void armGBase(int opFrom) {
        lastOpGBase = gBaseSet ? lastMatchEnd : opFrom;
        if (scratch != null) {
            scratch.prevMatchEnd = lastOpGBase;
            // \b{g}'s origin is java's matcher.last — the PREVIOUS op's
            // end, 0-clamped (java's reset value), NOT the sentinel start.
            scratch.gbOrigin = gBaseSet ? lastMatchEnd : 0;
            scratch.gbFirstB = -1; // E5: the precomposed consult is origin-scoped
        }
        gBaseSet = true;
    }

    /** Rebase the armed base for a subSequence view's coordinates: the
     *  view's walk sees view-relative positions, {@code \G} compares
     *  against the base — the default-bounds region IS the text there —
     *  and {@code \b{g}} scans clusters forward from its origin over the
     *  text it is handed. Returns the scan origin's ABSOLUTE value: the
     *  end-flag probe reads absolute coordinates, so the caller restores
     *  it once the walk is done ({@link #restoreGbOrigin}). Only called
     *  when the origin lies inside the view ({@link #gbOriginBeforeView}
     *  is false) — a view-local scan is then the full text's scan, the
     *  two sharing the suffix from the origin. */
    private int rebaseGBaseForView(int origin) {
        int gbAbs = scratch == null ? 0 : scratch.gbOrigin;
        if (scratch != null) {
            scratch.prevMatchEnd = lastOpGBase - origin;
            scratch.gbOrigin = gbAbs - origin;
            scratch.gbFirstB = -1; // view coordinates: recompute lazily
        }
        return gbAbs;
    }

    private void restoreGbOrigin(int gbAbs) {
        if (scratch != null) {
            scratch.gbOrigin = gbAbs;
            scratch.gbFirstB = -1;
        }
    }

    /** Whether a subSequence view of {@code [from, to)} cannot serve this
     *  operation: {@code \b{g}}'s scan origin lies BEFORE the view (after
     *  a reset java's {@code matcher.last} is 0, wherever the region
     *  starts). java scans the FULL text from that origin up to the region
     *  end, so a cluster straddling the region start — an RI pair, CRLF, a
     *  conjunct — can put a boundary inside the region that a view-local
     *  scan never sees (three regional indicators, {@code region(1, 3)}:
     *  java holds at 2, the view's own pairing does not). Those
     *  operations take the seam's full-text walk, where the origin is
     *  absolute natively. Called after {@link #armGBase}. */
    private boolean gbOriginBeforeView(int from) {
        return engine.usesGraphemeBounds() && scratch != null && scratch.gbOrigin < from;
    }

    public boolean matches() {
        lastOpAnchored = true;
        lastOpWhole = true;
        bumpedOut = false;
        searchSkipped = false; // this op executes — the flags become its own
        searchExecuted = true;
        if (regionTo >= 0) {
            return matchesInRegion();
        }
        armGBase(0);
        MatchResult m = wholeEngine.matchWhole(input, scratch);
        hasMatch = m != null;
        hasMatch = m != null;
        if (hasMatch) {
            match = m;
            lastMatchStart = m.start(0);
            lastMatchEnd = m.end(0);
        }
        return hasMatch;
    }

    public boolean lookingAt() {
        lastOpAnchored = true;
        lastOpWhole = false;
        bumpedOut = false;
        searchSkipped = false; // this op executes — the flags become its own
        searchExecuted = true;
        if (regionTo >= 0) {
            return lookingAtInRegion();
        }
        armGBase(0);
        MatchResult m = engine.match(input, 0, scratch);
        if (m != null && m.start(0) == 0) {
            return adopt(m);
        }
        hasMatch = false;
        return false;
    }

    /** Record {@code m} as the current match — the one bookkeeping block
     *  behind every successful operation (the generated shells inline it). */
    private boolean adopt(MatchResult m) {
        match = m;
        hasMatch = true;
        lastMatchStart = m.start(0);
        lastMatchEnd = m.end(0);
        return true;
    }

    public boolean find() {
        lastOpAnchored = false;
        lastOpWhole = false;
        if (regionTo >= 0) {
            return findInRegion();
        }
        return scanFrom(nextSearchIndex());
    }

    /**
     * java.util.regex's find() origin - its {@code last}, bumped by one when
     * the previous match was empty and is still the current one ({@code
     * nextSearchIndex == first}). {@code last} is written by a SUCCESS alone:
     * a failed search leaves it where it was, so the next find() resumes from
     * the last match's end (0 after a reset) and fails again the same way - it
     * never rescans the input before it.
     */
    private int nextSearchIndex() {
        if (!hasMatch && findRestartsFromBeginning) {
            return 0; // the re2j reading: no match state, scan from the beginning
        }
        int next = lastMatchEnd;
        if (hasMatch && lastMatchStart == lastMatchEnd) {
            next++;
        }
        return next;
    }

    public boolean find(int start) {
        if (start < 0 || start > inputLength) {
            throw new IndexOutOfBoundsException("Illegal start index"); // java's text
        }
        // A reset and a scan — exactly java's {@code search(start)} and re2j's
        // {@code genMatch(start, 0)}. The restart index is the scan's argument,
        // never the append position: the reset zeroed that, and
        // appendReplacement/appendTail keep reading from 0, so the text
        // before the restart index stays in the append output.
        reset();
        lastOpAnchored = false;
        lastOpWhole = false;
        return scanFrom(start);
    }

    /** The unanchored scan from {@code start} over the whole input — the one
     *  body behind both {@code find()} spellings (the region route has its own). */
    private boolean scanFrom(int start) {
        // Clamped to the input (see findInRegion): an empty match at the
        // end bumps start past the last valid scan origin.
        lastSearchFrom = Math.min(start, inputLength);
        if (start > inputLength) {
            bumpedOut = true;
            searchSkipped = true; // flags stay the last search's (java's early return)
            return false;
        }
        bumpedOut = false;
        searchSkipped = false;
        searchExecuted = true;
        armGBase(start);
        MatchResult m = engine.match(input, start, scratch);
        if (m == null) {
            hasMatch = false;
            return false;
        }
        return adopt(m);
    }

    // ---- region bounds (the java.util.regex Matcher family) ----

    /**
     * Sets the limits of this matcher's region — the part of the input
     * that will be searched ({@code java.util.regex.Matcher.region}):
     * matching is confined to {@code [start, end)}, position predicates
     * evaluate per the bounds flags ({@link #useAnchoringBounds(boolean)}/
     * {@link #useTransparentBounds(boolean)}), reported positions stay
     * ABSOLUTE input positions, and — exactly like the JDK — invoking
     * this resets the matcher first.
     */
    public Matcher region(int start, int end) {
        // java's three texts, verbatim.
        if (start < 0 || start > inputLength) {
            throw new IndexOutOfBoundsException("start");
        }
        if (end < 0 || end > inputLength) {
            throw new IndexOutOfBoundsException("end");
        }
        if (start > end) {
            throw new IndexOutOfBoundsException("start > end");
        }
        reset();
        regionFrom = start;
        regionTo = end;
        return this;
    }

    /** The region's start index (0 while no region is active). */
    public int regionStart() {
        return regionTo >= 0 ? regionFrom : 0;
    }

    /** The region's end index (the input length while no region is active). */
    public int regionEnd() {
        return regionTo >= 0 ? regionTo : inputLength;
    }

    /**
     * Whether region boundaries are transparent to the boundary-matching
     * constructs ({@code \b}/{@code \B} see their true neighbors across
     * the region edge; the JDK default is {@code false} — the region
     * behaves as the whole text for them). Lookarounds do not exist in
     * this engine (rejected at compile), so the word pair is the whole
     * affected family.
     */
    public boolean hasTransparentBounds() {
        return transparentBounds;
    }

    /** See {@link #hasTransparentBounds()}; takes effect from the next match operation. */
    public Matcher useTransparentBounds(boolean b) {
        transparentBounds = b;
        return this;
    }

    /**
     * Whether the region's boundaries match the anchors
     * ({@code ^}/{@code $}/{@code \A}/{@code \Z}/{@code \z} anchor at the
     * region edges; the JDK default is {@code true} — {@code false} makes
     * them anchor at the TRUE text edges only).
     */
    public boolean hasAnchoringBounds() {
        return anchoringBounds;
    }

    /** See {@link #hasAnchoringBounds()}; takes effect from the next match operation. */
    public Matcher useAnchoringBounds(boolean b) {
        anchoringBounds = b;
        return this;
    }

    /**
     * Whether the end of the (region of) input was hit by the search
     * engine in the last match operation — the
     * {@code java.util.regex.Matcher.hitEnd} contract: when {@code true},
     * more input could change the result of the last search. Re-derived
     * cold (a tagless probe over the artifact), so the hot paths pay
     * nothing and this call is never stale.
     */
    public boolean hitEnd() {
        return (probeEndFlags() & RegexEngine.PROBE_HIT_END) != 0;
    }

    /**
     * Whether more input could UNDO the last result — the
     * {@code java.util.regex.Matcher.requireEnd} contract: when
     * {@code true} and a match was found, appending input could lose it
     * (an end-anchor or past-end word boundary carried the match).
     */
    public boolean requireEnd() {
        return (probeEndFlags() & RegexEngine.PROBE_REQUIRE_END) != 0;
    }

    /**
     * An immutable snapshot of the current match — the machinery's
     * {@code java.util.regex.Matcher.toMatchResult}: bounds, group text
     * and the named-group map stay readable after the matcher iterates
     * on; a failed or un-attempted match yields the JDK's empty shape
     * ({@code -1}/{@code null} reads, no throw).
     */
    public MatchSnapshot toMatchResult() {
        if (!hasMatch || match == null) {
            return MatchSnapshot.empty(input, engine.groupCount());
        }
        return MatchSnapshot.of(input, match, engine.namedGroups());
    }

    /**
     * Replaces every subsequence that matches the pattern with the
     * function's answer — the
     * {@code java.util.regex.Matcher.replaceAll(Function<MatchResult, String>)}
     * spelling; the function sees an immutable {@link #toMatchResult()}
     * snapshot per match, and a {@code null} answer fails with
     * {@link NullPointerException} exactly like the JDK's.
     */
    public String replaceAll(Function<java.util.regex.MatchResult, String> replacer) {
        return replaceLoop(new StringBuilder(), replacer, null, true);
    }

    /**
     * Replaces the first subsequence that matches the pattern with the
     * function's answer (see {@link #replaceAll(java.util.function.Function)}).
     */
    public String replaceFirst(Function<java.util.regex.MatchResult, String> replacer) {
        return replaceLoop(new StringBuilder(), replacer, null, false);
    }

    /** The replace loop behind both spellings: exactly one replacement
     *  unless {@code all}; the function form when {@code replacer} is
     *  given, the literal form otherwise. */
    private String replaceLoop(StringBuilder sb, Function<java.util.regex.MatchResult, String> replacer,
        String replacement, boolean all) {
        reset();
        do {
            if (!find()) {
                break;
            }
            if (replacer != null) {
                appendReplacement(sb, replacer);
            } else {
                appendReplacement(sb, replacement);
            }
        } while (all);
        appendTail(sb);
        return sb.toString();
    }

    /**
     * The function-based twin of {@link #appendReplacement(StringBuilder, String)}:
     * appends the input since the last append position, then the
     * function's answer for the current match.
     */
    public Matcher appendReplacement(StringBuilder sb, Function<java.util.regex.MatchResult, String> replacer) {
        appendHead(sb);
        String r = replacer.apply(toMatchResult());
        if (r == null) {
            throw new NullPointerException("replacer function returned null");
        }
        sb.append(r);
        return this;
    }

    /**
     * The JDK 9+ stream spelling: successive non-overlapping matches as
     * immutable {@link java.util.regex.MatchResult} snapshots
     * ({@code java.util.regex.Matcher.results()} — the same find()
     * iteration, snapshot per element).
     */
    public Stream<java.util.regex.MatchResult> results() {
        return StreamSupport.stream(new AbstractSpliterator<java.util.regex.MatchResult>(Long.MAX_VALUE,
            Spliterator.ORDERED | Spliterator.NONNULL) {
            @Override
            public boolean tryAdvance(Consumer<? super java.util.regex.MatchResult> action) {
                if (!find()) {
                    return false;
                }
                action.accept(toMatchResult());
                return true;
            }
        }, false);
    }

    // ---- internal: region routing ----

    /** java.util.regex's find() protocol over an active region. */
    private boolean findInRegion() {
        int from = regionFrom;
        int to = regionTo;
        int next = Math.max(nextSearchIndex(), from);
        if (next < from) {
            next = from;
        }
        // Clamped to the region: an empty match at the region end bumps
        // past `to` (the probe's scan origin must stay inside [from, to]
        // — java's Start loop starts there and dies immediately).
        lastSearchFrom = Math.min(next, to);
        if (next > to) {
            bumpedOut = true;
            searchSkipped = true; // flags stay the last search's (java's early return)
            return false;
        }
        bumpedOut = false;
        searchSkipped = false;
        searchExecuted = true;
        armGBase(next);
        MatchResult m = searchRegion(from, next, to);
        if (m == null) {
            hasMatch = false;
            return false;
        }
        return adopt(m);
    }

    private boolean lookingAtInRegion() {
        int from = regionFrom;
        int to = regionTo;
        MatchResult m;
        armGBase(from);
        if (anchoringBounds && !transparentBounds && !viewUnsound(from, to) && !gbOriginBeforeView(from)) {
            int gbAbs = rebaseGBaseForView(from);
            m = engine.match(input.subSequence(from, to), 0, scratch);
            restoreGbOrigin(gbAbs);
            if (m != null && m.start(0) == 0) {
                m = MatchResult.shifted(m, from);
            } else {
                m = null;
            }
        } else {
            m = engine.matchRegionLookingAt(input, from, to, anchoringBounds, transparentBounds, scratch);
        }
        if (m == null) {
            hasMatch = false;
            return false;
        }
        return adopt(m);
    }

    private boolean matchesInRegion() {
        int from = regionFrom;
        int to = regionTo;
        armGBase(from);
        // A region end that CUTS a surrogate pair cannot ride the
        // subSequence view (the view's trailing high surrogate is
        // genuinely lone — matchable as one unit — where java's nodes
        // read the full codepoint and require both units inside the
        // region): those regions take the seam's bounded whole walk
        // under every bounds combo. Nor can the view carry a \b{g} whose
        // scan origin precedes the region (gbOriginBeforeView): java
        // scans the full text from it.
        boolean cut = viewUnsound(from, to) || gbOriginBeforeView(from);
        boolean defaultBounds = anchoringBounds && !transparentBounds;
        MatchResult m;
        if (!cut && (defaultBounds || !engine.usesPositionPredicates())) {
            // The whole-region walk over a view: exact under the default
            // bounds combo (the region IS the text for every predicate),
            // and exact for predicate-free artifacts under any combo.
            int gbAbs = rebaseGBaseForView(from);
            m = wholeEngine.matchWhole(input.subSequence(from, to), scratch);
            restoreGbOrigin(gbAbs);
            if (m != null) {
                m = MatchResult.shifted(m, from);
            }
        } else {
            // The seam's bounded whole walk, over the full input with the
            // predicate bases per the flags — as lookingAt()'s: every
            // bounds combo, position predicates included, and the cut or
            // origin-shifted regions the view cannot carry (the walk
            // encodes the cut-pair rule). It used to throw here for a
            // non-default combo over a predicate artifact, where java
            // simply runs its one anchored attempt under those bounds.
            m = engine.matchRegionWhole(input, from, to, anchoringBounds, transparentBounds, scratch);
        }
        if (m == null) {
            hasMatch = false;
            return false;
        }
        return adopt(m);
    }

    /**
     * True when the unit at {@code pos} is a supplementary pair whose LOW
     * half sits at {@code end} — a pair CUT by a region end (inlined from
     * {@code ast.Alphabet.cutPairAt}: the engine package does not depend
     * on ast — the layering gate). At the true text end the high is
     * genuinely lone and matches as a single unit.
     */
    private static boolean cutPairAt(CharSequence s, int pos, int end) {
        if (pos < 0 || end >= s.length() || pos + 1 != end) {
            return false;
        }
        char c0 = s.charAt(pos);
        return c0 >= 0xD800 && c0 <= 0xDBFF && s.charAt(end) >= 0xDC00 && s.charAt(end) <= 0xDFFF;
    }

    /**
     * True when a region START at {@code from} splits a surrogate pair (a
     * LOW half at {@code from} whose HIGH sits at {@code from-1}) —
     * inlined from {@code ast.Alphabet.splitPairStart} (see
     * {@link #cutPairAt}).
     */
    private static boolean splitPairStart(CharSequence s, int from) {
        if (from <= 0 || from >= s.length()) {
            return false;
        }
        char c0 = s.charAt(from);
        return c0 >= 0xDC00 && c0 <= 0xDFFF && s.charAt(from - 1) >= 0xD800 && s.charAt(from - 1) <= 0xDBFF;
    }

    /**
     * Whether a subSequence view of {@code [from, to)} would LIE about the
     * edge units: a surrogate pair CUT by the region end (the view's
     * trailing high is genuinely lone — matchable as one unit — where
     * java's nodes read the full codepoint and need both units inside),
     * a pair SPLIT by the region start (the view's leading low loses
     * its high, and java's codepoint reads across the edge — the word
     * pair's {@code codePointBefore} — diverge), or — in a {@code $}-
     * carrying artifact — a {@code \r\n} SPLIT by the region start
     * ({@link #dollarStraddle}). All take the seam's bounded walk,
     * which reads against the full input.
     */
    private boolean viewUnsound(int from, int to) {
        return cutPairAt(input, to - 1, to) || splitPairStart(input, from) || dollarStraddle(from);
    }

    /**
     * Whether the region starts at the {@code \n} of a {@code \r\n} in a
     * {@code $}-carrying artifact: java's {@code Dollar} reads the unit
     * before the position against the FULL text (never between
     * {@code \r} and {@code \n}) whatever the bounds — {@code \Z},
     * {@code (?m)$} and the scoped {@code (?-d)} twin included — and the
     * view cannot see a {@code \r} that lies before its start (the
     * 2026-12-24 overnight jur soak: {@code $} over {@code region(15, 16)}
     * on {@code "…\r\n\r"} matched at 15 where java holds for 16).
     * {@code ^} and {@code \b} gate that read on the region start
     * (java's {@code Caret}/{@code Bound}), so they stay view-exact.
     */
    private boolean dollarStraddle(int from) {
        return engine.usesDollarEnds() && from > 0 && from < input.length() && input.charAt(from) == '\n'
            && input.charAt(from - 1) == '\r';
    }

    /**
     * One region search from {@code next}: under the DEFAULT bounds combo
     * (anchoring, opaque) a subSequence view is exact for every engine —
     * the region behaves as the whole text for every position predicate —
     * and the result rebases to absolute positions; the opt-out combos
     * route through the engine's region seam (full input, bounded walk,
     * predicate bases per the flags — absolute positions natively).
     * EXCEPT a region end that CUTS a surrogate pair: the view would
     * hand the engine a genuinely-lone high surrogate (matchable as a
     * single unit), where java's nodes read the full codepoint and
     * require both units inside the region — those regions route through
     * the seam too (the bounded walk encodes the cut-pair rule). And
     * EXCEPT a {@code \b{g}} whose scan origin precedes the region
     * ({@link #gbOriginBeforeView}): java scans the full text from it.
     */
    private MatchResult searchRegion(int from, int next, int to) {
        if (anchoringBounds && !transparentBounds && !viewUnsound(from, to) && !gbOriginBeforeView(from)) {
            int gbAbs = rebaseGBaseForView(from);
            MatchResult m = engine.match(input.subSequence(from, to), next - from, scratch);
            restoreGbOrigin(gbAbs);
            return m == null ? null : MatchResult.shifted(m, from);
        }
        return engine.matchRegion(input, from, next, to, anchoringBounds, transparentBounds, scratch);
    }

    /** {@link #reset()} calls this before it wipes the match state: with a
     *  search executed since the last reset, the probe's inputs move into
     *  the kept set (the inputs are the state reset is about to clear). */
    private void keepProbeInputs() {
        if (!searchExecuted) {
            return; // nothing executed since the last keep (or a fresh matcher)
        }
        boolean matched = hasMatch || searchSkipped;
        probeKept = true;
        kMatched = matched;
        kAnchored = lastOpAnchored;
        kWhole = lastOpWhole;
        kAnchoringBounds = anchoringBounds;
        kTransparentBounds = transparentBounds;
        kFrom = regionTo >= 0 ? regionFrom : 0;
        kTo = regionTo >= 0 ? regionTo : inputLength;
        kStart = matched ? lastMatchStart : lastSearchFrom;
        kEnd = matched ? lastMatchEnd : -1;
        kGBase = lastOpGBase;
        kGbOrigin = scratch != null ? scratch.gbOrigin : 0;
        kInput = input;
    }

    /** The cold hitEnd/requireEnd derivation (see {@link #hitEnd()}). */
    private int probeEndFlags() {
        if (!searchExecuted) {
            // No search since the reset: the flags are the previous
            // search's (java's reset leaves them), or a fresh matcher's
            // false.
            if (!probeKept) {
                return 0;
            }
            return engine.probeEndFlags(kInput, kFrom, kTo, kAnchoringBounds, kTransparentBounds, kStart, kEnd,
                kMatched, kAnchored, kWhole, kGBase, kGbOrigin);
        }
        int from = regionTo >= 0 ? regionFrom : 0;
        int to = regionTo >= 0 ? regionTo : inputLength;
        // A skipped search keeps the LAST EXECUTED search's flags (java's
        // nextSearchIndex > to early return) — derive from the previous
        // match, whose spans the matcher still carries.
        boolean matched = hasMatch || searchSkipped;
        return engine.probeEndFlags(input, from, to, regionTo >= 0 ? anchoringBounds : true,
            regionTo >= 0 ? transparentBounds : false, matched ? lastMatchStart : lastSearchFrom,
            matched ? lastMatchEnd : -1, matched, lastOpAnchored, lastOpWhole, lastOpGBase,
            scratch != null ? scratch.gbOrigin : 0);
    }

    // ---- match results ----

    @Override
    public int start() {
        return start(0);
    }

    @Override
    public int end() {
        return end(0);
    }

    @Override
    public int start(int group) {
        ensureMatch();
        checkGroup(group);
        return match.start(group);
    }

    /** java's group-index check, after its match check: a group the pattern
     *  does not have is {@code IndexOutOfBoundsException("No group N")}. */
    private void checkGroup(int group) {
        if (group < 0 || group > engine.groupCount()) {
            throw new IndexOutOfBoundsException("No group " + group);
        }
    }

    @Override
    public int end(int group) {
        ensureMatch();
        checkGroup(group);
        return match.end(group);
    }

    @Override
    public String group() {
        return group(0);
    }

    @Override
    public String group(int group) {
        if (bumpedOut) {
            return null; // java's view after the bump-past-the-end early return
        }
        int s = start(group);
        int e = end(group);
        if (s < 0 || e < 0) {
            return null;
        }
        return input.subSequence(s, e).toString();
    }

    public String group(String name) {
        ensureMatch(); // java's order: the match check comes before the name's
        return group(groupIndex(name));
    }

    /**
     * Every iteration's span of {@code group} (multi-valued readout, BT22
     * §3.1): flat {@code [s0,e0,s1,e1,…]} in match order, {@code (-1,-1)}
     * for iterations that bypassed the group. On a single-valued compile
     * this is just the one reported span.
     */
    public int[] groupSpans(int group) {
        ensureMatch();
        return match.groupSpans(group);
    }

    public int start(String name) {
        ensureMatch(); // java's order: the match check comes before the name's
        return start(groupIndex(name));
    }

    public int end(String name) {
        ensureMatch();
        return end(groupIndex(name));
    }

    @Override
    public int groupCount() {
        return engine.groupCount();
    }

    public int programSize() {
        return engine.programSize();
    }

    // ---- replacement ----

    public String replaceAll(String replacement) {
        return replaceLoop(new StringBuilder(), null, replacement, true);
    }

    public String replaceFirst(String replacement) {
        return replaceLoop(new StringBuilder(), null, replacement, false);
    }

    /** appendReplacement's prologue: the input up to the match, and the
     *  append position moved to the match's end. */
    private void appendHead(StringBuilder sb) {
        ensureMatch();
        if (appendPos < lastMatchStart) {
            sb.append(input, appendPos, lastMatchStart);
        }
        appendPos = lastMatchEnd;
    }

    public Matcher appendReplacement(StringBuilder sb, String replacement) {
        appendHead(sb);
        appendReplacementInternal(sb, replacement);
        return this;
    }

    public Matcher appendReplacement(StringBuffer sb, String replacement) {
        ensureMatch();
        if (appendPos < lastMatchStart) {
            sb.append(input, appendPos, lastMatchStart);
        }
        appendPos = lastMatchEnd;
        StringBuilder tmp = new StringBuilder();
        appendReplacementInternal(tmp, replacement);
        sb.append(tmp);
        return this;
    }

    public StringBuilder appendTail(StringBuilder sb) {
        sb.append(input, appendPos, inputLength);
        return sb;
    }

    public StringBuffer appendTail(StringBuffer sb) {
        sb.append(input, appendPos, inputLength);
        return sb;
    }

    /** Quote {@code \} and {@code $} in {@code s} for use as a literal replacement. */
    public static String quoteReplacement(String s) {
        if (s.indexOf('\\') < 0 && s.indexOf('$') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length() * 2);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '$') {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }

    // ---- internal ----

    private void ensureMatch() {
        if (!hasMatch) {
            throw new IllegalStateException("No match found"); // java's text
        }
    }

    private int groupIndex(String name) {
        Integer idx = engine.namedGroups().get(name);
        if (idx == null) {
            throw new IllegalArgumentException("No group with name <" + name + ">"); // java's text
        }
        return idx;
    }

    /**
     * java.util.regex's replacement grammar (live-JDK probed): {@code $n} and
     * {@code ${n}} are numbered groups, {@code ${name}} a named one, {@code \\}
     * escapes the next character. A bare {@code $name} is NOT a reference —
     * every {@code '$'} that starts neither a numbered nor a braced reference
     * is "Illegal group reference", as is a trailing one; a trailing
     * {@code '\\'} is "character to be escaped is missing". Nothing is
     * appended when the replacement is rejected. The messages are java's.
     */
    private void appendReplacementInternal(StringBuilder sb, String replacement) {
        int gc = groupCount();
        int last = 0;
        int i = 0;
        int m = replacement.length();
        StringBuilder checked = new StringBuilder(m);
        for (; i < m; i++) {
            char c = replacement.charAt(i);
            if (c == '\\') {
                if (i + 1 >= m) {
                    if (strictReplacement) {
                        throw new IllegalArgumentException("character to be escaped is missing");
                    }
                    break; // a trailing backslash is itself, on the re2j reading
                }
                checked.append(replacement, last, i);
                i++;
                checked.append(replacement.charAt(i));
                last = i + 1;
                continue;
            }
            if (c != '$') {
                continue;
            }
            char c2 = i + 1 < m ? replacement.charAt(i + 1) : 0;
            if (c2 == '{') {
                checked.append(replacement, last, i);
                i += 2;
                int j = i;
                while (j < m && replacement.charAt(j) != '}' && replacement.charAt(j) != ' ') {
                    j++;
                }
                String name = replacement.substring(i, j);
                if (name.isEmpty() || j >= m || replacement.charAt(j) != '}') {
                    throw new IllegalArgumentException(strictReplacement
                        ? (name.isEmpty() ? "named capturing group has 0 length name"
                            : "named capturing group is missing trailing '}'")
                        : "named capture group is missing trailing '}'");
                }
                if (strictReplacement && name.charAt(0) >= '0' && name.charAt(0) <= '9') {
                    throw new IllegalArgumentException(
                        "capturing group name {" + name + "} starts with digit character");
                }
                Integer idx = engine.namedGroups().get(name);
                if (idx == null) {
                    throw new IllegalArgumentException(
                        strictReplacement ? "No group with name {" + name + "}" : "No group with name <" + name + ">"); // java's replacement text, then the API's
                }
                String g = group(idx);
                if (g != null) {
                    checked.append(g);
                }
                last = j + 1;
                i = j;
                continue;
            }
            if (c2 < '0' || c2 > '9') {
                if (!strictReplacement) {
                    continue; // the re2j reading: a '$' that starts no reference is itself
                }
                throw new IllegalArgumentException(
                    i + 1 >= m ? "Illegal group reference: group index is missing" : "Illegal group reference");
            }
            checked.append(replacement, last, i);
            int n = c2 - '0';
            for (i += 2; i < m; i++) {
                c2 = replacement.charAt(i);
                if (c2 < '0' || c2 > '9' || n * 10 + c2 - '0' > gc) {
                    break;
                }
                n = n * 10 + c2 - '0';
            }
            if (n > gc) {
                throw new IndexOutOfBoundsException("No group " + n);
            }
            String g = group(n);
            if (g != null) { // a non-participating group contributes nothing
                checked.append(g);
            }
            last = i;
            i--;
        }
        checked.append(replacement, last, m);
        sb.append(checked);
    }
}
