package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Label;
import com.pzoptimizer.shaded.asm.MethodVisitor;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.Type;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import se.krka.kahlua.converter.KahluaConverterManager;
import se.krka.kahlua.integration.expose.LuaJavaInvoker;
import se.krka.kahlua.integration.expose.MultiLuaJavaInvoker;
import se.krka.kahlua.vm.LuaCallFrame;

/**
 * Lua calling a Java method (zombie:getX(), square:getBuilding(), ...) goes through Kahlua's LuaJavaInvoker: a pooled
 * argument object, a converter lookup per argument, reflection, a pooled return object and a converter lookup for the
 * result. Overloaded names (MultiLuaJavaInvoker) also try each overload in turn. That is most of what mod Lua costs.
 *
 * Once a method has been called HOT times I generate a small class for it that reads the arguments off the Lua stack,
 * converts them and calls the method directly. It only takes calls it can make exactly like Kahlua: the same argument
 * count, a self of the exposed class, arguments that are already the parameter type (or nil for an object), or a Lua
 * number for an int/long/float/double parameter and a boolean for a boolean one. The result goes through the same
 * converter manager, and an exception from the method is logged by Kahlua's own logger and swallowed, as Kahlua does.
 * Anything else (varargs, ReturnValues methods, constructors, tables to convert, wrong arguments and the errors those
 * give) returns -1 and runs Kahlua's stock path. For an overloaded name the overload is picked by Kahlua's own two
 * matching passes first, so the same overload runs.
 */
public final class FastJavaCalls {
    public static volatile boolean active = true;

    /** Generated per method: the number of values pushed, or -1 for Kahlua's own path. */
    public interface Fn {
        int call(LuaCallFrame frame, int nArguments);
    }

    static final int HOT = 32;

    // Game thread only, read for the log line
    static long fastCalls, slowCalls, fastTried;
    static volatile int compiled, refused;

    private static final class State {
        int calls;
        boolean requested;
        volatile Fn fn;
    }

    // Kept out of static init: these touch Kahlua classes, and this class loads while they are being patched
    private static final class Fields {
        static final VarHandle FAST;
        static final Field CLAZZ, CALLER, MANAGER, PARAMS, HAS_SELF, RETURNS, VARARGS, METHOD, OWNER, CALLER_SELF;
        static final MethodHandle LOG;

        static {
            try {
                FAST = MethodHandles.privateLookupIn(LuaJavaInvoker.class, MethodHandles.lookup())
                    .findVarHandle(LuaJavaInvoker.class, "pzoFast", Object.class);
                CLAZZ = field(LuaJavaInvoker.class, "clazz");
                CALLER = field(LuaJavaInvoker.class, "caller");
                MANAGER = field(LuaJavaInvoker.class, "manager");
                PARAMS = field(LuaJavaInvoker.class, "parameterTypes");
                HAS_SELF = field(LuaJavaInvoker.class, "hasSelf");
                RETURNS = field(LuaJavaInvoker.class, "needsReturnValues");
                VARARGS = field(LuaJavaInvoker.class, "hasVarargs");
                Class<?> mc = se.krka.kahlua.integration.expose.caller.MethodCaller.class;
                METHOD = field(mc, "method");
                OWNER = field(mc, "owner");
                CALLER_SELF = field(mc, "hasSelf");
                LOG = MethodHandles.privateLookupIn(mc, MethodHandles.lookup())
                    .findStatic(mc, "logException", MethodType.methodType(void.class, Throwable.class));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Kahlua invoker fields not found", e);
            }
        }

        private static Field field(Class<?> c, String name) throws NoSuchFieldException {
            Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        }
    }

    private static volatile boolean broken;

    private static final ExecutorService builder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PZO-FastJavaCalls");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private FastJavaCalls() {}

    /** Start of LuaJavaInvoker.call(LuaCallFrame, int). */
    public static int single(Object invoker, LuaCallFrame frame, int nArguments) {
        if (!active || broken) return -1;
        return run((LuaJavaInvoker) invoker, frame, nArguments);
    }

