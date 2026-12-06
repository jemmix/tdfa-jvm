package io.github.jemmix.tdfa.asm;

import io.github.jemmix.tdfa.core.dfa.Tdfa;
import io.github.jemmix.tdfa.core.dfa.TdfaRunner;
import io.github.jemmix.tdfa.core.dialect.Terminators;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.tnfa.Tnfa;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public final class TdfaAsmBackend {

    private static final AtomicLong COUNTER = new AtomicLong();
    private static final String ENGINE = "io/github/jemmix/tdfa/core/engine/RegexEngine";
    private static final String WHOLE = "io/github/jemmix/tdfa/core/engine/WholeEngine";
    private static final String STREAM_ENGINE = "io/github/jemmix/tdfa/core/dfa/StreamEngine";
    private static final String STREAM_MATCHER = "io/github/jemmix/tdfa/core/dfa/StreamMatcher";
    private static final String CHUNK_SOURCE = "io/github/jemmix/tdfa/core/engine/ChunkSource";
    private static final String HOLDER = "io/github/jemmix/tdfa/core/dfa/MatchHolder";
    private static final String RESULT = "io/github/jemmix/tdfa/core/engine/MatchResult";

    /** Soft budget for {@code runExtract} bytecode under INLINED mode. 65 KB
     *  is the JVM hard cap; the per-range cost estimate (~25 B/range) is a
     *  lower bound — Unicode-word-boundary patterns like {@code \b\w+\b} add
     *  ~15 B for codepoint-advance checks on surrogate-crossing ranges, and
     *  per-state mask/entry checks add fixed overhead. Budget of 30 KB
     *  leaves comfortable headroom for the under-estimate. */
    private static final int INLINE_BUDGET_BYTES = 30_000;

    private static final String SCRATCH = "io/github/jemmix/tdfa/core/engine/MatchScratch";
    private static final String TAGTREE = "io/github/jemmix/tdfa/core/engine/TagTree";
    private static final String TAGTREE_D = "L" + TAGTREE + ";";
    private static final String SCRATCH_D = "L" + SCRATCH + ";";
    private static final String STR = "java/lang/String";
    private static final String CS_D = "Ljava/lang/CharSequence;";
    private static final String ARRAYS = "java/util/Arrays";
    private static final String RUNNER = "io/github/jemmix/tdfa/core/dfa/TdfaRunner";
    /** Shared alphabet: the emitted ladder guards restarts with the same one
     *  definition the interpreter uses (pair-interior positions are not
     *  codepoint boundaries and cannot start a match). */
    private static final String ALPHABET = "io/github/jemmix/tdfa/core/ast/Alphabet";

    private static final String RUNNER_D = "L" + RUNNER + ";";
    private static final String TDFA = "io/github/jemmix/tdfa/core/dfa/Tdfa";
    private static final String TDFA_D = "L" + TDFA + ";";

    /** Child loader that can define any number of registered classes for one
     *  pattern. Stays reachable through the generated engine's own Class, so
     *  all of a pattern's generated classes unload together once the engine
     *  is garbage. */
    public static final class GenClassLoader extends ClassLoader {
        private final Map<String, byte[]> classes = new HashMap<>();

        GenClassLoader(ClassLoader parent) {
            super(parent);
        }

        /** Register another class to be defined by this loader (same pattern). */
        public void register(String name, byte[] bytes) {
            classes.put(name, bytes);
        }

        /**
         * Bytes stay registered after definition: removing them on first
         * lookup would turn a transient {@code LinkageError} during
         * {@code defineClass} into a permanent CNFE on retry (the bytes
         * would be gone), masking the original failure. Retention is
         * bounded by the loader's own lifetime (one pattern, unloaded
         * with its classes).
         */
        @Override
        protected Class<?> findClass(String n) throws ClassNotFoundException {
            byte[] b = classes.get(n);
            if (b != null) {
                return defineClass(n, b, 0, b.length);
            }
            return super.findClass(n);
        }
    }

    /**
     * Generate the engine: emit the per-pattern class and instantiate it.
     * (The overload this replaces took a lazy-memo budget constant for the
     * embedded runner — both lazy memos are deleted (#97/#98) and the
     * runner ignored the value; the emitted {@code new TdfaRunner(tdfa)}
     * call takes no budget.)
     */
    public static RegexEngine generate(Tdfa tdfa) {
        // Bytecode emission runs OUTSIDE any handler: an emitter bug is an
        // IllegalStateException/Error and propagates raw (it is a bug in
        // this code, not a shape to re-type). Only the load/instantiate
        // step — whose checked reflective failures are structurally
        // impossible when the emitter is correct (the class and its ctor
        // were emitted one screen up) — is wrapped, cause chained.
        long id = COUNTER.incrementAndGet();
        String cn = "io.github.jemmix.tdfa.gen.Gen" + id;
        String owner = cn.replace('.', '/');
        byte[] bc = generateBytes(tdfa, owner);
        if (Boolean.getBoolean("tdfa.asm.dump")) {
            dumpClass(owner, bc);
        }
        GenClassLoader cl = new GenClassLoader(TdfaAsmBackend.class.getClassLoader());
        cl.register(cn, bc);
        try {
            return Class.forName(cn, true, cl).asSubclass(RegexEngine.class).getDeclaredConstructor(Tdfa.class)
                .newInstance(tdfa);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                "ASM backend: generated engine class failed to load or instantiate" + " (bug in the emitter)", e);
        }
    }

    /** Dispatch mode picked at class-emit time, see {@link #pickMode}. */
    enum DispatchMode {
        INLINED, DELEGATE
    }

    private static byte[] generateBytes(Tdfa tdfa, String owner) {
        // One brain, one ladder: the search strategy (literal / candidate
        // scan / origin sim / trigger / walk ordering) lives in TdfaRunner;
        // generated code CALLS it (monomorphic hooks) and owns only the leaf
        // loops (inlined-dispatch walk with inlined ops, flat-table anchored
        // loop). Non-fastPath DFAs and literal needles delegate entirely —
        // the runner's ladder is already optimal there. The emitted ladder in
        // genMatch is a transcription of runStringExtractFast; the
        // strategy-conformance test asserts trace equality with the VM.
        DispatchMode mode = pickMode(tdfa);
        boolean delegate = mode == DispatchMode.DELEGATE || TdfaRunner.detectLiteralNeedle(tdfa) != null
        // \G artifacts: the inlined ladders' position-flag machinery
        // cannot express the previous-match base (an op constant) — the
        // embedded runner's region-generalized walk carries it. The
        // shells read usesPrevMatchEnd() and route their hot methods
        // to the machinery implementations, which arm the base.
            || (tdfa.posFlagDeps() & Tnfa.PREV_MATCH_END) != 0
            // \b{g}: the boundary scan reads the carrier's origin — same posture
            || (tdfa.posFlagDeps() & Tnfa.GRAPH_BOUNDARY) != 0;
        boolean fastPath = mode == DispatchMode.INLINED; // pickMode only INLINES fastPath-eligible DFAs
        // Partial-whole side table: the emitted wholeOne leaf is a
        // transcription of the PRUNED walk's dispatch — it cannot consult
        // the side table, so artifacts carrying one keep their find tier
        // INLINED but route matchWhole through the embedded runner (whose
        // wholeWalk dispatches on the whole relation). Non-side artifacts
        // are unchanged.
        boolean wholeDelegate = delegate || tdfa.wholeRanges() != null;
        FrameClassWriter cw = new FrameClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, owner, null, "java/lang/Object",
            new String[]{ENGINE, WHOLE, STREAM_ENGINE});
        if (delegate) {
            // Minimal class: just an init storing the runner, and forwarding stubs
            // for the RegexEngine interface. No static tables, no <clinit>.
            genDelegateInit(cw, owner);
            genMatches(cw, owner);
            genFind(cw, owner);
            genDelegateMatch(cw, owner);
            genMatchWhole(cw, owner);
            genRegionDelegates(cw, owner, tdfa);
            genStreaming(cw, owner);
            genMetadataMethods(cw, owner);
        } else {
            genClinit(cw, tdfa);
            genInit(cw, owner, tdfa);
            genMatches(cw, owner);
            genFind(cw, owner);
            genMatch(cw, tdfa, owner);
            if (wholeDelegate) {
                genMatchWhole(cw, owner);
            } else {
                genMatchWholeInlined(cw, owner);
                genWholeOne(cw, tdfa, owner);
            }
            genRegionDelegates(cw, owner, tdfa);
            genExtractOne(cw, tdfa, owner);
            genToResult(cw, tdfa, owner);
            if (tdfa.stateFinalOpsByMask() != null) {
                genPhiMasked(cw, tdfa);
            }
            if (tdfa.registerCount() > 0) {
                genPhi(cw, tdfa);
            }
            // positionFlagsC's only emitted caller is wholeOne's EOF
            // phiMasked path (stateFinalOpsByMask != null) — every INLINED
            // class without the mask table would carry a caller-less method.
            if (tdfa.stateFinalOpsByMask() != null) {
                genPositionFlagsC(cw, owner, tdfa.unicodeWordBoundary(), !tdfa.semantics().isPlainWordPair(),
                    pfAxes(tdfa), tdfa.posFlagDeps());
            }
            if (tdfa.unicodeWordBoundary()) {
                genIsUnicodeWordChar(cw, owner);
                genIsWordBefore(cw, owner);
                genIsWordAt(cw, owner);
            }
            genStreaming(cw, owner);
            genMetadataMethods(cw, owner);
            // Carrier-free INLINED classes (zero-register leaves): hot
            // paths never take carrier buffers, so tell
            // engine.Matcher not to allocate one at all. The cold fallbacks
            // (origin sim / trigger scan / restart / non-String delegate)
            // pass the possibly-null carrier into TdfaRunner, which
            // allocates on demand at those entries.
            if (tdfa.registerCount() == 0) {
                MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "wantsScratch", "()Z", null, null);
                mv.visitCode();
                mv.visitInsn(Opcodes.ICONST_0);
                mv.visitInsn(Opcodes.IRETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
            }
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** Best-effort debug dump of an emitted class; a failed dump must never
     *  fail compilation (tdfa.asm.dump is a diagnostic switch). */
    @SuppressWarnings("EmptyCatch")
    private static void dumpClass(String owner, byte[] bc) {
        String dp = System.getProperty("java.io.tmpdir") + "/" + owner.replace('/', '.') + ".class";
        try {
            Files.write(Paths.get(dp), bc);
        } catch (IOException ignored) {
        }
    }

    // ===== <clinit> =====

    private static void genClinit(ClassWriter cw, Tdfa tdfa) {
        // Field declarations only; all data flows from the Tdfa arg through <init>.
        // (Populating ACCEPT_MASK/IS_ACCEPT/STOP_MASK/FIXED_* via
        // per-element IASTORE in <clinit> would exceed the JVM 65 KB
        // method-size limit on DFAs with many states — e.g. dictionary alternation,
        // 21 K states × 64 STOP_MASK slots = 1.36 M entries.)
        for (String f : new String[]{"ACCEPT_MASK", "STOP_MASK", "IS_ACCEPT"}) {
            cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, f, "[I", null, null).visitEnd();
        }
        boolean hasFixed = tdfa.fixedBase() != null;
        if (hasFixed) {
            cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "FIXED_BASE", "[I", null, null)
                .visitEnd();
            cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "FIXED_OFFSET", "[I", null,
                null).visitEnd();
        }
        // Empty <clinit>. Required by the JVM if any static initializer is implied,
        // and harmless. The actual array population lives in <init> as reference
        // copies from the Tdfa constructor arg.
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        mv.visitCode();
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== <init> =====

    private static void genInit(ClassWriter cw, String owner, Tdfa tdfa) {
        // Instance field holding the TdfaRunner: the shared strategy brain
        // (ladder hooks are monomorphic final-class calls) and the full
        // delegate path for everything the generated class doesn't own.
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "runner", RUNNER_D, null, null).visitEnd();
        if (tdfa.unicodeWordBoundary()) {
            // ACC_FINAL: static finals assigned in <init> via PUTSTATIC are the
            // established emitted-class pattern here (ACCEPT_MASK et al., verified
            // across JDK 8-26 CI) — one instance per generated class in practice,
            // and the second-instance rebind hazard dies (runner-immutability W4).
            cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "WORD_RANGES", "[I", null, null)
                .visitEnd();
        }
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(" + TDFA_D + ")V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.NEW, RUNNER);
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, RUNNER, "<init>", "(" + TDFA_D + ")V", false);
        mv.visitFieldInsn(Opcodes.PUTFIELD, owner, "runner", RUNNER_D);
        if (tdfa.unicodeWordBoundary()) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFA, "wordRanges", "()[I", false);
            mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "WORD_RANGES", "[I");
        }
        // ACCEPT_MASK = tdfa.stateAcceptMask()
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFA, "stateAcceptMask", "()[I", false);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "ACCEPT_MASK", "[I");
        // STOP_MASK = tdfa.stopOnAcceptMask()
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFA, "stopOnAcceptMask", "()[I", false);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "STOP_MASK", "[I");
        // IS_ACCEPT = new int[n]; for each state s, IS_ACCEPT[s] = (stateMeta[s] & 1)
        // Computed in a fixed-size runtime loop — bytecode is ~30 bytes regardless
        // of state count (matters for dictionary-scale DFAs with 20 K+ states).
        int n = tdfa.stateCount();
        // Hoisted locals (15 = stateMeta, 16 = stateBase): the accessors are
        // defensive copies — calling one per loop iteration would clone the
        // whole array n times (O(n²) construction). Same rule as the emit
        // loops: never call a defensive-copy accessor inside a loop.
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFA, "stateMeta", "()[I", false);
        mv.visitVarInsn(Opcodes.ASTORE, 15);
        ic(mv, n);
        mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
        mv.visitVarInsn(Opcodes.ASTORE, 2); // local 2 = IS_ACCEPT temp
        // local 3 = loop counter
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 3);
        Label loop = new Label(), done = new Label();
        mv.visitLabel(loop);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        ic(mv, n);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, done);
        // IS_ACCEPT[s] = stateMeta[s] & 1
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitVarInsn(Opcodes.ALOAD, 15);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitInsn(Opcodes.IALOAD);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IAND);
        mv.visitInsn(Opcodes.IASTORE);
        mv.visitIincInsn(3, 1);
        mv.visitJumpInsn(Opcodes.GOTO, loop);
        mv.visitLabel(done);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "IS_ACCEPT", "[I");
        // FIXED_BASE / FIXED_OFFSET (if fixed-tag optimization applied)
        if (tdfa.fixedBase() != null) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFA, "fixedBase", "()[I", false);
            mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "FIXED_BASE", "[I");
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFA, "fixedOffset", "()[I", false);
            mv.visitFieldInsn(Opcodes.PUTSTATIC, owner, "FIXED_OFFSET", "[I");
        }
        // ASCII_TARGET: deliberately NOT emitted. The generated dispatch
        // reads targets from the flat ranges tables directly (emitDfaDispatch
        // and the runner's own tables); a states×128 flat copy was populated
        // here per construction and read by nothing — 512 B/state retained
        // per pattern class plus an O(states × ranges × 128) fill loop, pure
        // overhead on every INLINED class.
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== interface methods =====

    /**
     * Anchored matches: full delegate to the runner. The flat-table anchored
     * loop is identical work in both backends (measured equal), so emitting it
     * buys nothing — and the runner owns the ANCHORED_FAST/ANCHORED/GENERIC
     * strategy recording, keeping the traces trivially conformant.
     */
    private static void genMatches(ClassWriter cw, String owner) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "matches", "(" + CS_D + ")Z", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "matches", "(" + CS_D + ")Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void genFind(ClassWriter cw, String owner) {
        // Delegate to the runner's find(), which uses the multi-state parallel
        // simulation — O(n × |states|) instead of an O(n²) outer-loop restart.
        // The boolean result is identical; only the path
        // differs. The ASM inlined transitions don't help here because the O(n²)
        // restart dominates for non-matching haystacks.
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "find", "(" + CS_D + ")Z", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "find", "(" + CS_D + ")Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * The cold region/bounds family — full delegates to the embedded
     * runner (same posture as {@link #genMatches}: the runner owns the
     * strategy, the generated class adds nothing inlining these could
     * buy), plus the one compile-time fact the matcher's view routing
     * consults: whether the artifact uses any position predicate.
     */
    private static void genRegionDelegates(ClassWriter cw, String owner, Tdfa tdfa) {
        String regionDesc = "(" + CS_D + "IIZZ" + SCRATCH_D + ")L" + RESULT + ";";
        for (String name : new String[]{"matchRegionLookingAt", "matchRegionWhole"}) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, name, regionDesc, null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitVarInsn(Opcodes.ILOAD, 2);
            mv.visitVarInsn(Opcodes.ILOAD, 3);
            mv.visitVarInsn(Opcodes.ILOAD, 4);
            mv.visitVarInsn(Opcodes.ILOAD, 5);
            mv.visitVarInsn(Opcodes.ALOAD, 6);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, name, regionDesc, false);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        // matchRegion carries the decoupled scan start (three ints)
        String searchDesc = "(" + CS_D + "IIIZZ" + SCRATCH_D + ")L" + RESULT + ";";
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "matchRegion", searchDesc, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitVarInsn(Opcodes.ILOAD, 6);
        mv.visitVarInsn(Opcodes.ALOAD, 7);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "matchRegion", searchDesc, false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "probeEndFlags", "(" + CS_D + "IIZZIIZZZII)I", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitVarInsn(Opcodes.ILOAD, 6);
        mv.visitVarInsn(Opcodes.ILOAD, 7);
        mv.visitVarInsn(Opcodes.ILOAD, 8);
        mv.visitVarInsn(Opcodes.ILOAD, 9);
        mv.visitVarInsn(Opcodes.ILOAD, 10);
        mv.visitVarInsn(Opcodes.ILOAD, 11);
        mv.visitVarInsn(Opcodes.ILOAD, 12);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "probeEndFlags", "(" + CS_D + "IIZZIIZZZII)I", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "usesPositionPredicates", "()Z", null, null);
        mv.visitCode();
        mv.visitInsn(tdfa.posFlagDeps() == 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "usesPrevMatchEnd", "()Z", null, null);
        mv.visitCode();
        mv.visitInsn((tdfa.posFlagDeps() & Tnfa.PREV_MATCH_END) != 0 ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "usesGraphemeBounds", "()Z", null, null);
        mv.visitCode();
        mv.visitInsn((tdfa.posFlagDeps() & Tnfa.GRAPH_BOUNDARY) != 0 ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * The emitted strategy ladder — a bytecode transcription of
     * {@code TdfaRunner.runStringExtractFast}, emitted AS the interface's
     * carrier-aware {@code match(CS, int, MatchScratch)}: matcher-driven
     * calls pool their buffers in the caller's carrier (the shells dispatch
     * here with the final concrete receiver); carrier-less callers pass a
     * fresh one. Strategy pieces (literal needle, candidate bounds, origin
     * sim, trigger scan) are calls into the embedded runner (monomorphic:
     * TdfaRunner is final); the walk itself is the generated
     * {@code extractOne} leaf (inlined dispatch + inlined ops). Emits
     * {@code TdfaRunner.trace} calls at the same decision points the runner
     * records, so the strategy-conformance test can assert the two backends
     * pick identical sequences.
     *
     * <p>Only emitted for fastPath INLINED classes (pickMode guarantees
     * fastPath: no masks, disjoint ranges) — non-fastPath shapes never see
     * this method because they compile to DELEGATE classes.
     */
    private static void genMatch(ClassWriter cw, Tdfa tdfa, String owner) {
        MethodVisitor mv =
            cw.visitMethod(Opcodes.ACC_PUBLIC, "match", "(" + CS_D + "I" + SCRATCH_D + ")L" + RESULT + ";", null, null);
        mv.visitCode();
        // locals: 0=this, 1=input, 2=from, 3=sc, 4=s, 5=len, 6=holder,
        //         7=leftmost/idx, 8=p (also: prefix-loop candidate on
        //         fold-offset chains), 9=fails, 10=c, 11=bits,
        //         12=prefixHitFloor, 13=prefixWalks
        Label isStr = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, STR);
        mv.visitJumpInsn(Opcodes.IFNE, isStr);
        // non-String: full delegate (runner records GENERIC)
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitVarInsn(Opcodes.ALOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "match", "(" + CS_D + "I" + SCRATCH_D + ")L" + RESULT + ";",
            false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(isStr);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitTypeInsn(Opcodes.CHECKCAST, STR);
        mv.visitVarInsn(Opcodes.ASTORE, 4);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "length", "()I", false);
        mv.visitVarInsn(Opcodes.ISTORE, 5);

        // from bounds (RegexEngine.match contract): [0, len]. Without this
        // the inlined walk runs raw — a beyond-length from surfaces as a
        // corrupt Match[0]=from,from or a wrong null instead of the polite
        // IndexOutOfBoundsException. The throw itself is built by the
        // runner's hook so both tiers report the identical message.
        Label fromOk = new Label(), fromOob = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitJumpInsn(Opcodes.IFLT, fromOob);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitJumpInsn(Opcodes.IF_ICMPLE, fromOk);
        mv.visitLabel(fromOob);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "fromOutOfBounds", "(II)Ljava/lang/IndexOutOfBoundsException;",
            false);
        mv.visitInsn(Opcodes.ATHROW);
        mv.visitLabel(fromOk);

        // No literal-needle ladder here by construction: a DFA with a needle
        // always compiles as DELEGATE (generateBytes), so in the INLINED
        // classes that emit this method the runner's literal needle is
        // provably null; emitting that ladder step here would be unreachable
        // bytecode and a divergence hazard.

        // --- 1) one exact walk from `from` ---
        emitTrace(mv, "EXACT_FROM");
        emitExtractOne(mv, owner, 4, 2, 5, 6, 3);
        emitReturnToResult(mv, owner, 6);

        // Abs-begin-bound artifact (Tdfa.absBeginBound, decided at emit
        // time): every accepting path crosses an \A gate, so no start
        // past `from` can produce a match — the prefix/candidate/sim
        // rungs below and the delegated restart tail are provably
        // fruitless and are not emitted, mirroring the interpreter's
        // maxStart collapse (same trace sequence: EXACT_FROM then the
        // WALK_RESTART delegate, whose loop self-collapses in the
        // runner's one definition of it).
        boolean searchBound = tdfa.absBeginBound();

        // The runner's candidate-scan pivot, mirrored at emit time (the
        // emitted ladder must pick the same rungs the interpreter does):
        // codepoint-aligned starts either by the CODEPOINT_BOUNDARIES axis
        // or by the artifact's hasSupplementaryStarts — java's StartS rule.
        boolean scanSkipsPairs = tdfa.semantics().isCodepointBoundaries() || tdfa.hasSupplementaryStarts();

        // --- 1a) literal-chain candidate scan ---
        // Emitted only when the DFA carries a required literal chain with a
        // case-stable needle run (decided at emit time by the SAME detector
        // the VM runner's constructor uses, so needle + offset — and
        // therefore the trace sequence — are identical by construction).
        // Transcription of runStringExtractFast's 1a block: indexOf
        // enumerates needle hits, the candidate sits `offset` units before
        // each hit (offset 0 on case-stable chains; fold steps precede the
        // needle on fold-aware ones), the end guard runs at the hit and the
        // pair-interior start guard at the candidate (mirroring the
        // candidate scan's inline pre-test + Alphabet.pairInterior), the
        // adaptive boolean prefilter and walk budget bake in the same
        // TdfaRunner constants. Word-gated chains (\b) never reach this
        // emission: any gate disqualifies fastPath, so those DFAs compile
        // as DELEGATE classes and the VM loop's walk evaluates the gate.
        // Budget exhaustion falls through to the candidate scan below (a
        // complete search).
        TdfaRunner.PrefixChain chain = searchBound ? null : TdfaRunner.detectPrefixChain(tdfa);
        if (chain != null) {
            String prefix = chain.needle;
            int off = chain.offset;
            emitTrace(mv, "PREFIX");
            // hitFloor = from + 1 + offset (local 12): candidates are
            // hit - offset and must stay >= from + 1 (the exact walk above
            // owns the start at `from`), so the first eligible hit sits at
            // from + 1 + offset. The RESUME floor after a hit is idx + 1 —
            // the next candidate's hit may sit as early as idx + 1 when
            // needle hits are denser than the offset (needle "a" at offset
            // 1 on "a☺aa") — exactly like the VM scan. walks = 0 (local 13)
            mv.visitVarInsn(Opcodes.ILOAD, 2);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IADD);
            if (off > 0) {
                ic(mv, off);
                mv.visitInsn(Opcodes.IADD);
            }
            mv.visitVarInsn(Opcodes.ISTORE, 12);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ISTORE, 13);
            // candidate local: idx itself at offset 0 (v1 shape), else
            // idx - offset in local 8
            int cand = off == 0 ? 7 : 8;
            Label pfxLoop = new Label(), pfxGuarded = new Label(), pfxWalk = new Label(), pfxFall = new Label(),
                pfxNone = new Label();
            mv.visitLabel(pfxLoop);
            // idx = s.indexOf(needle, hitFloor) → local 7
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitLdcInsn(prefix);
            mv.visitVarInsn(Opcodes.ILOAD, 12);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "indexOf", "(Ljava/lang/String;I)I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            mv.visitJumpInsn(Opcodes.IFLT, pfxNone);
            // searchFrom = idx + 1
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IADD);
            mv.visitVarInsn(Opcodes.ISTORE, 12);
            // if (TdfaRunner.prefixHitUsableUnit[s, idx, needleLen]) — the
            // end guard, both lanes
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            ic(mv, prefix.length());
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "prefixHitUsableUnit", "(Ljava/lang/String;II)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, pfxLoop);
            if (off > 0) {
                // candidate = idx - offset → local 8
                mv.visitVarInsn(Opcodes.ILOAD, 7);
                ic(mv, off);
                mv.visitInsn(Opcodes.ISUB);
                mv.visitVarInsn(Opcodes.ISTORE, 8);
            }
            if (scanSkipsPairs) {
                // start guard at the candidate — never walk a pair interior
                // (runner-identical rule; the pre-test makes it one compare
                // unless the candidate is a low surrogate)
                mv.visitVarInsn(Opcodes.ALOAD, 4);
                mv.visitVarInsn(Opcodes.ILOAD, cand);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
                mv.visitIntInsn(Opcodes.SIPUSH, 0xDC00);
                mv.visitJumpInsn(Opcodes.IF_ICMPLT, pfxGuarded);
                mv.visitVarInsn(Opcodes.ALOAD, 4);
                mv.visitVarInsn(Opcodes.ILOAD, cand);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ALPHABET, "pairInterior", "(" + CS_D + "I)Z", false);
                mv.visitJumpInsn(Opcodes.IFNE, pfxLoop);
            }
            mv.visitLabel(pfxGuarded);
            // if (walks >= ADAPTIVE_PREFILTER_AFTER && !booleanMatchFrom(s, cand, len))
            //     { ++walks; if (walks > PREFIX_WALK_BUDGET) fall; continue; }
            mv.visitVarInsn(Opcodes.ILOAD, 13);
            ic(mv, TdfaRunner.ADAPTIVE_PREFILTER_AFTER);
            mv.visitJumpInsn(Opcodes.IF_ICMPLT, pfxWalk);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitVarInsn(Opcodes.ILOAD, cand);
            mv.visitVarInsn(Opcodes.ILOAD, 5);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "booleanMatchFrom", "(Ljava/lang/String;II)Z", false);
            mv.visitJumpInsn(Opcodes.IFNE, pfxWalk);
            mv.visitIincInsn(13, 1);
            mv.visitVarInsn(Opcodes.ILOAD, 13);
            ic(mv, TdfaRunner.PREFIX_WALK_BUDGET);
            mv.visitJumpInsn(Opcodes.IF_ICMPGT, pfxFall);
            mv.visitJumpInsn(Opcodes.GOTO, pfxLoop);
            // h = extractOne(s, cand, len, sc); if (h != null) return;
            mv.visitLabel(pfxWalk);
            emitExtractOne(mv, owner, 4, cand, 5, 6, 3);
            emitReturnToResult(mv, owner, 6);
            mv.visitIincInsn(13, 1);
            mv.visitVarInsn(Opcodes.ILOAD, 13);
            ic(mv, TdfaRunner.PREFIX_WALK_BUDGET);
            mv.visitJumpInsn(Opcodes.IF_ICMPGT, pfxFall);
            mv.visitJumpInsn(Opcodes.GOTO, pfxLoop);
            // budget exhausted (pfxFall): fall through to the candidate scan.
            // no hits (pfxNone): the exact walk above ruled out a start at
            // `from`, and every other start needs the needle — no match.
            mv.visitLabel(pfxNone);
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitLabel(pfxFall);
        }

        // --- 1b) short-input candidate scan ---
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "startBits", "()[J", false);
        mv.visitVarInsn(Opcodes.ASTORE, 11);
        Label skipCand = new Label();
        if (searchBound) {
            // bound artifact: startBits unconsulted, loop not emitted
            mv.visitJumpInsn(Opcodes.GOTO, skipCand);
        }
        mv.visitVarInsn(Opcodes.ALOAD, 11);
        mv.visitJumpInsn(Opcodes.IFNULL, skipCand);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "candScanMax", "()I", false);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, skipCand);
        emitTrace(mv, "CAND_SCAN");
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 9); // fails = 0
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ISTORE, 8); // p = from + 1
        Label candLoop = new Label(), candDone = new Label(), candNext = new Label(), candWalk = new Label();
        mv.visitLabel(candLoop);
        mv.visitVarInsn(Opcodes.ILOAD, 8);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, candDone);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 8);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, 10);
        // bit test: (bits[c >>> 6] >>> (c & 63) & 1L) != 0L
        mv.visitVarInsn(Opcodes.ALOAD, 11);
        mv.visitVarInsn(Opcodes.ILOAD, 10);
        mv.visitIntInsn(Opcodes.BIPUSH, 6);
        mv.visitInsn(Opcodes.ISHR);
        mv.visitInsn(Opcodes.LALOAD);
        mv.visitVarInsn(Opcodes.ILOAD, 10);
        mv.visitIntInsn(Opcodes.BIPUSH, 63);
        mv.visitInsn(Opcodes.IAND);
        mv.visitInsn(Opcodes.LSHR);
        mv.visitInsn(Opcodes.LCONST_1);
        mv.visitInsn(Opcodes.LAND);
        mv.visitInsn(Opcodes.LCONST_0);
        mv.visitInsn(Opcodes.LCMP);
        mv.visitJumpInsn(Opcodes.IFEQ, candNext);
        // never start a match mid-pair (runner-identical guard; the pre-test
        // makes it one compare on the ASCII fast path). The scan pivot: unit
        // semantics (axis unset AND the pattern never flipped java's
        // hasSupplementary) let candidates start inside surrogate pairs, so
        // the whole guard disappears from the emitted loop there — the
        // interpreter's candScan* skip it identically.
        if (scanSkipsPairs) {
            mv.visitVarInsn(Opcodes.ILOAD, 10);
            mv.visitIntInsn(Opcodes.SIPUSH, 0xDC00);
            mv.visitJumpInsn(Opcodes.IF_ICMPLT, candWalk);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitVarInsn(Opcodes.ILOAD, 8);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, ALPHABET, "pairInterior", "(" + CS_D + "I)Z", false);
            mv.visitJumpInsn(Opcodes.IFNE, candNext);
        }
        // adaptive boolean pre-filter: same threshold as the runner's loop
        mv.visitVarInsn(Opcodes.ILOAD, 9);
        ic(mv, TdfaRunner.ADAPTIVE_PREFILTER_AFTER);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, candWalk);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 8);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "booleanMatchFrom", "(Ljava/lang/String;II)Z", false);
        mv.visitJumpInsn(Opcodes.IFNE, candWalk);
        mv.visitJumpInsn(Opcodes.GOTO, candNext);
        mv.visitLabel(candWalk);
        emitExtractOne(mv, owner, 4, 8, 5, 6, 3);
        emitReturnToResult(mv, owner, 6);
        mv.visitIincInsn(9, 1); // fails++
        mv.visitLabel(candNext);
        mv.visitIincInsn(8, 1);
        mv.visitJumpInsn(Opcodes.GOTO, candLoop);
        mv.visitLabel(candDone);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(skipCand);

        // --- 2) budgeted origin sim, trigger fallback ---
        // The scan pivot: the sim/trigger rungs step codepoints, so they
        // serve codepoint-aligned candidate starts (the axis OR the
        // artifact's hasSupplementaryStarts — java's StartS rule); under
        // unit semantics the unit raw-scan trigger (interior-unit seeds,
        // delegated to the runner's one definition) bounds the restart
        // floor the same way.
        Label noMatch1 = new Label();
        if (searchBound) {
            // bound artifact: leftmost = from (no sim/trigger rung; the
            // restart tail below self-collapses in the runner)
            mv.visitVarInsn(Opcodes.ILOAD, 2);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
        } else if (scanSkipsPairs) {
            emitTrace(mv, "ORIGIN_SIM");
            // The rung's sim/trigger core in ONE runner hook: budgeted sim,
            // and on exhaustion the raw-scan trigger CONTINUING from the
            // sim's parked live set + position + kill window (one pass over
            // the budget window, not two — the sim→trigger handoff; the
            // hook traces RAW_SCAN itself exactly on that bail, where the
            // old triggerScanTop call traced it), then the windowed re-sim.
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitVarInsn(Opcodes.ILOAD, 2);
            mv.visitVarInsn(Opcodes.ILOAD, 5);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "originSimBudget", "()I", false);
            mv.visitVarInsn(Opcodes.ALOAD, 3);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "originSimRungTop",
                "(Ljava/lang/String;III" + SCRATCH_D + ")I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            mv.visitJumpInsn(Opcodes.IFLT, noMatch1);
            // exact walk from leftmost
            emitExtractOne(mv, owner, 4, 7, 5, 6, 3);
            emitReturnToResult(mv, owner, 6);
        } else {
            // unit semantics: the raw unit trigger (interior-unit seeds —
            // delegated to the runner's one definition, which traces
            // RAW_SCAN itself, like the codepoint lane's triggerScanTop).
            // -1 = no match anywhere; W bounds the restart floor to
            // max(from + 1, W), mirroring the interpreter's
            // runStringExtractFast routing.
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
            mv.visitVarInsn(Opcodes.ALOAD, 4);
            mv.visitVarInsn(Opcodes.ILOAD, 2);
            mv.visitVarInsn(Opcodes.ILOAD, 5);
            mv.visitVarInsn(Opcodes.ALOAD, 3);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "unitTriggerTop",
                "(Ljava/lang/String;II" + SCRATCH_D + ")I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            mv.visitJumpInsn(Opcodes.IFLT, noMatch1);
            // leftmost = max(from, W - 1) — the restart delegate starts at
            // leftmost + 1, i.e. max(from + 1, W)
            mv.visitVarInsn(Opcodes.ILOAD, 2);
            mv.visitVarInsn(Opcodes.ILOAD, 7);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.ISUB);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", "max", "(II)I", false);
            mv.visitVarInsn(Opcodes.ISTORE, 7);
        }
        // --- 3) defensive restart: delegated to the runner (one definition;
        //     cold path — the sim/walk agreement fallback) ---
        emitTrace(mv, "WALK_RESTART");
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 4);
        mv.visitVarInsn(Opcodes.ILOAD, 7);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitVarInsn(Opcodes.ALOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "restartExtract",
            "(Ljava/lang/String;III" + SCRATCH_D + ")L" + HOLDER + ";", false);
        mv.visitVarInsn(Opcodes.ASTORE, 6);
        mv.visitVarInsn(Opcodes.ALOAD, 6);
        mv.visitJumpInsn(Opcodes.IFNULL, noMatch1);
        emitReturnToResult(mv, owner, 6);
        mv.visitLabel(noMatch1);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** extractOne(s, fromLocal, toLocal, sc) → holderLocal. */
    private static void emitExtractOne(MethodVisitor mv, String owner, int sL, int fromL, int toL, int holderL,
        int scL) {
        mv.visitVarInsn(Opcodes.ALOAD, sL);
        mv.visitVarInsn(Opcodes.ILOAD, fromL);
        mv.visitVarInsn(Opcodes.ILOAD, toL);
        mv.visitVarInsn(Opcodes.ALOAD, scL);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "extractOne",
            "(Ljava/lang/String;II" + SCRATCH_D + ")L" + HOLDER + ";", false);
        mv.visitVarInsn(Opcodes.ASTORE, holderL);
    }

    /** if (holderL != null) return toResult(holderL); */
    private static void emitReturnToResult(MethodVisitor mv, String owner, int holderL) {
        Label cont = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, holderL);
        mv.visitJumpInsn(Opcodes.IFNULL, cont);
        mv.visitVarInsn(Opcodes.ALOAD, holderL);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "toResult", "(L" + HOLDER + ";)L" + RESULT + ";", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(cont);
    }

    /** TdfaRunner.trace(TdfaRunner.Strategy.X) — strategy-conformance point. */
    private static void emitTrace(MethodVisitor mv, String strategy) {
        mv.visitFieldInsn(Opcodes.GETSTATIC, RUNNER + "$Strategy", strategy, "L" + RUNNER + "$Strategy;");
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "trace", "(L" + RUNNER + "$Strategy;)V", false);
    }

    // ===== extractOne — single-start DFA walk with register tracking =====

    /**
     * The generated walk leaf: one exact walk from {@code from} over the
     * String (no char[] copy, no restart loop — the emitted ladder in
     * genMatch positions every call). Inlined per-state dispatch + inlined
     * register ops; reads via String.charAt. The caller's MatchScratch
     * carrier supplies the pooled register file ({@code takeRegs(n, sc)}).
     */
    private static void genExtractOne(ClassWriter cw, Tdfa tdfa, String owner) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "extractOne",
            "(Ljava/lang/String;II" + SCRATCH_D + ")L" + HOLDER + ";", null, null);
        mv.visitCode();
        emitRunCore(mv, tdfa, owner);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** Shared result epilogue: holder → MatchResult (fixed-tag rewrite + ctor). */
    private static void genToResult(ClassWriter cw, Tdfa tdfa, String owner) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "toResult",
            "(L" + HOLDER + ";)L" + RESULT + ";", null, null);
        mv.visitCode();
        // local 0 = h
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        Label ret = new Label();
        mv.visitJumpInsn(Opcodes.IFNULL, ret);
        if (tdfa.fixedBase() != null) {
            // BT22 §6.4 fixed-tag reconstruction: rewrite fixed-tag slots in the
            // holder's regs from their base tag values, before constructing MatchResult.
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, HOLDER, "regs", "[I");
            ic(mv, tdfa.finalRegBase());
            mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "FIXED_BASE", "[I");
            mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "FIXED_OFFSET", "[I");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, RESULT, "reconstructFixed", "([II[I[I)V", false);
        }
        mv.visitTypeInsn(Opcodes.NEW, RESULT);
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, HOLDER, "regs", "[I");
        ic(mv, tdfa.finalRegBase());
        ic(mv, tdfa.groupCount());
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, HOLDER, "matchStart", "I");
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, HOLDER, "matchEnd", "I");
        if (tdfa.multiValued()) {
            // multi-valued: MatchResult(regs, base, gc, s, e, h.tree)
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, HOLDER, "tree", TAGTREE_D);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, RESULT, "<init>", "([IIIII" + TAGTREE_D + ")V", false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, RESULT, "<init>", "([IIIII)V", false);
        }
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(ret);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== positionFlagsC — position flags over String (helper) =====

    /**
     * Emits {@code positionFlagsC(pos, len, input)}, SPECIALIZED by the
     * artifact's {@link Tdfa#posFlagDeps()} — the derived source of truth
     * for which flag bits any consumed mask or M-indexed table actually
     * distinguishes: a bit outside deps never changes an emitted consumer's
     * verdict (mask subset tests don't read it; table cells don't differ
     * across it), so its computation is dead weight and is simply not
     * emitted. The campaign 2026-10-16 finding-3 cost lived exactly here —
     * the unconditional word pair (and line predicates) ran per mask check
     * on artifacts whose masks only ever read {@code \A}.
     */
    private static void genPositionFlagsC(ClassWriter cw, String owner, boolean unicodeWord, boolean markBase,
        PfAxes ax, int deps) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "positionFlagsC",
            "(IILjava/lang/String;)I", null, null);
        mv.visitCode();
        // locals: 0=pos, 1=len, 2=input, 3=flags, 4=t1, 5=t2
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 3);

        // BEGIN_TEXT: pos == 0 (unless java's (?m)^ end-of-input exclusion
        // applies — see emitBeginTextLineBit) || lineBegin(pos)
        if ((deps & Tnfa.BEGIN_TEXT) != 0) {
            emitBeginTextLineBit(mv, 2, 0, 1, 3, 4, ax);
        }

        // END_TEXT: pos == len
        if ((deps & Tnfa.END_TEXT) != 0) {
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            mv.visitVarInsn(Opcodes.ILOAD, 1);
            Label l2 = new Label();
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, l2);
            mv.visitInsn(Opcodes.ICONST_2);
            mv.visitVarInsn(Opcodes.ILOAD, 3);
            mv.visitInsn(Opcodes.IOR);
            mv.visitVarInsn(Opcodes.ISTORE, 3);
            mv.visitLabel(l2);

            // || lineEnd(pos): before-terminator, axis-selected
            emitEndTextLineBit(mv, 2, 0, 1, 3, 5, ax);
        }

        // ABS_BEGIN (\A): pos == 0, always (never affected by (?m))
        if ((deps & Tnfa.ABS_BEGIN) != 0) {
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            Label lab = new Label();
            mv.visitJumpInsn(Opcodes.IFNE, lab);
            mv.visitIntInsn(Opcodes.BIPUSH, 16);
            mv.visitVarInsn(Opcodes.ILOAD, 3);
            mv.visitInsn(Opcodes.IOR);
            mv.visitVarInsn(Opcodes.ISTORE, 3);
            mv.visitLabel(lab);
        }

        // ABS_END (\z): pos == len, always
        if ((deps & Tnfa.ABS_END) != 0) {
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            mv.visitVarInsn(Opcodes.ILOAD, 1);
            Label lae = new Label();
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, lae);
            mv.visitIntInsn(Opcodes.BIPUSH, 32);
            mv.visitVarInsn(Opcodes.ILOAD, 3);
            mv.visitInsn(Opcodes.IOR);
            mv.visitVarInsn(Opcodes.ISTORE, 3);
            mv.visitLabel(lae);
        }

        // FINAL_END (plain $, END_OF_TEXT_ONLY unset): end, or immediately
        // before the final terminator run (already deps-gated via PfAxes)
        emitFinalEndBit(mv, 2, 0, 1, 3, 4, ax);

        // prevWord = pos > 0 && isWordBefore(pos, len, input)   [unicode: decodes surrogate pairs]
        // Under unicodeWord, isWordBefore decodes a supplementary codepoint ending at pos-1
        // with its high surrogate, so \b adjacent to supplementary word chars is computed on
        // the full codepoint. ASCII mode keeps the inline char check (surrogate halves are
        // simply non-word there).
        if ((deps & (Tnfa.WORD_BOUNDARY | Tnfa.NO_WORD_BOUNDARY)) != 0) {
            Label pf = new Label(), pd = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            mv.visitJumpInsn(Opcodes.IFLE, pf);
            if (unicodeWord) {
                mv.visitVarInsn(Opcodes.ILOAD, 0);
                mv.visitVarInsn(Opcodes.ILOAD, 1);
                mv.visitVarInsn(Opcodes.ALOAD, 2);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isWordBefore", "(IILjava/lang/String;)Z", false);
            } else {
                // ASCII word check with java's mark fallback: not-word chars
                // jump to the mark test (a non-spacing mark with a base
                // character is word — the JDK's Bound rule).
                Label mk = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, 2);
                mv.visitVarInsn(Opcodes.ILOAD, 0);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitInsn(Opcodes.ISUB);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
                mv.visitVarInsn(Opcodes.ISTORE, 4);
                if (markBase) {
                    emitIsWordBranch(mv, 4, mk, false, owner);
                    mv.visitInsn(Opcodes.ICONST_1);
                    mv.visitJumpInsn(Opcodes.GOTO, pd); // the word path skips the mark block
                    emitMarkFallback(mv, 4, mk, pd, pf, 2, 0, true, owner);
                } else {
                    emitIsWordBranch(mv, 4, pf, false, owner);
                    mv.visitInsn(Opcodes.ICONST_1);
                }
            }
            mv.visitJumpInsn(Opcodes.GOTO, pd);
            mv.visitLabel(pf);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitLabel(pd);
            mv.visitVarInsn(Opcodes.ISTORE, 4);

            // currWord = pos < len && isWordAt(pos, len, input)
            Label cf = new Label(), cd = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            mv.visitVarInsn(Opcodes.ILOAD, 1);
            mv.visitJumpInsn(Opcodes.IF_ICMPGE, cf);
            if (unicodeWord) {
                mv.visitVarInsn(Opcodes.ILOAD, 0);
                mv.visitVarInsn(Opcodes.ILOAD, 1);
                mv.visitVarInsn(Opcodes.ALOAD, 2);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isWordAt", "(IILjava/lang/String;)Z", false);
            } else {
                Label mk = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, 2);
                mv.visitVarInsn(Opcodes.ILOAD, 0);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
                mv.visitVarInsn(Opcodes.ISTORE, 5);
                if (markBase) {
                    emitIsWordBranch(mv, 5, mk, false, owner);
                    mv.visitInsn(Opcodes.ICONST_1);
                    mv.visitJumpInsn(Opcodes.GOTO, cd); // the word path skips the mark block
                    emitMarkFallback(mv, 5, mk, cd, cf, 2, 0, false, owner);
                } else {
                    emitIsWordBranch(mv, 5, cf, false, owner);
                    mv.visitInsn(Opcodes.ICONST_1);
                }
            }
            mv.visitJumpInsn(Opcodes.GOTO, cd);
            mv.visitLabel(cf);
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitLabel(cd);

            mv.visitVarInsn(Opcodes.ILOAD, 4);
            Label nb = new Label(), done = new Label();
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, nb);
            mv.visitInsn(Opcodes.ICONST_4);
            mv.visitVarInsn(Opcodes.ILOAD, 3);
            mv.visitInsn(Opcodes.IOR);
            mv.visitVarInsn(Opcodes.ISTORE, 3);
            mv.visitJumpInsn(Opcodes.GOTO, done);
            mv.visitLabel(nb);
            mv.visitIntInsn(Opcodes.BIPUSH, 8);
            mv.visitVarInsn(Opcodes.ILOAD, 3);
            mv.visitInsn(Opcodes.IOR);
            mv.visitVarInsn(Opcodes.ISTORE, 3);
            mv.visitLabel(done);
        }

        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== shared core: DFA walk + search loop =====

    private static void emitRunCore(MethodVisitor mv, Tdfa tdfa, String owner) {
        final boolean perl = !tdfa.longestMatch();
        final int[] op = tdfa.ops();

        // Compile-time check: is positionFlags ever needed?
        // PF is needed if any accepting state has ACCEPT_MASK != 0,
        // Derived, not inferred: Tdfa.posFlagDeps() is the single source of
        // truth for which posFlag bits any mask or M-indexed table actually
        // distinguishes (a separate, broader model here would diverge from
        // the core model).
        boolean pfNeeded = tdfa.posFlagDeps() != 0;
        final int[] byMask = tdfa.stateFinalOpsByMask();

        // Locals: 0=input(String), 1=from, 2=len, 3=sc(MatchScratch); 4..9 search/accept state
        final int IN = 0, FROM = 1, LEN = 2;
        final int MS = 4, ST = 5, STATE = 6, POS = 7, HA = 8, LAP = 9;
        final int REGS = 10, LAS = 11, PF = 12, C_LV = 13;
        final int T1 = 14, T2 = 15, PF2 = 16, T3 = 17, R = 18;
        // Multi-valued walks: the TagTree local (APPEND ops allocate in it).
        final boolean multi = tdfa.multiValued();
        final int TREE = multi ? 19 : -1;

        // Single start: the emitted ladder in genMatch positions every call;
        // the walk itself never restarts (MS = ST = from).
        mv.visitVarInsn(Opcodes.ILOAD, FROM);
        mv.visitVarInsn(Opcodes.ISTORE, MS);

        // start = from
        mv.visitVarInsn(Opcodes.ILOAD, FROM);
        mv.visitVarInsn(Opcodes.ISTORE, ST);

        // Pre-initialize locals to satisfy verifier at search-loop merge point
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, STATE);
        mv.visitVarInsn(Opcodes.ILOAD, FROM);
        mv.visitVarInsn(Opcodes.ISTORE, POS);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, HA);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitVarInsn(Opcodes.ISTORE, LAP);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, REGS);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitVarInsn(Opcodes.ISTORE, LAS);

        // ===== SEARCH LOOP (single pass: MS == from) =====
        Label searchLoop = new Label(), searchEnd = new Label(), searchNext = new Label();
        mv.visitLabel(searchLoop);
        mv.visitVarInsn(Opcodes.ILOAD, ST);
        mv.visitVarInsn(Opcodes.ILOAD, MS);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, searchEnd);

        // Per-start: fetch regs from the caller's carrier pool
        // (TdfaRunner.takeRegs — the same MatchScratch.regs the interpreter
        // uses; one carrier per matcher across all engines). Ranged
        // fill(-1): the pooled array may be longer than n (grown by a
        // capture-heavier pattern on this carrier); success paths clone
        // before returning, so the pool never escapes.
        {
            if (tdfa.registerCount() == 0) {
                mv.visitInsn(Opcodes.ACONST_NULL);
                mv.visitVarInsn(Opcodes.ASTORE, REGS);
            } else {
                // REGS = TdfaRunner.takeRegs(n, sc); Arrays.fill(REGS, 0, n, -1);
                ic(mv, tdfa.registerCount());
                mv.visitVarInsn(Opcodes.ALOAD, 3); // sc (4th param)
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "takeRegs", "(I" + SCRATCH_D + ")[I", false);
                mv.visitVarInsn(Opcodes.ASTORE, REGS);
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                mv.visitInsn(Opcodes.ICONST_0);
                ic(mv, tdfa.registerCount());
                mv.visitInsn(Opcodes.ICONST_M1);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, ARRAYS, "fill", "([IIII)V", false);
            }
            if (multi) {
                // TREE = TdfaRunner.takeTree(sc) — reset per walk, exactly
                // where the interpreter's walks take it.
                mv.visitVarInsn(Opcodes.ALOAD, 3);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "takeTree", "(" + SCRATCH_D + ")" + TAGTREE_D, false);
                mv.visitVarInsn(Opcodes.ASTORE, TREE);
            }
        }

        // state=0, pos=start, haveAccept=false, lastAcceptPos=-1
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, STATE);
        mv.visitVarInsn(Opcodes.ILOAD, ST);
        mv.visitVarInsn(Opcodes.ISTORE, POS);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, HA);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitVarInsn(Opcodes.ISTORE, LAP);

        // ===== DFA LOOP =====
        Label dfaLoop = new Label(), dfaEnd = new Label();
        mv.visitLabel(dfaLoop);

        // pf = positionFlags(pos, len, input) — skip when never needed
        if (pfNeeded) {
            emitPFInline(mv, owner, IN, POS, LEN, PF, T1, T2, tdfa.unicodeWordBoundary(),
                !tdfa.semantics().isPlainWordPair(), pfAxes(tdfa));
        } else {
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitVarInsn(Opcodes.ISTORE, PF);
        }

        // Accept check (inline)
        Label skipAccept = new Label();
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "IS_ACCEPT", "[I");
        mv.visitVarInsn(Opcodes.ILOAD, STATE);
        mv.visitInsn(Opcodes.IALOAD);
        mv.visitJumpInsn(Opcodes.IFEQ, skipAccept);
        if (byMask != null) {
            // Position-aware table is authoritative (gate AND φ selection):
            // phiMasked applies the per-(state, posFlags) winner's ops and
            // reports whether any accept config is alive at all.
            mv.visitVarInsn(Opcodes.ILOAD, STATE);
            mv.visitVarInsn(Opcodes.ALOAD, REGS);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitVarInsn(Opcodes.ILOAD, PF);
            if (multi) {
                mv.visitVarInsn(Opcodes.ALOAD, TREE);
            }
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "phiMasked",
                multi ? "(I[III" + TAGTREE_D + ")Z" : "(I[III)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, skipAccept);
        } else {
            mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "ACCEPT_MASK", "[I");
            mv.visitVarInsn(Opcodes.ILOAD, STATE);
            mv.visitInsn(Opcodes.IALOAD);
            mv.visitVarInsn(Opcodes.ISTORE, T1);
            mv.visitVarInsn(Opcodes.ILOAD, T1);
            Label doAccept = new Label();
            mv.visitJumpInsn(Opcodes.IFEQ, doAccept);
            mv.visitVarInsn(Opcodes.ILOAD, PF);
            mv.visitVarInsn(Opcodes.ILOAD, T1);
            mv.visitInsn(Opcodes.IAND);
            mv.visitVarInsn(Opcodes.ILOAD, T1);
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, skipAccept);
            mv.visitLabel(doAccept);
        }
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitVarInsn(Opcodes.ISTORE, HA);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ISTORE, LAP);
        mv.visitVarInsn(Opcodes.ILOAD, STATE);
        mv.visitVarInsn(Opcodes.ISTORE, LAS);
        // Eager φ at accept-record time (BT22 declaration semantics): the
        // final ops read accept-time working-register values into the final
        // block. Later accepts overwrite earlier ones; the end-of-walk clone
        // carries the last accept's finals. Parity with TdfaRunner. (Table
        // mode: phiMasked above already applied the per-mask winner's ops.)
        if (byMask == null && tdfa.registerCount() > 0) {
            mv.visitVarInsn(Opcodes.ILOAD, STATE);
            mv.visitVarInsn(Opcodes.ALOAD, REGS);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            if (multi) {
                mv.visitVarInsn(Opcodes.ALOAD, TREE);
            }
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "phi", multi ? "(I[II" + TAGTREE_D + ")V" : "(I[II)V",
                false);
        }
        if (perl) {
            mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "STOP_MASK", "[I");
            mv.visitVarInsn(Opcodes.ILOAD, STATE);
            ic(mv, tdfa.posFlagCells());
            mv.visitInsn(Opcodes.IMUL);
            mv.visitVarInsn(Opcodes.ILOAD, PF);
            mv.visitInsn(Opcodes.IADD);
            mv.visitInsn(Opcodes.IALOAD);
            ic(mv, Tdfa.NEVER_STOP);
            Label noStop = new Label();
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, noStop);
            mv.visitJumpInsn(Opcodes.GOTO, dfaEnd);
            mv.visitLabel(noStop);
        }
        mv.visitLabel(skipAccept);

        // if (pos >= len) break
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, dfaEnd);

        // c = input.charAt(pos), then decode codepoint from surrogate pair
        mv.visitVarInsn(Opcodes.ALOAD, IN);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, C_LV);
        emitCodePointDecode(mv, IN, C_LV, POS, LEN, T1);

        // ===== DFA DISPATCH (TABLESWITCH) =====
        emitDfaDispatch(mv, tdfa, owner, IN, STATE, POS, LEN, PF, C_LV, REGS, TREE, dfaLoop, dfaEnd, op);

        mv.visitLabel(dfaEnd);

        // ===== POST-DFA: check accept =====
        {
            // if (haveAccept) { ... return MatchHolder }
            Label noResult = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, HA);
            mv.visitJumpInsn(Opcodes.IFEQ, noResult);

            // r = regs == null ? new int[0] : regs.clone()
            if (tdfa.registerCount() == 0) {
                mv.visitInsn(Opcodes.ICONST_0);
                mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
            } else {
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "[I", "clone", "()Ljava/lang/Object;", false);
                mv.visitTypeInsn(Opcodes.CHECKCAST, "[I");
            }
            mv.visitVarInsn(Opcodes.ASTORE, R);

            // Final ops are applied eagerly at accept-record time into REGS;
            // the clone above carries them. (A lazy ψ/φ replay here would read
            // end-of-walk register values — any transition taken between the
            // accept and the break clobbers them, inverting group spans.)

            // return new MatchHolder(start, lastAcceptPos, r[, tree.snapshot()])
            mv.visitTypeInsn(Opcodes.NEW, HOLDER);
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ILOAD, ST);
            mv.visitVarInsn(Opcodes.ILOAD, LAP);
            mv.visitVarInsn(Opcodes.ALOAD, R);
            if (multi) {
                mv.visitVarInsn(Opcodes.ALOAD, TREE);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TAGTREE, "snapshot", "()" + TAGTREE_D, false);
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, HOLDER, "<init>", "(II[I" + TAGTREE_D + ")V", false);
            } else {
                mv.visitMethodInsn(Opcodes.INVOKESPECIAL, HOLDER, "<init>", "(II[I)V", false);
            }
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitLabel(noResult);
        }

        // searchNext: start++; goto searchLoop
        mv.visitLabel(searchNext);
        mv.visitIincInsn(ST, 1);
        mv.visitJumpInsn(Opcodes.GOTO, searchLoop);

        // searchEnd: no match at any start (single-start leaf: the one start)
        mv.visitLabel(searchEnd);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
    }

    // ===== DFA TABLESWITCH + range checks =====

    private static void emitDfaDispatch(MethodVisitor mv, Tdfa tdfa, String owner, int IN, int STATE, int POS, int LEN,
        int PF, int C_LV, int REGS, int TREE, Label dfaLoop, Label dfaEnd, int[] op) {
        int nStates = tdfa.stateCount();
        // Hoisted locals: accessors are defensive copies (Tdfa policy) —
        // never call one inside the per-state/per-range emit loops below.
        int[] sm = tdfa.stateMeta(), sb = tdfa.stateBase(), rg = tdfa.ranges();

        Label[] sl = new Label[nStates];
        Label def = new Label();
        for (int s = 0; s < nStates; s++) {
            sl[s] = new Label();
        }
        mv.visitVarInsn(Opcodes.ILOAD, STATE);
        mv.visitTableSwitchInsn(0, nStates - 1, def, sl);

        for (int s = 0; s < nStates; s++) {
            mv.visitLabel(sl[s]);
            int meta = sm[s];
            int base = sb[s], cnt = (meta >>> 1) & 0xFFFF;

            // All entries INCLUDING dead markers (target < 0), most-specific
            // first: popcount(requiredMask) desc, original index asc. The
            // sequential chain is first-satisfied-wins, so a specific entry
            // (e.g. a dead marker under a word-boundary mask) must precede
            // the broad mask-0 ranges it shadows — lo order alone would let a
            // lazy body's '.' entry fire where the owning context is dead
            // (parity with TdfaRunner's scan rule).
            List<int[]> live = new ArrayList<>();
            for (int i = 0; i < cnt; i++) {
                int o = (base + i) * 5;
                live.add(new int[]{rg[o], rg[o + 1], rg[o + 2], rg[o + 3], rg[o + 4], Integer.bitCount(rg[o + 4])});
            }
            live.sort((x, y) -> {
                return Integer.compare(y[5], x[5]); // specificity desc; equal keeps list order (stable)
            });
            Label stateDead = new Label();
            int nLive = live.size();
            for (int ri = 0; ri < nLive; ri++) {
                int[] range = live.get(ri);
                int lo = range[0], hi = range[1], target = range[2], opsOff = range[3], reqMask = range[4];
                boolean isLast = ri == nLive - 1;
                Label nextRange = isLast ? stateDead : new Label();

                // c >= lo && c <= hi
                mv.visitVarInsn(Opcodes.ILOAD, C_LV);
                ic(mv, lo);
                mv.visitJumpInsn(Opcodes.IF_ICMPLT, nextRange);
                mv.visitVarInsn(Opcodes.ILOAD, C_LV);
                ic(mv, hi);
                mv.visitJumpInsn(Opcodes.IF_ICMPGT, nextRange);

                // mask check
                if (reqMask != 0) {
                    mv.visitVarInsn(Opcodes.ILOAD, PF);
                    ic(mv, reqMask);
                    mv.visitInsn(Opcodes.IAND);
                    ic(mv, reqMask);
                    mv.visitJumpInsn(Opcodes.IF_ICMPNE, nextRange);
                }

                // Dead marker of the OWNING context (most-specific satisfied
                // entry): no continuation under this posFlags — end the walk,
                // keeping the recorded accept (parity with the VM's break).
                if (target < 0) {
                    mv.visitJumpInsn(Opcodes.GOTO, dfaEnd);
                    if (!isLast) {
                        mv.visitLabel(nextRange);
                    }
                    continue;
                }

                // Target entry mask BEFORE the transition's ops: a
                // mask-failing transition is never taken, so its tag writes
                // must not contaminate the register file — contaminated tag
                // writes surface as skipped groups (parity with
                // TdfaRunner's walk).
                // Checked at pos+width without mutating POS — ops still need
                // the source position for SET_POS. (No emitted check: this
                // emitter runs only on fastPath artifacts, whose entry masks
                // are all zero — the VM walk owns the masked discipline.)

                // register ops (extract only)
                if (opsOff != 0) {
                    emitOpsInline(mv, op, opsOff, REGS, POS, TREE);
                }

                // state = target
                ic(mv, target);
                mv.visitVarInsn(Opcodes.ISTORE, STATE);

                // codepoint pair advance — if decoded a non-BMP codepoint
                if (hi > 0xFFFF || (lo <= 0xDBFF && hi >= 0xD800)) {
                    Label noAdv = new Label();
                    mv.visitVarInsn(Opcodes.ILOAD, C_LV);
                    mv.visitLdcInsn(0x10000);
                    mv.visitJumpInsn(Opcodes.IF_ICMPLT, noAdv);
                    mv.visitIincInsn(POS, 1);
                    mv.visitLabel(noAdv);
                }

                // pos++
                mv.visitIincInsn(POS, 1);
                mv.visitJumpInsn(Opcodes.GOTO, dfaLoop);

                if (!isLast) {
                    mv.visitLabel(nextRange);
                }
            }
            mv.visitLabel(stateDead);
            mv.visitJumpInsn(Opcodes.GOTO, dfaEnd);
        }
        mv.visitLabel(def);
        mv.visitJumpInsn(Opcodes.GOTO, dfaEnd);
    }

    // ===== phi — eager final ops at accept-record time =====

    /**
     * Emits {@code private static void phi(int state, int[] regs, int pos)}:
     * LOOKUPSWITCH over accepting states applying the state's φ ops into
     * {@code regs} at {@code pos}. Called at the moment an accept is recorded
     * (BT22 match-declaration semantics) — the φ ops read accept-time working
     * values, which any later transition may clobber. A lazy replay (ψ/φ
     * switch on lastAcceptState after the walk) would be unsound for exactly
     * that reason; with eager application {@code pos == lastAcceptPos} by
     * construction and φ is always the right list.
     */
    private static void genPhi(ClassWriter cw, Tdfa tdfa) {
        int[] op = tdfa.ops(), sfo = tdfa.stateFinalOpsOff(), sm = tdfa.stateMeta();
        boolean multi = tdfa.multiValued();
        List<int[]> finals = new ArrayList<>();
        for (int s = 0; s < sm.length; s++) {
            if ((sm[s] & 1) != 0 && sfo[s] != 0) {
                finals.add(new int[]{s, sfo[s]});
            }
        }
        // Multi-valued artifacts carry the walk's TagTree (slot 3) for
        // their APPEND finals; single-valued keep the 3-arg form.
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "phi",
            multi ? "(I[II" + TAGTREE_D + ")V" : "(I[II)V", null, null);
        mv.visitCode();
        if (!finals.isEmpty()) {
            int nf = finals.size();
            int[] keys = new int[nf];
            Label[] fl = new Label[nf];
            Label fDef = new Label();
            for (int k = 0; k < nf; k++) {
                keys[k] = finals.get(k)[0];
                fl[k] = new Label();
            }
            // locals: 0=state, 1=regs, 2=pos [, 3=tree]
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            mv.visitLookupSwitchInsn(fDef, keys, fl);
            for (int k = 0; k < nf; k++) {
                mv.visitLabel(fl[k]);
                emitOpsInline(mv, op, finals.get(k)[1], 1, 2, multi ? 3 : -1);
                mv.visitInsn(Opcodes.RETURN);
            }
            mv.visitLabel(fDef);
        }
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * Emits {@code private static boolean phiMasked(int state, int[] regs, int pos, int pf)}:
     * the position-aware accept gate + eager φ in one. LOOKUPSWITCH over
     * accepting states; within a state, TABLESWITCH over the 64 posFlags
     * values, deduplicated by cell: identical cells share one ops block
     * ({@code return true}), {@code -1} cells fall through to
     * {@code return false} (no accept config alive — the gate the
     * accept-mask intersection only approximated).
     */
    private static void genPhiMasked(ClassWriter cw, Tdfa tdfa) {
        int[] op = tdfa.ops(), sm = tdfa.stateMeta(), byMask = tdfa.stateFinalOpsByMask();
        List<Integer> accStates = new ArrayList<>();
        for (int s = 0; s < sm.length; s++) {
            if ((sm[s] & 1) != 0) {
                accStates.add(s);
            }
        }
        boolean multi = tdfa.multiValued();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "phiMasked",
            multi ? "(I[III" + TAGTREE_D + ")Z" : "(I[III)Z", null, null);
        mv.visitCode();
        if (!accStates.isEmpty()) {
            int nf = accStates.size();
            int[] keys = new int[nf];
            Label[] fl = new Label[nf];
            Label fDef = new Label();
            for (int k = 0; k < nf; k++) {
                keys[k] = accStates.get(k);
                fl[k] = new Label();
            }
            // locals: 0=state, 1=regs, 2=pos, 3=pf
            mv.visitVarInsn(Opcodes.ILOAD, 0);
            mv.visitLookupSwitchInsn(fDef, keys, fl);
            for (int k = 0; k < nf; k++) {
                mv.visitLabel(fl[k]);
                int s = accStates.get(k);
                // Dedup cells → one block per distinct value.
                int cells = tdfa.posFlagCells();
                Map<Integer, Label> cellLabels = new LinkedHashMap<>();
                for (int M = 0; M < cells; M++) {
                    cellLabels.computeIfAbsent(byMask[s * cells + M], x -> new Label());
                }
                Label[] ml = new Label[cells];
                for (int M = 0; M < cells; M++) {
                    ml[M] = cellLabels.get(byMask[s * cells + M]);
                }
                Label defL = cellLabels.containsKey(-1) ? cellLabels.get(-1) : cellLabels.values().iterator().next(); // default unreachable
                mv.visitVarInsn(Opcodes.ILOAD, 3);
                mv.visitTableSwitchInsn(0, cells - 1, defL, ml);
                for (Map.Entry<Integer, Label> e : cellLabels.entrySet()) {
                    mv.visitLabel(e.getValue());
                    int cell = e.getKey();
                    if (cell > 0) {
                        // locals: 0=state, 1=regs, 2=pos, 3=pf [, 4=tree]
                        emitOpsInline(mv, op, cell, 1, 2, multi ? 4 : -1);
                    }
                    mv.visitInsn(cell < 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1);
                    mv.visitInsn(Opcodes.IRETURN);
                }
            }
            mv.visitLabel(fDef);
        }
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== position flags (inline) =====

    private static void emitPFInline(MethodVisitor mv, String owner, int IN, int POS, int LEN, int RESULT, int T1,
        int T2, boolean unicodeWord, boolean markBase, PfAxes ax) {
        // pf = 0
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);

        // BEGIN_TEXT: pos == 0 (unless java's (?m)^ end-of-input exclusion
        // applies — see emitBeginTextLineBit) || lineBegin(pos)
        emitBeginTextLineBit(mv, IN, POS, LEN, RESULT, T1, ax);

        // if (pos == len) pf |= 2
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        Label l2 = new Label();
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, l2);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitLabel(l2);

        // || lineEnd(pos): before-terminator, axis-selected
        emitEndTextLineBit(mv, IN, POS, LEN, RESULT, T2, ax);

        // if (pos == 0) pf |= 16  (ABS_BEGIN, \A — always)
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        Label lab = new Label();
        mv.visitJumpInsn(Opcodes.IFNE, lab);
        mv.visitIntInsn(Opcodes.BIPUSH, 16);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitLabel(lab);

        // if (pos == len) pf |= 32  (ABS_END, \z — always)
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        Label lae = new Label();
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, lae);
        mv.visitIntInsn(Opcodes.BIPUSH, 32);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitLabel(lae);

        // FINAL_END (plain $, END_OF_TEXT_ONLY unset): end, or immediately
        // before the final terminator run
        emitFinalEndBit(mv, IN, POS, LEN, RESULT, T1, ax);

        // prevWord = pos > 0 && isWordBefore(pos, len, input)   [unicode: decodes surrogate pairs]
        Label prevFalse = new Label(), prevDone = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitJumpInsn(Opcodes.IFLE, prevFalse);
        if (unicodeWord) {
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isWordBefore", "(IILjava/lang/String;)Z", false);
        } else {
            // ASCII word check with java's mark fallback (see the String path).
            Label mk = new Label();
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.ISUB);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            mv.visitVarInsn(Opcodes.ISTORE, T1);
            if (markBase) {
                emitIsWordBranch(mv, T1, mk, false, owner);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitJumpInsn(Opcodes.GOTO, prevDone); // the word path skips the mark block
                emitMarkFallback(mv, T1, mk, prevDone, prevFalse, IN, POS, true, owner);
            } else {
                emitIsWordBranch(mv, T1, prevFalse, false, owner);
                mv.visitInsn(Opcodes.ICONST_1);
            }
        }
        mv.visitJumpInsn(Opcodes.GOTO, prevDone);
        mv.visitLabel(prevFalse);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLabel(prevDone);
        mv.visitVarInsn(Opcodes.ISTORE, T1); // prevWord

        // currWord = pos < len && isWordAt(pos, len, input)
        Label currFalse = new Label(), currDone = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, currFalse);
        if (unicodeWord) {
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isWordAt", "(IILjava/lang/String;)Z", false);
        } else {
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            mv.visitVarInsn(Opcodes.ISTORE, T2);
            Label mk = new Label();
            if (markBase) {
                emitIsWordBranch(mv, T2, mk, false, owner);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitJumpInsn(Opcodes.GOTO, currDone); // the word path skips the mark block
                emitMarkFallback(mv, T2, mk, currDone, currFalse, IN, POS, false, owner);
            } else {
                emitIsWordBranch(mv, T2, currFalse, false, owner);
                mv.visitInsn(Opcodes.ICONST_1);
            }
        }
        mv.visitJumpInsn(Opcodes.GOTO, currDone);
        mv.visitLabel(currFalse);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLabel(currDone);
        // stack: currWord (0 or 1)

        // if (prevWord != currWord) pf |= 4; else pf |= 8
        mv.visitVarInsn(Opcodes.ILOAD, T1); // prevWord (below currWord on stack)
        Label noWB = new Label(), pfDone = new Label();
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, noWB);
        mv.visitInsn(Opcodes.ICONST_4);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitJumpInsn(Opcodes.GOTO, pfDone);
        mv.visitLabel(noWB);
        mv.visitIntInsn(Opcodes.BIPUSH, 8);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitLabel(pfDone);
    }

    // ===== position-flag pivots: emit-time axis specialization =====

    /**
     * The artifact's frozen position-flag pivot selections (from its
     * {@link Tdfa#semantics()}): the emitted BEGIN_TEXT/END_TEXT/FINAL_END
     * predicates transcribe the interpreter's {@code lineBegin}/{@code
     * lineEnd}/{@code finalEnd} exactly, per axis — no runtime axis check,
     * the selection is bytecode. The terminator set is data: the unit
     * chain, the pair guards and the constants are all emitted from the
     * value, so a custom set specializes exactly like a stock one (for
     * the stock values the emitted compare sequences are the ones the
     * hand-written predicates used to emit).
     */
    private static final class PfAxes {
        /** The terminator set ({@code \n}-only or the full JDK set, or a
         *  custom value — all bytecode-identical in shape to the old
         *  hand-written specializations of their value). */
        final Terminators terms;
        /** EMPTY_LAST_LINE set: {@code ^}(?m) may match the empty last line. */
        final boolean emptyLastLine;
        /** The artifact consults FINAL_END (plain-{@code $} compiles). */
        final boolean finalEnd;

        PfAxes(Terminators terms, boolean emptyLastLine, boolean finalEnd) {
            this.terms = terms;
            this.emptyLastLine = emptyLastLine;
            this.finalEnd = finalEnd;
        }

        /** The one-unit-no-pair shape: the membership chain is a single
         *  compare (the stock {@code \n}-only set). */
        boolean single() {
            return !terms.hasPair() && terms.unitCount() == 1;
        }
    }

    private static PfAxes pfAxes(Tdfa tdfa) {
        return new PfAxes(tdfa.semantics().terminators(), tdfa.semantics().isEmptyLastLine(),
            (tdfa.posFlagDeps() & Tnfa.FINAL_END) != 0);
    }

    /**
     * Push a codepoint constant with the narrowest instruction
     * (BIPUSH/SIPUSH/LDC) — the emitter's only primitive loader.
     */
    private static void constInsn(MethodVisitor mv, int v) {
        if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.BIPUSH, v);
        } else if (v <= Short.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.SIPUSH, v);
        } else {
            mv.visitLdcInsn(v);
        }
    }

    /**
     * Branch to {@code notTerm} unless the char in {@code c} is a member
     * of the terminator set — one compare per unit, emitted from the
     * value's sorted units (a two-unit pair is two units of one
     * terminator; the pair guards are the callers', position-aware).
     */
    private static void emitTerminatorCheck(MethodVisitor mv, int c, Label notTerm, Terminators terms) {
        Label isTerm = new Label();
        for (int u : terms.units()) {
            mv.visitVarInsn(Opcodes.ILOAD, c);
            constInsn(mv, u);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, isTerm);
        }
        mv.visitJumpInsn(Opcodes.GOTO, notTerm);
        mv.visitLabel(isTerm);
    }

    /**
     * BEGIN_TEXT's after-terminator half over String input: {@code pos > 0}
     * is the caller's {@code pos == 0} disjunct's complement here — emits
     * {@code if (pos > 0 && lineBegin(pos)) pf |= 1}, axis-specialized:
     * {@code \n}-only (UNIX_LINES) or the full set minus {@code \r\n}
     * interiors, and never after the trailing terminator unless
     * EMPTY_LAST_LINE is set.
     */
    private static void emitBeginTextLineBit(MethodVisitor mv, int IN, int POS, int LEN, int RESULT, int T1,
        PfAxes ax) {
        Label done = new Label();
        Label set = new Label();
        Label afterTerm = new Label();
        // pos == 0 (and, unless EMPTY_LAST_LINE, pos != len — java's (?m)^
        // never matches at end of input, not even at position 0 of an empty
        // input: "Perl does not match ^ at end of input even after newline")
        // → set; the no-final-terminator-exclusion side keeps the
        // unconditional begin.
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitJumpInsn(Opcodes.IFNE, afterTerm);
        if (!ax.emptyLastLine) {
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, done);
        }
        mv.visitJumpInsn(Opcodes.GOTO, set);
        // pos > 0: after-terminator, from the set's units (a one-unit
        // no-pair set is the single-compare shape the \n-only stock
        // always emitted)
        mv.visitLabel(afterTerm);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitJumpInsn(Opcodes.IFLE, done);
        if (ax.single()) {
            // if (charAt(pos-1) == unit [&& pos < len]) set
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.ISUB);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            constInsn(mv, ax.terms.units()[0]);
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, done);
        } else {
            // prev = charAt(pos-1) → T1; if (!term(prev)) done
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.ISUB);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            mv.visitVarInsn(Opcodes.ISTORE, T1);
            emitTerminatorCheck(mv, T1, done, ax.terms);
            if (ax.terms.hasPair()) {
                // pair interior: prev == pairLo && pos < len && charAt(pos) == pairHi → done
                Label noRn = new Label();
                mv.visitVarInsn(Opcodes.ILOAD, T1);
                constInsn(mv, ax.terms.pairLo());
                mv.visitJumpInsn(Opcodes.IF_ICMPNE, noRn);
                mv.visitVarInsn(Opcodes.ILOAD, POS);
                mv.visitVarInsn(Opcodes.ILOAD, LEN);
                mv.visitJumpInsn(Opcodes.IF_ICMPGE, noRn);
                mv.visitVarInsn(Opcodes.ALOAD, IN);
                mv.visitVarInsn(Opcodes.ILOAD, POS);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
                constInsn(mv, ax.terms.pairHi());
                mv.visitJumpInsn(Opcodes.IF_ICMPEQ, done);
                mv.visitLabel(noRn);
            }
        }
        if (!ax.emptyLastLine) {
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitJumpInsn(Opcodes.IF_ICMPGE, done);
        }
        mv.visitLabel(set);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitLabel(done);
    }

    /**
     * END_TEXT's before-terminator half over String input: {@code if
     * (pos < len && lineEnd(pos)) pf |= 2} — before any {@code \n}
     * (UNIX_LINES) or any full-set terminator minus {@code \r\n} interiors.
     */
    private static void emitEndTextLineBit(MethodVisitor mv, int IN, int POS, int LEN, int RESULT, int T2, PfAxes ax) {
        Label done = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, done);
        if (ax.single()) {
            // if (charAt(pos) == unit) set
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            constInsn(mv, ax.terms.units()[0]);
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, done);
        } else {
            // c = charAt(pos) → T2; if (!term(c)) done
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            mv.visitVarInsn(Opcodes.ISTORE, T2);
            emitTerminatorCheck(mv, T2, done, ax.terms);
            if (ax.terms.hasPair()) {
                // pair interior: c == pairHi && pos > 0 && charAt(pos-1) == pairLo → done
                Label ok = new Label();
                mv.visitVarInsn(Opcodes.ILOAD, T2);
                constInsn(mv, ax.terms.pairHi());
                mv.visitJumpInsn(Opcodes.IF_ICMPNE, ok);
                mv.visitVarInsn(Opcodes.ILOAD, POS);
                mv.visitJumpInsn(Opcodes.IFLE, ok);
                mv.visitVarInsn(Opcodes.ALOAD, IN);
                mv.visitVarInsn(Opcodes.ILOAD, POS);
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitInsn(Opcodes.ISUB);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
                constInsn(mv, ax.terms.pairLo());
                mv.visitJumpInsn(Opcodes.IF_ICMPEQ, done);
                mv.visitLabel(ok);
            }
        }
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitLabel(done);
    }

    /**
     * FINAL_END over String input (emitted only when the artifact consults
     * it — JUR plain-{@code $} compiles): {@code if (finalEnd(pos)) pf |=
     * 64} — end of input, or immediately before the FINAL terminator run
     * (lone terminator or one {@code \r\n}; under UNIX_LINES {@code \r}
     * is a plain char, so the {@code \r\n} interior exclusion is off).
     */
    private static void emitFinalEndBit(MethodVisitor mv, int IN, int POS, int LEN, int RESULT, int T1, PfAxes ax) {
        if (!ax.finalEnd) {
            return;
        }
        // notSet: every failing path jumps here (placed AFTER the set block,
        // so fall-through can never reach it).
        Label notSet = new Label();
        Label set = new Label();
        // pos == len → set
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, set);
        // c = charAt(pos) → T1
        mv.visitVarInsn(Opcodes.ALOAD, IN);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, T1);
        if (ax.single()) {
            // c == unit && pos + 1 == len → set
            mv.visitVarInsn(Opcodes.ILOAD, T1);
            constInsn(mv, ax.terms.units()[0]);
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, notSet);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IADD);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, set);
            mv.visitJumpInsn(Opcodes.GOTO, notSet);
        }
        // full set: if (!term(c)) notSet
        emitTerminatorCheck(mv, T1, notSet, ax.terms);
        if (ax.terms.hasPair()) {
            // interior of a final pair: c == pairHi && pos > 0 && charAt(pos-1) == pairLo → notSet
            Label noInt = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, T1);
            constInsn(mv, ax.terms.pairHi());
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, noInt);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitJumpInsn(Opcodes.IFLE, noInt);
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.ISUB);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            constInsn(mv, ax.terms.pairLo());
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, notSet);
            mv.visitLabel(noInt);
            // reach-the-end: c == pairLo ? (pos+1==len || (charAt(pos+1)==pairHi && pos+2==len))
            //                  : pos+1==len
            Label cr = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, T1);
            constInsn(mv, ax.terms.pairLo());
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, cr);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IADD);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, set);
            mv.visitJumpInsn(Opcodes.GOTO, notSet);
            mv.visitLabel(cr);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IADD);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, set);
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IADD);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
            constInsn(mv, ax.terms.pairHi());
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, notSet);
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_2);
            mv.visitInsn(Opcodes.IADD);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitJumpInsn(Opcodes.IF_ICMPNE, notSet);
        } else {
            // no pair: every unit reaches the end as a single unit
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.IADD);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitJumpInsn(Opcodes.IF_ICMPEQ, set);
            mv.visitJumpInsn(Opcodes.GOTO, notSet);
        }
        mv.visitLabel(set);
        mv.visitLdcInsn(64);
        mv.visitVarInsn(Opcodes.ILOAD, RESULT);
        mv.visitInsn(Opcodes.IOR);
        mv.visitVarInsn(Opcodes.ISTORE, RESULT);
        mv.visitLabel(notSet);
    }

    // ===== isWord (branch to notWord if false) =====

    /**
     * The ASCII word check's mark fallback, emitted: {@code mark} is where
     * {@link #emitIsWordBranch} sends a NOT-word char; a non-spacing mark
     * with a base character is word (java's {@code Bound} rule —
     * {@code TdfaRunner.markWithBase}), anything else falls to
     * {@code notWordEnd}. {@code idxIsPosMinus1} picks the mark's index
     * ({@code pos - 1} for the left read, {@code pos} for the right); the
     * inlined fast paths run with the window start 0.
     */
    private static void emitMarkFallback(MethodVisitor mv, int lvChar, Label mark, Label doneLabel, Label notWordEnd,
        int IN, int POS, boolean idxIsPosMinus1, String owner) {
        mv.visitLabel(mark);
        // if (c < 0x300) not word
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitIntInsn(Opcodes.SIPUSH, 0x300);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notWordEnd);
        // if (markWithBase(input, idx, 0)) word
        mv.visitVarInsn(Opcodes.ALOAD, IN);
        if (idxIsPosMinus1) {
            mv.visitVarInsn(Opcodes.ILOAD, POS);
            mv.visitInsn(Opcodes.ICONST_1);
            mv.visitInsn(Opcodes.ISUB);
        } else {
            mv.visitVarInsn(Opcodes.ILOAD, POS);
        }
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "markWithBase", "(Ljava/lang/CharSequence;II)Z", false);
        mv.visitJumpInsn(Opcodes.IFEQ, notWordEnd);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitJumpInsn(Opcodes.GOTO, doneLabel);
    }

    private static void emitIsWordBranch(MethodVisitor mv, int lvChar, Label notWord, boolean unicodeWord,
        String owner) {
        if (unicodeWord) {
            mv.visitVarInsn(Opcodes.ILOAD, lvChar);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isUnicodeWordChar", "(I)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, notWord);
            return;
        }
        Label isWord = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitLdcInsn(95); // '_'
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, isWord);
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitIntInsn(Opcodes.BIPUSH, 48); // '0'
        Label cl = new Label();
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, cl);
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitIntInsn(Opcodes.BIPUSH, 57); // '9'
        mv.visitJumpInsn(Opcodes.IF_ICMPLE, isWord);
        mv.visitLabel(cl);
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitIntInsn(Opcodes.BIPUSH, 97); // 'a'
        Label cu = new Label();
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, cu);
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitIntInsn(Opcodes.BIPUSH, 122); // 'z'
        mv.visitJumpInsn(Opcodes.IF_ICMPLE, isWord);
        mv.visitLabel(cu);
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitIntInsn(Opcodes.BIPUSH, 65); // 'A'
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notWord);
        mv.visitVarInsn(Opcodes.ILOAD, lvChar);
        mv.visitIntInsn(Opcodes.BIPUSH, 90); // 'Z'
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notWord);
        mv.visitLabel(isWord);
        // fall through = is word
    }

    // ===== codepoint decode from surrogate pair (inline) =====

    private static void emitCodePointDecode(MethodVisitor mv, int IN, int C_LV, int POS, int LEN, int T1) {
        Label notSur = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, C_LV);
        mv.visitLdcInsn(0xD800);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notSur);
        mv.visitVarInsn(Opcodes.ILOAD, C_LV);
        mv.visitLdcInsn(0xDBFF);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notSur);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, notSur);
        mv.visitVarInsn(Opcodes.ALOAD, IN);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, T1);
        mv.visitVarInsn(Opcodes.ILOAD, T1);
        mv.visitLdcInsn(0xDC00);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notSur);
        mv.visitVarInsn(Opcodes.ILOAD, T1);
        mv.visitLdcInsn(0xDFFF);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notSur);
        mv.visitVarInsn(Opcodes.ILOAD, C_LV);
        mv.visitLdcInsn(0xD800);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitIntInsn(Opcodes.BIPUSH, 10);
        mv.visitInsn(Opcodes.ISHL);
        mv.visitVarInsn(Opcodes.ILOAD, T1);
        mv.visitLdcInsn(0xDC00);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitInsn(Opcodes.IADD);
        mv.visitLdcInsn(0x10000);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ISTORE, C_LV);
        mv.visitLabel(notSur);
    }

    // ===== isUnicodeWordChar: binary-search WORD_RANGES for \b under (?u) =====

    private static void genIsUnicodeWordChar(ClassWriter cw, String owner) {
        MethodVisitor mv =
            cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "isUnicodeWordChar", "(I)Z", null, null);
        mv.visitCode();
        // locals: 0 = c, 1 = lo, 2 = hi
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 1);
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "WORD_RANGES", "[I");
        mv.visitInsn(Opcodes.ARRAYLENGTH);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitInsn(Opcodes.IDIV);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitVarInsn(Opcodes.ISTORE, 2);
        // while (lo <= hi)
        Label loop = new Label(), notFound = new Label();
        mv.visitLabel(loop);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notFound);
        // mid = (lo + hi) >>> 1
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitInsn(Opcodes.IADD);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IUSHR);
        mv.visitVarInsn(Opcodes.ISTORE, 3); // mid (local 3)
        // rLo = WORD_RANGES[mid * 2]
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "WORD_RANGES", "[I");
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitInsn(Opcodes.IALOAD);
        mv.visitVarInsn(Opcodes.ISTORE, 4); // rLo (local 4)
        // rHi = WORD_RANGES[mid * 2 + 1]
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "WORD_RANGES", "[I");
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitInsn(Opcodes.IMUL);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitInsn(Opcodes.IALOAD);
        mv.visitVarInsn(Opcodes.ISTORE, 5); // rHi (local 5)
        // if (c < rLo) { hi = mid - 1; goto loop }
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        Label geLo = new Label();
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, geLo);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitVarInsn(Opcodes.ISTORE, 2);
        mv.visitJumpInsn(Opcodes.GOTO, loop);
        mv.visitLabel(geLo);
        // if (c > rHi) { lo = mid + 1; goto loop }
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 5);
        Label inRange = new Label();
        mv.visitJumpInsn(Opcodes.IF_ICMPLE, inRange);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ISTORE, 1);
        mv.visitJumpInsn(Opcodes.GOTO, loop);
        mv.visitLabel(inRange);
        // return true
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(notFound);
        // return false
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== isWordBefore / isWordAt: word-char checks that decode surrogate pairs =====

    /**
     * Emits {@code private static boolean isWordBefore(int pos, int len, String input)}:
     * whether the character immediately before {@code pos} is a word character. A low
     * surrogate at {@code pos-1} paired with a high surrogate at {@code pos-2} is decoded
     * to the full supplementary codepoint before the {@code isUnicodeWordChar} search, so
     * {@code \b} adjacent to supplementary word chars (e.g. U+1D504) is computed correctly.
     */
    private static void genIsWordBefore(ClassWriter cw, String owner) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "isWordBefore",
            "(IILjava/lang/String;)Z", null, null);
        mv.visitCode();
        // locals: 0=pos, 1=len, 2=input, 3=c, 4=h
        Label notPos = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitJumpInsn(Opcodes.IFLE, notPos);
        // c = input[pos - 1]
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, 3);
        // if (c >= 0xDC00 && c <= 0xDFFF && pos >= 2)
        Label notLow = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitLdcInsn(0xDC00);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notLow);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitLdcInsn(0xDFFF);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notLow);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitIntInsn(Opcodes.BIPUSH, 2);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notLow);
        // h = input[pos - 2]; if (h >= 0xD800 && h <= 0xDBFF)
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitIntInsn(Opcodes.BIPUSH, 2);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, 4);
        Label notHigh = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitLdcInsn(0xD800);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notHigh);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitLdcInsn(0xDBFF);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notHigh);
        // return isUnicodeWordChar(((h - 0xD800) << 10) + (c - 0xDC00) + 0x10000)
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitLdcInsn(0xD800);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitIntInsn(Opcodes.BIPUSH, 10);
        mv.visitInsn(Opcodes.ISHL);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitLdcInsn(0xDC00);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitInsn(Opcodes.IADD);
        mv.visitLdcInsn(0x10000);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isUnicodeWordChar", "(I)Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        // return isUnicodeWordChar(c)
        mv.visitLabel(notHigh);
        mv.visitLabel(notLow);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isUnicodeWordChar", "(I)Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        // return false
        mv.visitLabel(notPos);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * Emits {@code private static boolean isWordAt(int pos, int len, String input)}:
     * whether the character at {@code pos} is a word character; a high surrogate at
     * {@code pos} paired with a low surrogate at {@code pos+1} is decoded first.
     */
    private static void genIsWordAt(ClassWriter cw, String owner) {
        MethodVisitor mv =
            cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "isWordAt", "(IILjava/lang/String;)Z", null, null);
        mv.visitCode();
        // locals: 0=pos, 1=len, 2=input, 3=c, 4=l
        Label notPos = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, notPos);
        // c = input[pos]
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, 3);
        // if (c >= 0xD800 && c <= 0xDBFF && pos + 1 < len)
        Label notHigh = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitLdcInsn(0xD800);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notHigh);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitLdcInsn(0xDBFF);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notHigh);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ILOAD, 1);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, notHigh);
        // l = input[pos + 1]; if (l >= 0xDC00 && l <= 0xDFFF)
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, 4);
        Label notLow = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitLdcInsn(0xDC00);
        mv.visitJumpInsn(Opcodes.IF_ICMPLT, notLow);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitLdcInsn(0xDFFF);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, notLow);
        // return isUnicodeWordChar(((c - 0xD800) << 10) + (l - 0xDC00) + 0x10000)
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitLdcInsn(0xD800);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitIntInsn(Opcodes.BIPUSH, 10);
        mv.visitInsn(Opcodes.ISHL);
        mv.visitVarInsn(Opcodes.ILOAD, 4);
        mv.visitLdcInsn(0xDC00);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitInsn(Opcodes.IADD);
        mv.visitLdcInsn(0x10000);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isUnicodeWordChar", "(I)Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        // return isUnicodeWordChar(c)
        mv.visitLabel(notLow);
        mv.visitLabel(notHigh);
        mv.visitVarInsn(Opcodes.ILOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "isUnicodeWordChar", "(I)Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        // return false
        mv.visitLabel(notPos);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== register ops (inline, transition) =====

    private static void emitOpsInline(MethodVisitor mv, int[] op, int off, int REGS, int POS, int TREE) {
        int j = off;
        while (op[j] != Tdfa.OP_END) {
            int opc = op[j], dst = op[j + 1], src = op[j + 2];
            if (opc == Tdfa.OP_SET_POS) {
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                ic(mv, dst);
                mv.visitVarInsn(Opcodes.ILOAD, POS);
                mv.visitInsn(Opcodes.IASTORE);
            } else if (opc == Tdfa.OP_SET_NIL) {
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                ic(mv, dst);
                mv.visitInsn(Opcodes.ICONST_M1);
                mv.visitInsn(Opcodes.IASTORE);
            } else if (opc == Tdfa.OP_COPY) {
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                ic(mv, dst);
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                ic(mv, src);
                mv.visitInsn(Opcodes.IALOAD);
                mv.visitInsn(Opcodes.IASTORE);
            } else if (opc == Tdfa.OP_APPEND_POS) {
                // regs[dst] = TdfaRunner.appendVal(regs[src], pos, tree)
                // (multi-valued artifacts only — TREE is a valid local there)
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                ic(mv, dst);
                mv.visitVarInsn(Opcodes.ALOAD, REGS);
                ic(mv, src);
                mv.visitInsn(Opcodes.IALOAD);
                mv.visitVarInsn(Opcodes.ILOAD, POS);
                mv.visitVarInsn(Opcodes.ALOAD, TREE);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "appendVal", "(II" + TAGTREE_D + ")I", false);
                mv.visitInsn(Opcodes.IASTORE);
            }
            j += 3;
        }
    }

    // ===== small helpers =====

    private static void ic(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) {
            mv.visitInsn(Opcodes.ICONST_0 + v);
        } else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.BIPUSH, v);
        } else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) {
            mv.visitIntInsn(Opcodes.SIPUSH, v);
        } else {
            mv.visitLdcInsn(v);
        }
    }

    // ===== DELEGATE-mode emitters (forward every hot method to the embedded runner) =====

    /**
     * The {@code StreamEngine} implementation, emitted for EVERY generated
     * class (INLINED and DELEGATE alike): one forwarding stub to the
     * embedded runner's driver — the same one-definition move INLINED
     * classes make for whole-input matching on partial-whole artifacts
     * (see docs/streaming-input.md: both tiers serve streaming through
     * the one driver, so their answers are identical by construction).
     */
    private static void genStreaming(ClassWriter cw, String owner) {
        String d = "(L" + CHUNK_SOURCE + ";)L" + STREAM_MATCHER + ";";
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "streamingMatcher", d, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "streamingMatcher", d, false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * Emit a minimal {@code <init>(Tdfa)} that stores a fresh {@link TdfaRunner}
     * in the {@code runner} instance field. No static fields, no caches, no
     * {@code <clinit>} — the generated class is a thin wrapper for DFAs too
     * large to inline (e.g. dictionary alternations with 20 K+ states).
     */
    private static void genDelegateInit(ClassWriter cw, String owner) {
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "runner", RUNNER_D, null, null).visitEnd();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(" + TDFA_D + ")V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitTypeInsn(Opcodes.NEW, RUNNER);
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, RUNNER, "<init>", "(" + TDFA_D + ")V", false);
        mv.visitFieldInsn(Opcodes.PUTFIELD, owner, "runner", RUNNER_D);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void genDelegateMatch(ClassWriter cw, String owner) {
        MethodVisitor mv =
            cw.visitMethod(Opcodes.ACC_PUBLIC, "match", "(" + CS_D + "I" + SCRATCH_D + ")L" + RESULT + ";", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        mv.visitVarInsn(Opcodes.ALOAD, 3);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "match", "(" + CS_D + "I" + SCRATCH_D + ")L" + RESULT + ";",
            false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * Override of the {@code RegexEngine.matchWhole} default. DELEGATE-mode
     * classes forward to the embedded runner's native cut-free whole walk
     * (the runner holds the same artifact, so the walk is exact). INLINED
     * classes ({@link #genMatchWholeInlined}) emit the walk itself.
     */
    private static void genMatchWhole(ClassWriter cw, String owner) {
        MethodVisitor mv =
            cw.visitMethod(Opcodes.ACC_PUBLIC, "matchWhole", "(" + CS_D + SCRATCH_D + ")L" + RESULT + ";", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "matchWhole", "(" + CS_D + SCRATCH_D + ")L" + RESULT + ";",
            false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * INLINED-mode {@code matchWhole}, emitted AS the interface's carrier-
     * aware {@code matchWhole(CS, MatchScratch)}: String inputs run the
     * emitted whole-walk leaf ({@link #genWholeOne} — same per-state dispatch
     * and register machinery as {@code extractOne}, whole protocol: no stop
     * table, accept gate + φ exactly at EOF); non-Strings delegate to the
     * runner's generic walk. Traces ANCHORED/GENERIC at the same points
     * {@code TdfaRunner.matchWhole} does (strategy conformance).
     */
    private static void genMatchWholeInlined(ClassWriter cw, String owner) {
        MethodVisitor mv =
            cw.visitMethod(Opcodes.ACC_PUBLIC, "matchWhole", "(" + CS_D + SCRATCH_D + ")L" + RESULT + ";", null, null);
        mv.visitCode();
        // locals: 1 = input, 2 = sc
        Label isStr = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, STR);
        mv.visitJumpInsn(Opcodes.IFNE, isStr);
        emitTrace(mv, "GENERIC");
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "matchWhole", "(" + CS_D + SCRATCH_D + ")L" + RESULT + ";",
            false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(isStr);
        emitTrace(mv, "ANCHORED");
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitTypeInsn(Opcodes.CHECKCAST, STR);
        mv.visitVarInsn(Opcodes.ALOAD, 2);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "wholeOne",
            "(Ljava/lang/String;" + SCRATCH_D + ")L" + HOLDER + ";", false);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "toResult", "(L" + HOLDER + ";)L" + RESULT + ";", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * The generated whole-walk leaf ({@code private static MatchHolder
     * wholeOne(String s)}): anchored at 0, walks to end-of-input, succeeds
     * iff an accept is alive exactly at EOF — the bytecode transcription of
     * {@code TdfaRunner.wholeWalk} for fastPath DFAs (no entry/transition
     * masks, disjoint ranges — pickMode guarantees this for INLINED
     * classes), so the loop itself carries no mask machinery: no
     * positionFlags, no entry checks, no stop table. φ applies once at EOF
     * reading EOF-time registers — state-keyed when accepting states are
     * uniform, else (φ-variant states, {@code stateFinalOpsByMask != null})
     * the byMask table is authoritative exactly as in wholeWalk: gate AND
     * winner selection keyed by the EOF position flags via {@code
     * phiMasked} (positionFlagsC's unconditional word bits are safe — bits
     * no fm cell distinguishes never change the winner, see {@code
     * Tdfa.tableDeps}). A dead step (no transition) means the input is not
     * a whole match — null.
     */
    private static void genWholeOne(ClassWriter cw, Tdfa tdfa, String owner) {
        final int[] op = tdfa.ops();
        final int[] byMask = tdfa.stateFinalOpsByMask();
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "wholeOne",
            "(Ljava/lang/String;" + SCRATCH_D + ")L" + HOLDER + ";", null, null);
        mv.visitCode();
        // locals: 0=s, 1=sc, 2=len, 3=state, 4=pos, 5=regs, 6=c, 7=pf/t1, 8=r
        final int IN = 0, LEN = 2, STATE = 3, POS = 4, REGS = 5, C_LV = 6, PF = 7;
        // Multi-valued walks: the TagTree local.
        final boolean multi = tdfa.multiValued();
        final int TREE = multi ? 9 : -1;
        mv.visitVarInsn(Opcodes.ALOAD, IN);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "length", "()I", false);
        mv.visitVarInsn(Opcodes.ISTORE, LEN);
        // regs from the caller's carrier pool (clone-before-return, as
        // extractOne); ranged fill — pooled array may exceed n.
        if (tdfa.registerCount() == 0) {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitVarInsn(Opcodes.ASTORE, REGS);
        } else {
            // REGS = TdfaRunner.takeRegs(n, sc); Arrays.fill(REGS, 0, n, -1);
            ic(mv, tdfa.registerCount());
            mv.visitVarInsn(Opcodes.ALOAD, 1); // sc
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "takeRegs", "(I" + SCRATCH_D + ")[I", false);
            mv.visitVarInsn(Opcodes.ASTORE, REGS);
            mv.visitVarInsn(Opcodes.ALOAD, REGS);
            mv.visitInsn(Opcodes.ICONST_0);
            ic(mv, tdfa.registerCount());
            mv.visitInsn(Opcodes.ICONST_M1);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, ARRAYS, "fill", "([IIII)V", false);
        }
        if (multi) {
            // TREE = TdfaRunner.takeTree(sc) — reset per walk (parity with
            // the interpreter's wholeWalk).
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, RUNNER, "takeTree", "(" + SCRATCH_D + ")" + TAGTREE_D, false);
            mv.visitVarInsn(Opcodes.ASTORE, TREE);
        }
        // fastPath ⇒ every entry mask is zero: no start-entry check to emit
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, STATE);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, POS);

        // loop: while (pos < len) step; dead → null
        Label loop = new Label(), eof = new Label(), dead = new Label();
        mv.visitLabel(loop);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, eof);
        mv.visitVarInsn(Opcodes.ALOAD, IN);
        mv.visitVarInsn(Opcodes.ILOAD, POS);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STR, "charAt", "(I)C", false);
        mv.visitVarInsn(Opcodes.ISTORE, C_LV);
        emitCodePointDecode(mv, IN, C_LV, POS, LEN, PF); // PF slot doubles as scratch t1
        emitDfaDispatch(mv, tdfa, owner, IN, STATE, POS, LEN, PF, C_LV, REGS, TREE, loop, dead, op);
        mv.visitLabel(dead);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);

        // EOF: accept gate + eager φ reading EOF-time registers, then the holder
        mv.visitLabel(eof);
        mv.visitFieldInsn(Opcodes.GETSTATIC, owner, "IS_ACCEPT", "[I");
        mv.visitVarInsn(Opcodes.ILOAD, STATE);
        mv.visitInsn(Opcodes.IALOAD);
        Label noAcc = new Label();
        mv.visitJumpInsn(Opcodes.IFEQ, noAcc);
        if (byMask != null) {
            // φ-variant accepting states: fm cell at [state*64 + eofFlags]
            // gates AND selects the winner's ops (wholeWalk parity). REGS is
            // null when registerCount == 0 — phiMasked's ops blocks only run
            // for cells > 0, which imply registers, so null never
            // dereferences (same contract as the extractOne call site).
            mv.visitVarInsn(Opcodes.ILOAD, STATE);
            mv.visitVarInsn(Opcodes.ALOAD, REGS);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            mv.visitVarInsn(Opcodes.ALOAD, IN);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "positionFlagsC", "(IILjava/lang/String;)I", false);
            if (multi) {
                mv.visitVarInsn(Opcodes.ALOAD, TREE);
            }
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "phiMasked",
                multi ? "(I[III" + TAGTREE_D + ")Z" : "(I[III)Z", false);
            mv.visitJumpInsn(Opcodes.IFEQ, noAcc);
        } else if (tdfa.registerCount() > 0) {
            mv.visitVarInsn(Opcodes.ILOAD, STATE);
            mv.visitVarInsn(Opcodes.ALOAD, REGS);
            mv.visitVarInsn(Opcodes.ILOAD, LEN);
            if (multi) {
                mv.visitVarInsn(Opcodes.ALOAD, TREE);
            }
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "phi", multi ? "(I[II" + TAGTREE_D + ")V" : "(I[II)V",
                false);
        }
        // r = regs == null ? new int[0] : regs.clone();
        // return new MatchHolder(0, len, r)
        if (tdfa.registerCount() == 0) {
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
        } else {
            mv.visitVarInsn(Opcodes.ALOAD, REGS);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "[I", "clone", "()Ljava/lang/Object;", false);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "[I");
        }
        mv.visitVarInsn(Opcodes.ASTORE, 8); // r
        mv.visitTypeInsn(Opcodes.NEW, HOLDER);
        mv.visitInsn(Opcodes.DUP);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ILOAD, LEN);
        mv.visitVarInsn(Opcodes.ALOAD, 8);
        if (multi) {
            mv.visitVarInsn(Opcodes.ALOAD, TREE);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TAGTREE, "snapshot", "()" + TAGTREE_D, false);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, HOLDER, "<init>", "(II[I" + TAGTREE_D + ")V", false);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, HOLDER, "<init>", "(II[I)V", false);
        }
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(noAcc);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /** RegexEngine metadata (groupCount/namedGroups/programSize), delegating to
     *  the final {@code runner} field — monomorphic. Needed by both dispatch
     *  modes since the generated class implements RegexEngine directly. */
    private static void genMetadataMethods(ClassWriter cw, String owner) {
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "groupCount", "()I", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "groupCount", "()I", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "namedGroups", "()Ljava/util/Map;", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "namedGroups", "()Ljava/util/Map;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "programSize", "()I", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, owner, "runner", RUNNER_D);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, RUNNER, "programSize", "()I", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ===== fast-path eligibility =====

    /**
     * Pick the ASM dispatch mode. Two modes:
     *
     * <ol>
     *   <li><b>INLINED</b> — fastPath-eligible DFAs only (no masks, disjoint
     *       ranges): per-state inlined range checks + inlined register ops in
     *       the emitted extract leaf, flat-table anchored matches loop, and an
     *       emitted strategy ladder mirroring {@code runStringExtractFast}.
     *       Fits when the size estimate is below {@link #INLINE_BUDGET_BYTES}.</li>
     *   <li><b>DELEGATE</b> — every hot method forwards to the embedded
     *       {@link TdfaRunner}. Bytecode trivially small; runtime
     *       VM-equivalent (it IS the VM ladder). Used for big DFAs (the 21
     *       K-state dictionary alternation, 268-state/352-tag lexer DFAs),
     *       non-fastPath DFAs (masks: word boundaries, anchors — the runner's
     *       generic walk is already optimal there), and literal needles
     *       (indexOf short-circuit).</li>
     * </ol>
     */
    private static DispatchMode pickMode(Tdfa tdfa) {
        // INLINED only pays for fastPath DFAs (the emitted leaf + ladder are
        // fastPath-shaped; eligibility is the shared TdfaRunner predicate);
        // everything else delegates to the runner ladder.
        if (!TdfaRunner.fastPathEligible(tdfa)) {
            return DispatchMode.DELEGATE;
        }
        if (estimateInlinedBytes(tdfa) <= INLINE_BUDGET_BYTES && estimatePhiMaskedBytes(tdfa) <= INLINE_BUDGET_BYTES) {
            return DispatchMode.INLINED;
        }
        return DispatchMode.DELEGATE;
    }

    /**
     * Rough byte-code cost estimate for INLINED {@code runExtract}. Counts
     * range-check code (~25 B/range), per-op register code (~7 B/op for
     * SET/COPY in transition ops), and final-ops code (~7 B/op for SET/COPY
     * in each accept state's final-ops block). The final-ops term dominates
     * for high-tag DFAs like lexer-veryl (268 states, 101 accept states,
     * ~352 final-ops per accept → 250 KB of bytecode, which blows the 65 KB
     * method limit if inlined).
     */
    private static int estimateInlinedBytes(Tdfa tdfa) {
        int[] sm = tdfa.stateMeta(), sb = tdfa.stateBase(), rg = tdfa.ranges(), op = tdfa.ops();
        int[] sfo = tdfa.stateFinalOpsOff();
        int total = 0;
        for (int s = 0; s < tdfa.stateCount(); s++) {
            int meta = sm[s];
            int base = sb[s], cnt = (meta >>> 1) & 0xFFFF;
            total += 60; // per-state fixed overhead (label, dead-state, mask check, etc.)
            for (int i = 0; i < cnt; i++) {
                int o = (base + i) * 5;
                if (rg[o + 2] < 0) {
                    continue;
                }
                total += 25; // range check + transition setup
                int opsOff = rg[o + 3];
                if (opsOff != 0) {
                    int j = opsOff;
                    while (j < op.length && op[j] != Tdfa.OP_END) {
                        // appends emit an INVOKESTATIC helper call (~2x a
                        // plain store op)
                        total += op[j] == Tdfa.OP_APPEND_POS ? 15 : 7;
                        j += 3;
                    }
                }
            }
            // Final-ops per accept state
            if (sfo[s] != 0) {
                int j = sfo[s], ops = 0;
                while (j < op.length && op[j] != Tdfa.OP_END) {
                    ops += op[j] == Tdfa.OP_APPEND_POS ? 15 : 7;
                    j += 3;
                }
                total += ops;
            }
        }
        return total;
    }

    /**
     * Byte-cost estimate for the emitted {@code phiMasked} method under
     * INLINED mode — the method the leaf-only estimate never covered. Each
     * accepting state costs a LOOKUPSWITCH key plus a 64-entry TABLESWITCH,
     * then one ops block per <em>distinct</em> cell (dedup parity with
     * genPhiMasked). This is a silent perf cliff: a
     * DFA with many distinct per-mask final-ops cells can push phiMasked
     * past the JVM's 65 KB method cap, MethodTooLargeException then kills
     * the whole engine emission, and PatternCompiler degrades the pattern
     * to the shared interpreter with only an observer note. Counting it
     * here sends such DFAs to DELEGATE mode instead — correct bytecode,
     * and the fastest tier that actually fits (an over-cap emission is a
     * hard engine-emission failure, not something to route around).
     *
     * <p>{@code phi} (the non-masked twin) re-emits each accept state's
     * single final-ops list, so its size is bounded by the final-ops term
     * already counted above — absorbed by the budget's 2x headroom.
     */
    private static int estimatePhiMaskedBytes(Tdfa tdfa) {
        int[] byMask = tdfa.stateFinalOpsByMask();
        if (byMask == null) {
            return 0;
        }
        int[] sm = tdfa.stateMeta(), op = tdfa.ops();
        Set<Integer> cells = new HashSet<>();
        int total = 16;
        int stride = tdfa.posFlagCells();
        for (int s = 0; s < sm.length; s++) {
            if ((sm[s] & 1) == 0) {
                continue;
            }
            cells.clear();
            for (int m = 0; m < stride; m++) {
                cells.add(byMask[s * stride + m]);
            }
            total += 340 + 4 * (stride - 64); // lookupswitch key + tableswitch + return glue
            for (int c : cells) {
                if (c <= 0) {
                    total += 4;
                    continue;
                } // dead or ops-less cell
                int j = c;
                while (j < op.length && op[j] != Tdfa.OP_END) {
                    total += 7;
                    j += 3;
                }
                total += 8;
            }
        }
        return total;
    }
}
