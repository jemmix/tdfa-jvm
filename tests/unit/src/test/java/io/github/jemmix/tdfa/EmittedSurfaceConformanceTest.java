package io.github.jemmix.tdfa;

import io.github.jemmix.tdfa.asm.DelegateEngineBase;
import io.github.jemmix.tdfa.core.compile.PatternMatcher;
import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.dfa.MatchHolder;
import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.emit.EmittedSurface;
import io.github.jemmix.tdfa.core.engine.ChunkSource;
import io.github.jemmix.tdfa.core.engine.MatchResult;
import io.github.jemmix.tdfa.core.engine.MatchScratch;
import io.github.jemmix.tdfa.core.engine.Matcher;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.engine.TagTree;
import io.github.jemmix.tdfa.core.engine.WholeEngine;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.unicode.UnicodeDataProvider;
import org.junit.jupiter.api.Test;

import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ASM hook surface, enforced. The emitters (TdfaAsmBackend,
 * ShellEmitter) link these members by name through descriptor string
 * constants; renaming or re-signaturing one compiles fine and then breaks
 * pattern compilation with NoSuchMethodError/NoSuchFieldError in
 * production. This test mirrors the emitters' descriptor table: every hook
 * must exist with the exact signature AND carry {@link EmittedSurface}, so
 * drift fails here instead.
 *
 * <p>Keeping the manifest in sync: if you add a name+descriptor string to
 * either emitter, add the row here in the same commit.
 */
class EmittedSurfaceConformanceTest {

    private static void assertMarked(AnnotatedElement m, Class<?> owner, String what) {
        assertThat(m.isAnnotationPresent(EmittedSurface.class) || owner.isAnnotationPresent(EmittedSurface.class))
            .as("%s.%s is linked by name from emitted bytecode but carries no @EmittedSurface", owner.getSimpleName(),
                what)
            .isTrue();
    }

    private static void hookM(Class<?> owner, String name, Class<?>... params) {
        try {
            Method m = owner.getDeclaredMethod(name, params);
            m.setAccessible(true);
            assertMarked(m, owner, name);
        } catch (NoSuchMethodException e) {
            throw new AssertionError("emitted-code hook missing: " + owner.getName() + "." + name
                + " — an emitter's descriptor constant is now stale", e);
        }
    }

    private static void hookC(Class<?> owner, Class<?>... params) {
        try {
            Constructor<?> c = owner.getDeclaredConstructor(params);
            c.setAccessible(true);
            assertMarked(c, owner, "<init>");
        } catch (NoSuchMethodException e) {
            throw new AssertionError("emitted-code hook missing: " + owner.getName()
                + "<init> — an emitter's descriptor constant is now stale", e);
        }
    }