    /** Start of MultiLuaJavaInvoker.call(LuaCallFrame, int). */
    public static int multi(Object multi, LuaCallFrame frame, int nArguments) {
        if (!active || broken) return -1;
        List<LuaJavaInvoker> invokers = ((MultiLuaJavaInvoker) multi).getInvokers();
        int size = invokers.size();
        // Kahlua's first two passes, which pick the overload whenever one matches
        for (int i = 0; i < size; i++) {
            LuaJavaInvoker invoker = invokers.get(i);
            if (invoker.matchesArgumentTypes(frame, nArguments)) return run(invoker, frame, nArguments);
        }
        for (int i = 0; i < size; i++) {
            LuaJavaInvoker invoker = invokers.get(i);
            if (invoker.matchesArgumentTypesOrPrimitives(frame, nArguments)) return run(invoker, frame, nArguments);
        }
        slowCalls++;
        return -1;
    }

    private static int run(LuaJavaInvoker invoker, LuaCallFrame frame, int nArguments) {
        State state;
        try {
            Object s = Fields.FAST.get(invoker);
            if (s instanceof State st) {
                state = st;
            } else {
                state = new State();
                Fields.FAST.set(invoker, state);
            }
        } catch (LinkageError | RuntimeException e) {
            // Nothing has run yet, so Kahlua's path takes this call
            standDown(e);
            return -1;
        }
        // Not caught: an exception out of the generated call is one Kahlua's own logger threw, and Lua sees it as stock
        Fn fn = state.fn;
        if (fn != null) {
            // Counts calls the generated code took, including ones whose exception Kahlua's logger passed on
            fastTried++;
            int pushed = fn.call(frame, nArguments);
            if (pushed >= 0) {
                fastCalls++;
                return pushed;
            }
            fastTried--;
        } else if (!state.requested && ++state.calls >= HOT) {
            state.requested = true;
            builder.execute(() -> {
                Fn built = build(invoker);
                if (built != null) state.fn = built;
            });
        }
        slowCalls++;
        return -1;
    }

    private static void standDown(Throwable t) {
        if (broken) return;
        broken = true;
        PZOLogger.warn("[FastJavaCalls] Stood down, Lua calls Java the stock way: " + t);
    }

    /** Called by generated code: Kahlua's own logger for an exception thrown by an exposed method. */
    public static void logException(Throwable t) throws Throwable {
        Fields.LOG.invokeExact(t);
    }

    public static String report() {
        return "compiled " + compiled + ", left to Kahlua " + refused + ", fast calls " + fastCalls + ", stock calls " + slowCalls;
    }

    // Generation

    private static final String FN = "com/pzoptimizer/FastJavaCalls$Fn";
    private static final String SELF = "com/pzoptimizer/FastJavaCalls";
    private static final String FRAME = "se/krka/kahlua/vm/LuaCallFrame";
    private static final String MANAGER = "se/krka/kahlua/converter/KahluaConverterManager";

    /** The generated caller, or null when the method has to stay on Kahlua's path. */
    static Fn build(LuaJavaInvoker invoker) {
        try {
            Fn fn = generate(invoker);
            if (fn != null) compiled++; else refused++;
            return fn;
        } catch (Throwable t) {
            refused++;
            return null;
        }
    }

    // Why the last generate() returned null; for the offline check
    static volatile String refusal;

    private static Fn refuse(String why) {
        refusal = why;
        return null;
    }

    /** For the offline check: waits until every queued build is done. */
    static void awaitBuilds() throws Exception {
        builder.submit(() -> {}).get();
    }

