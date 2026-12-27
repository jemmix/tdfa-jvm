package io.github.jemmix.tdfa.asm;

import io.github.jemmix.tdfa.core.compile.TDFAPattern;
import io.github.jemmix.tdfa.core.engine.RegexEngine;
import io.github.jemmix.tdfa.core.engine.WholeEngine;
import io.github.jemmix.tdfa.core.tnfa.Semantics;
import io.github.jemmix.tdfa.core.unicode.UnicodeDataProvider;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.reflect.Constructor;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The facade mint — the one codegen step a facade performs, written once
 * for every facade: for a machinery compile it mints a per-pattern subclass
 * of the machinery shell ({@code WrapNNN extends TDFAPattern}, or of the
 * emitted {@code Gen*Pattern}) that implements the facade's own
 * {@code Pattern} interface — a pure type tag: every method is inherited
 * from the machinery base, so the whole {@code matcher() → find() →
 * engine} chain is the emitted core pair's devirtualized ladder, untouched
 * — plus a copy-constructor (through the machinery getters) and a
 * {@code writeReplace} that hands serialization to the facade's
 * serialization proxy ({@code proxy.serialProxy(TDFAPattern)}, by name).
 *
 * <p>The mint knows two things: the facade's interface and proxy classes
 * (passed in — a facade owns those names) and the machinery's public
 * surface ({@code TDFAPattern}'s getters and the emitted shell's
 * constructor shape, discovered reflectively from the class itself). The
 * interpreter tier ({@code -Dtdfa.engine=VM}) hands out the bare machinery
 * class: the same shape is minted around it once per facade and the class
 * reused — that tier has no per-pattern classes to bind to.
 *
 * <p>Public-but-internal: the facades' plumbing — not shipped API.
 */
public final class ApiShells {

    private static final String TDFAPATTERN = "io/github/jemmix/tdfa/core/compile/TDFAPattern";

    private static final String ENGINE = "io/github/jemmix/tdfa/core/engine/RegexEngine";

    private static final String WHOLE = "io/github/jemmix/tdfa/core/engine/WholeEngine";

    private static final String PROV = "io/github/jemmix/tdfa/core/unicode/UnicodeDataProvider";

    private static final String SEM = "io/github/jemmix/tdfa/core/tnfa/Semantics";

    private static final AtomicLong SEQ = new AtomicLong();

    private static final Map<Class<?>, Constructor<?>> CARRIERS = new ConcurrentHashMap<>();

    private ApiShells() {
    }

    /**
     * Mint the API-typed pattern for a machinery compile: an emitted
     * subclass of {@code core}'s class implementing {@code api}, usable as
     * {@code api} by cast. Throws {@link IllegalStateException} if the
     * machinery shell's shape is not as this emitter expects (a bug, not a
     * shape to route around).
     */
    public static TDFAPattern mint(TDFAPattern core, Class<?> api, Class<?> proxy) {
        try {
            Class<?> base = core.getClass();
            if (base == TDFAPattern.class) {
                return (TDFAPattern) carrier(api, proxy).newInstance(core);
            }
            // The emitted shell's own engine field names the concrete type
            // its constructor's last parameter takes — read from the class
            // and verified against the declared constructor (the
            // mint↔machinery shape contract, checked loudly here).
            Class<?> engType = engField(base);
            checkCopyCtor(base, engType);
            Constructor<?> ctor = mintClass(base, engType, api, proxy).getDeclaredConstructor(TDFAPattern.class);
            ctor.setAccessible(true);
            return (TDFAPattern) ctor.newInstance(core);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("facade shell mint failed", e);
        }
    }

