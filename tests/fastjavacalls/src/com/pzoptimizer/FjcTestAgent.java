package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Applies only the FastJavaCalls patches, the way PZOptimAgent does, so the check runs the real patched Kahlua. */
public final class FjcTestAgent {
    public static volatile int patched;
    // What Kahlua's MethodCaller.logException was handed; offline its own logging needs a running game
    public static final java.util.List<Throwable> logged = new java.util.ArrayList<>();

    public static void logged(Throwable t) {
        logged.add(t);
    }

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                if ("se/krka/kahlua/integration/expose/LuaJavaInvoker".equals(name)) {
                    byte[] out = AsmSupport.transform(bytes, loader, "test LuaJavaInvoker", FastJavaCallsPatch::patchInvoker);
                    if (out != null) patched++;
                    return out;
                }
                if ("se/krka/kahlua/integration/expose/MultiLuaJavaInvoker".equals(name)) {
                    // FJC_NOFIX: without the stock double-put fix, to see the check catch the bug
                    byte[] out = System.getenv("FJC_NOFIX") != null
                        ? AsmSupport.transform(bytes, loader, "test MultiLuaJavaInvoker", n -> FastJavaCallsPatch.hook(n, "multi"))
                        : AsmSupport.transform(bytes, loader, "test MultiLuaJavaInvoker", FastJavaCallsPatch::patchMulti);
                    if (out != null) patched++;
                    return out;
                }
                if ("se/krka/kahlua/j2se/KahluaTableImpl".equals(name)) {
                    // PZO's own rawget patch too, as in game
                    byte[] out = AsmSupport.transform(bytes, loader, "test KahluaTableImpl",
                        n -> GameThreadPatches.patchKahluaTable(n) & LuaLookupPatch.patchTable(n));
                    if (out != null) patched++;
                    return out;
                }
                if ("se/krka/kahlua/vm/KahluaThread".equals(name)) {
                    byte[] out = AsmSupport.transform(bytes, loader, "test KahluaThread", LuaLookupPatch::patchThread);
                    if (out != null) patched++;
                    return out;
                }
                if ("zombie/core/logger/ExceptionLogger".equals(name)) {
                    // Kahlua's error path logs through this too; offline it would throw while building a Lua trace
                    return AsmSupport.transform(bytes, loader, "test ExceptionLogger", node -> {
                        MethodNode m = AsmSupport.findMethod(node, "logException", "(Ljava/lang/Throwable;)V");
                        if (m == null) return false;
                        InsnList body = new InsnList();
                        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        body.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/FjcTestAgent", "logged",
                            "(Ljava/lang/Throwable;)V", false));
                        body.add(new InsnNode(Opcodes.RETURN));
                        m.instructions.insert(body);
                        return true;
                    });
                }
                if ("se/krka/kahlua/integration/expose/caller/MethodCaller".equals(name)) {
                    return AsmSupport.transform(bytes, loader, "test MethodCaller log", node -> {
                        MethodNode m = AsmSupport.findMethod(node, "logException", "(Ljava/lang/Throwable;)V");
                        if (m == null) return false;
                        InsnList body = new InsnList();
                        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
                        body.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/FjcTestAgent", "logged",
                            "(Ljava/lang/Throwable;)V", false));
                        body.add(new InsnNode(Opcodes.RETURN));
                        m.instructions.insert(body);
                        return true;
                    });
                }
                return null;
            }
        });
    }
}