    static Fn generate(LuaJavaInvoker invoker) throws Throwable {
        if (!(Fields.CALLER.get(invoker) instanceof se.krka.kahlua.integration.expose.caller.MethodCaller caller)) return refuse("constructor");
        if ((boolean) Fields.RETURNS.get(invoker)) return refuse("ReturnValues");
        if ((boolean) Fields.VARARGS.get(invoker)) return refuse("varargs");
        Method method = (Method) Fields.METHOD.get(caller);
        Object owner = Fields.OWNER.get(caller);
        boolean hasSelf = (boolean) Fields.HAS_SELF.get(invoker);
        if (hasSelf != (boolean) Fields.CALLER_SELF.get(caller)) return refuse("self mismatch");
        Class<?> clazz = (Class<?>) Fields.CLAZZ.get(invoker);
        Class<?>[] params = (Class<?>[]) Fields.PARAMS.get(invoker);
        KahluaConverterManager manager = (KahluaConverterManager) Fields.MANAGER.get(invoker);
        if (method.isVarArgs() || !java.util.Arrays.equals(params, method.getParameterTypes())) return refuse("varargs");
        boolean isStatic = Modifier.isStatic(method.getModifiers());
        // MethodCaller: no self means the owner; an instance method on a null owner fails in reflection, left to Kahlua
        if (!hasSelf && !isStatic && owner == null) return refuse("no owner");
        if (hasSelf && isStatic) return refuse("static with self");
        if (!Modifier.isPublic(method.getModifiers())) return refuse("not public");

        MethodHandles.Lookup lookup = MethodHandles.lookup();
        Class<?> target = hasSelf ? clazz : isStatic ? method.getDeclaringClass() : method.getDeclaringClass();
        if (!usable(lookup, target) || (hasSelf && !usable(lookup, clazz))) return refuse("class not reachable");
        if (!hasSelf && !isStatic && !method.getDeclaringClass().isInstance(owner)) return refuse("owner type");
        for (Class<?> p : params) {
            if (p.isPrimitive() ? !(p == int.class || p == long.class || p == float.class || p == double.class || p == boolean.class)
                    : !usable(lookup, p)) return refuse(p.isPrimitive() ? p + " parameter" : "parameter class not reachable");
        }
        Class<?> ret = method.getReturnType();
        if (!ret.isPrimitive() && !usable(lookup, ret)) return refuse("return class not reachable");

        byte[] bytes = emit(method, clazz, target, hasSelf, isStatic, params, ret);
        Class<?> c = lookup.defineHiddenClass(bytes, true).lookupClass();
        return (Fn) c.getDeclaredConstructor(KahluaConverterManager.class, Object.class).newInstance(manager, owner);
    }

    // Public, exported, and the same class this loader resolves, so the generated code links to exactly it
    private static boolean usable(MethodHandles.Lookup lookup, Class<?> c) {
        while (c.isArray()) c = c.getComponentType();
        if (c.isPrimitive()) return true;
        if (!Modifier.isPublic(c.getModifiers())) return false;
        try {
            lookup.accessClass(c);
            return Class.forName(c.getName(), false, FastJavaCalls.class.getClassLoader()) == c;
        } catch (ReflectiveOperationException | LinkageError e) {
            return false;
        }
    }