    /** Shape check — the copy-ctor emission relies on this exact super-constructor existing on the machinery shell. */
    private static void checkCopyCtor(Class<?> base, Class<?> engType) throws NoSuchMethodException {
        try {
            Constructor<?> superCtor = base.getDeclaredConstructor(String.class, int.class, int.class,
                RegexEngine.class, WholeEngine.class, UnicodeDataProvider.class, Semantics.class, engType);
            superCtor.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                "machinery shell " + base.getName() + " does not declare the expected copy-constructor shape", e);
        }
    }

    /** The interpreter-tier carrier constructor, minted once per facade. */
    private static Constructor<?> carrier(Class<?> api, Class<?> proxy) throws NoSuchMethodException {
        Constructor<?> ctor = CARRIERS.get(api);
        if (ctor == null) {
            ctor = mintClass(TDFAPattern.class, null, api, proxy).getDeclaredConstructor(TDFAPattern.class);
            ctor.setAccessible(true);
            CARRIERS.put(api, ctor);
        }
        return ctor;
    }

    /** The emitted shell's concrete {@code eng} field type, or {@code null} if absent. */
    private static Class<?> engField(Class<?> base) {
        try {
            return base.getDeclaredField("eng").getType();
        } catch (NoSuchFieldException e) {
            return null;
        }
    }

    /**
     * Emit {@code WrapNNN extends <base> implements <api>} with the
     * copy-constructor and the serialization hook.
     */
    private static Class<?> mintClass(Class<?> base, Class<?> engType, Class<?> api, Class<?> proxy) {
        String baseInternal = base.getName().replace('.', '/');
        String engInternal = engType == null ? null : engType.getName().replace('.', '/');
        // The base's copy-constructor super call: the machinery's public
        // 7-getter run, plus the concrete engine (the emitted shell's own
        // constructor re-initializes its eng field from the last arg).
        String superDesc = "(Ljava/lang/String;IIL" + ENGINE + ";L" + WHOLE + ";L" + PROV + ";L" + SEM + ";"
            + (engType == null ? "" : "L" + engInternal + ";") + ")V";
        String owner = "io/github/jemmix/tdfa/gen/Wrap" + Long.toHexString(SEQ.incrementAndGet());

        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER, owner, null, baseInternal,
            new String[]{api.getName().replace('.', '/')});
        // public WrapNNN(TDFAPattern src) { super(src.pattern(), src.flags(),
        //     src.programSize(), src.engine(), src.wholeEngine(),
        //     src.unicodeProvider(), src.semantics(), (Eng) src.engine()); }
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(L" + TDFAPATTERN + ";)V", null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        copy(mv, "pattern", "()Ljava/lang/String;");
        copy(mv, "flags", "()I");
        copy(mv, "programSize", "()I");
        copy(mv, "engine", "()L" + ENGINE + ";");
        copy(mv, "wholeEngine", "()L" + WHOLE + ";");
        copy(mv, "unicodeProvider", "()L" + PROV + ";");
        copy(mv, "semantics", "()L" + SEM + ";");
        if (engType != null) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFAPATTERN, "engine", "()L" + ENGINE + ";", false);
            mv.visitTypeInsn(Opcodes.CHECKCAST, engInternal);
        }
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, baseInternal, "<init>", superDesc, false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        // public Object writeReplace() { return Proxy.serialProxy(this); }
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "writeReplace", "()Ljava/lang/Object;", null,
            new String[]{"java/io/ObjectStreamException"});
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, proxy.getName().replace('.', '/'), "serialProxy",
            "(L" + TDFAPATTERN + ";)Ljava/lang/Object;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        // Define in a child of the base's loader: the subclass must link
        // against the base (an emitted shell lives in its own child
        // loader) and, through delegation, the facade's types.
        return new Definer(base.getClassLoader()).define(owner.replace('/', '.'), cw.toByteArray());
    }

    /** load src; call the named machinery getter. */
    private static void copy(MethodVisitor mv, String name, String desc) {
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, TDFAPATTERN, name, desc, false);
    }

    /** Minimal defineClass exposure for the minted classes. */
    private static final class Definer extends ClassLoader {

        Definer(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }
    }
}