    private static void hookF(Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            assertMarked(f, owner, name);
        } catch (NoSuchFieldException e) {
            throw new AssertionError("emitted-code hook missing: " + owner.getName() + "." + name
                + " — an emitter's descriptor constant is now stale", e);
        }
    }

    @Test
    void tdfaRunnerHooks() {
        hookC(TdfaRunner.class, Tdfa.class);
        hookM(TdfaRunner.class, "matches", CharSequence.class);
        hookM(TdfaRunner.class, "find", CharSequence.class);
        hookM(TdfaRunner.class, "match", CharSequence.class, int.class, MatchScratch.class);
        hookM(TdfaRunner.class, "matchWhole", CharSequence.class, MatchScratch.class);
        hookM(TdfaRunner.class, "probeEndFlags", CharSequence.class, int.class, int.class, boolean.class, boolean.class,
            int.class, int.class, boolean.class, boolean.class, boolean.class, int.class, int.class);
        hookM(TdfaRunner.class, "streamingMatcher", ChunkSource.class);
        hookM(TdfaRunner.class, "startBits");
        hookM(TdfaRunner.class, "candScanMax");
        hookM(TdfaRunner.class, "restartExtract", String.class, int.class, int.class, int.class, MatchScratch.class);
        hookM(TdfaRunner.class, "originSimBudget");
        hookM(TdfaRunner.class, "originSimLeftmost", CharSequence.class, int.class, int.class, int.class,
            MatchScratch.class);
        hookM(TdfaRunner.class, "triggerScanTop", String.class, int.class, int.class, MatchScratch.class);
        hookM(TdfaRunner.class, "originSimRungTop", String.class, int.class, int.class, int.class, MatchScratch.class);
        hookM(TdfaRunner.class, "booleanMatchFrom", String.class, int.class, int.class);
        hookM(TdfaRunner.class, "prefixHitUsableUnit", String.class, int.class, int.class);
        hookM(TdfaRunner.class, "groupCount");
        hookM(TdfaRunner.class, "namedGroups");
        hookM(TdfaRunner.class, "programSize");
        hookM(TdfaRunner.class, "trace", TdfaRunner.Strategy.class);
        hookM(TdfaRunner.class, "takeRegs", int.class, MatchScratch.class);
        hookM(TdfaRunner.class, "takeTree", MatchScratch.class);
        hookM(TdfaRunner.class, "appendVal", int.class, int.class, TagTree.class);
        hookM(TdfaRunner.class, "fromOutOfBounds", int.class, int.class);
        hookF(TdfaRunner.class, "ADAPTIVE_PREFILTER_AFTER");
    }

    @Test
    void delegateBaseHooks() {
        // DelegateEngineBase: the generated classes' superclass. The emitted
        // <init>s link its constructor by descriptor (INVOKESPECIAL BASE
        // <init>(Tdfa)), and the surviving INLINED cold fallbacks read its
        // runner field by name (GETFIELD BASE) — the same linkage the
        // runner's own members get, so the same manifest rule applies.
        hookC(DelegateEngineBase.class, Tdfa.class);
        hookF(DelegateEngineBase.class, "runner");
    }

    @Test
    void carrierHooks() {
        hookC(MatchHolder.class, int.class, int.class, int[].class);
        hookC(MatchHolder.class, int.class, int.class, int[].class, TagTree.class);
        hookF(MatchHolder.class, "matchStart");
        hookF(MatchHolder.class, "matchEnd");
        hookF(MatchHolder.class, "regs");
        hookF(MatchHolder.class, "tree");
        hookC(MatchResult.class, int[].class, int.class, int.class, int.class, int.class);
        hookC(MatchResult.class, int[].class, int.class, int.class, int.class, int.class, TagTree.class);
        hookM(MatchResult.class, "reconstructFixed", int[].class, int.class, int[].class, int[].class);
        hookM(MatchResult.class, "start", int.class);
        hookM(MatchResult.class, "end", int.class);
        hookM(TagTree.class, "snapshot");
    }

    @Test
    void shellHooks() {
        // engine.Matcher's protected fields, linked from emitted shells (the 7
        // bookkeeping fields + the scratch carrier handed to carrier-aware
        // engine calls).
        for (String f : new String[]{"input", "inputLength", "match", "hasMatch", "lastMatchStart", "lastMatchEnd",
            "appendPos", "scratch"}) {
            hookF(Matcher.class, f);
        }
        // Carrier itself: its name is baked into the emitters' method
        // descriptors (match/matchWhole/takeRegs/extractOne/wholeOne).
        hookC(MatchScratch.class);
        // Machinery ctors/members linked by descriptor from ShellEmitter
        // (core.compile since the two-facade split).
        hookC(TDFAPattern.class, String.class, int.class, int.class, RegexEngine.class, WholeEngine.class,
            UnicodeDataProvider.class, Semantics.class);
        hookC(PatternMatcher.class, TDFAPattern.class, CharSequence.class);
        // The retarget bail: emitted fast paths read this flag after the
        // region check (usePattern's machinery re-route).
        hookF(PatternMatcher.class, "retargeted");
        hookM(TDFAPattern.class, "decodeUtf8", byte[].class);
        // The facades' mints (their own Shells emitters) link the machinery
        // getters by name for the copy-constructor, and the SerializationProxy
        // hooks capture through them too.
        hookM(TDFAPattern.class, "pattern");
        hookM(TDFAPattern.class, "flags");
        hookM(TDFAPattern.class, "programSize");
        hookM(TDFAPattern.class, "engine");
        hookM(TDFAPattern.class, "wholeEngine");
        hookM(TDFAPattern.class, "unicodeProvider");
        hookM(TDFAPattern.class, "semantics");
    }

    @Test
    void emittedInitCopiesTdfaTables() {
        // Generated engine <init>s copy the Tdfa's flat tables through these
        // accessors (one call per array per engine construction).
        hookM(Tdfa.class, "stateMeta");
        hookM(Tdfa.class, "stateBase");
        hookM(Tdfa.class, "ranges");
        hookM(Tdfa.class, "stateEntryMask");
        hookM(Tdfa.class, "stateAcceptMask");
        hookM(Tdfa.class, "wordRanges");
        hookM(Tdfa.class, "fixedBase");
        hookM(Tdfa.class, "fixedOffset");
        hookM(Tdfa.class, "stopOnAcceptMask");
    }
}