    private static byte[] emit(Method method, Class<?> clazz, Class<?> target, boolean hasSelf, boolean isStatic,
                               Class<?>[] params, Class<?> ret) {
        // Every local is held as Object, so frames never merge game types and need no class loading
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            @Override protected String getCommonSuperClass(String a, String b) { return "java/lang/Object"; }
        };
        String name = SELF + "$Gen";
        cw.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER, name, null, "java/lang/Object", new String[] {FN});
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "m", "L" + MANAGER + ";", null, null).visitEnd();
        cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "owner", "Ljava/lang/Object;", null, null).visitEnd();

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(L" + MANAGER + ";Ljava/lang/Object;)V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 1);
        init.visitFieldInsn(Opcodes.PUTFIELD, name, "m", "L" + MANAGER + ";");
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitVarInsn(Opcodes.ALOAD, 2);
        init.visitFieldInsn(Opcodes.PUTFIELD, name, "owner", "Ljava/lang/Object;");
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "call", "(L" + FRAME + ";I)I", null, null);
        mv.visitCode();
        Label fallback = new Label();
        int self = hasSelf ? 1 : 0;
        int argCount = params.length + self;
        // locals: 0 this, 1 frame, 2 n, 3.. one Object per Lua argument, then pushed, result
        int firstArg = 3, pushed = firstArg + argCount, result = pushed + 1;
        mv.visitVarInsn(Opcodes.ILOAD, 2);
        push(mv, argCount);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, fallback);
        for (int i = 0; i < argCount; i++) {
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            push(mv, i);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "get", "(I)Ljava/lang/Object;", false);
            mv.visitVarInsn(Opcodes.ASTORE, firstArg + i);
            Class<?> want = i < self ? clazz : params[i - self];
            String check = want == int.class || want == long.class || want == float.class || want == double.class
                ? "java/lang/Double" : want == boolean.class ? "java/lang/Boolean" : Type.getInternalName(want);
            if (i < self || want.isPrimitive()) {
                // a self and a primitive both need a value of the type
                mv.visitVarInsn(Opcodes.ALOAD, firstArg + i);
                mv.visitTypeInsn(Opcodes.INSTANCEOF, check);
                mv.visitJumpInsn(Opcodes.IFEQ, fallback);
            } else if (want != Object.class) {
                Label ok = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, firstArg + i);
                mv.visitJumpInsn(Opcodes.IFNULL, ok);
                mv.visitVarInsn(Opcodes.ALOAD, firstArg + i);
                mv.visitTypeInsn(Opcodes.INSTANCEOF, check);
                mv.visitJumpInsn(Opcodes.IFEQ, fallback);
                mv.visitLabel(ok);
            }
        }
        push(mv, 0);
        mv.visitVarInsn(Opcodes.ISTORE, pushed);

        Label start = new Label(), end = new Label(), handler = new Label(), done = new Label();
        mv.visitTryCatchBlock(start, end, handler, "java/lang/Throwable");
        mv.visitLabel(start);
        String targetName = Type.getInternalName(target);
        if (hasSelf) {
            mv.visitVarInsn(Opcodes.ALOAD, firstArg);
            mv.visitTypeInsn(Opcodes.CHECKCAST, targetName);
        } else if (!isStatic) {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, SELF + "$Gen", "owner", "Ljava/lang/Object;");
            mv.visitTypeInsn(Opcodes.CHECKCAST, targetName);
        }
        for (int i = 0; i < params.length; i++) {
            Class<?> p = params[i];
            mv.visitVarInsn(Opcodes.ALOAD, firstArg + self + i);
            if (p == boolean.class) {
                mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Boolean");
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
            } else if (p.isPrimitive()) {
                // Kahlua's number converters: Double.intValue / longValue / floatValue, and the Double itself
                mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Double");
                String unbox = p == int.class ? "intValue" : p == long.class ? "longValue" : p == float.class ? "floatValue" : "doubleValue";
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Double", unbox, "()" + Type.getDescriptor(p), false);
            } else if (p != Object.class) {
                mv.visitTypeInsn(Opcodes.CHECKCAST, Type.getInternalName(p));
            }
        }
        String desc = Type.getMethodDescriptor(method);
        if (isStatic) {
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, targetName, method.getName(), desc, target.isInterface());
        } else if (target.isInterface()) {
            mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, targetName, method.getName(), desc, true);
        } else {
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, targetName, method.getName(), desc, false);
        }
        if (ret != void.class) {
            if (ret.isPrimitive()) box(mv, ret);
            mv.visitVarInsn(Opcodes.ASTORE, result);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, SELF + "$Gen", "m", "L" + MANAGER + ";");
            mv.visitVarInsn(Opcodes.ALOAD, result);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, MANAGER, "fromJavaToLua", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "push", "(Ljava/lang/Object;)I", false);
            mv.visitVarInsn(Opcodes.ISTORE, pushed);
        }
        mv.visitLabel(end);
        mv.visitJumpInsn(Opcodes.GOTO, done);
        mv.visitLabel(handler);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, SELF, "logException", "(Ljava/lang/Throwable;)V", false);
        mv.visitLabel(done);
        mv.visitVarInsn(Opcodes.ILOAD, pushed);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(fallback);
        push(mv, -1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    // What Method.invoke hands MethodCaller for a primitive result
    private static void box(MethodVisitor mv, Class<?> p) {
        String owner = Type.getInternalName(p == int.class ? Integer.class : p == long.class ? Long.class : p == float.class
            ? Float.class : p == double.class ? Double.class : p == boolean.class ? Boolean.class : p == short.class
            ? Short.class : p == byte.class ? Byte.class : Character.class);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "valueOf", "(" + Type.getDescriptor(p) + ")L" + owner + ";", false);
    }

    private static void push(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(Opcodes.ICONST_0 + v);
        else mv.visitIntInsn(Opcodes.BIPUSH, v);
    }
}
