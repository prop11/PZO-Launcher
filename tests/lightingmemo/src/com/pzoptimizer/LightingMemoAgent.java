package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.List;

public final class LightingMemoAgent {
    static final List<String> TARGETS = List.of(LightingMemoPatch.JNI, LightingMemoPatch.RECORD,
        LightingMemoPatch.PLAYER, LightingMemoPatch.WORLD);
    static final String CELL = "zombie/iso/IsoCell";
    static int visionCalls, counterWrites, playerSites, batchedSites, worldSites;

    public static void premain(String args, Instrumentation instrumentation) {
        var engine = new PZOptimAgent.EngineTransformer(IncompatibleModGuard.clearance());
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] code) {
                if (CELL.equals(name)) return AsmSupport.transform(code, loader, "fixture square grid", node -> {
                    var method = AsmSupport.findMethod(node, "getGridSquare", "(III)Lzombie/iso/IsoGridSquare;");
                    method.instructions.clear();
                    method.tryCatchBlocks.clear();
                    if (method.localVariables != null) method.localVariables.clear();
                    for (int i = 1; i <= 3; i++) method.instructions.add(new VarInsnNode(Opcodes.ILOAD, i));
                    method.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/LightingMemoCheck",
                        "square", "(III)Lzombie/iso/IsoGridSquare;", false));
                    method.instructions.add(new InsnNode(Opcodes.ARETURN));
                    return true;
                });
                if (name == null || !TARGETS.contains(name)) return null;
                byte[] patched = engine.transform(loader, name, type, domain, code);
                if (patched == null) return null;
                var node = new ClassNode();
                new ClassReader(patched).accept(node, 0);
                for (var method : node.methods) for (var i : method.instructions) {
                    if (!(i instanceof MethodInsnNode call)) continue;
                    if (call.owner.equals("com/pzoptimizer/LightMemo") && call.name.equals("vision")) visionCalls++;
                    if (!call.owner.equals("com/pzoptimizer/SightMemo")) continue;
                    if (call.name.equals("storeCounter")) counterWrites++;
                    if (call.name.startsWith("could") || call.name.startsWith("can")) {
                        if (name.equals(LightingMemoPatch.PLAYER)) playerSites++;
                        if (call.name.endsWith("AfterBatch")) batchedSites++;
                        if (name.equals(LightingMemoPatch.WORLD)) worldSites++;
                    }
                }
                if (!name.equals(LightingMemoPatch.JNI)) return patched;
                return AsmSupport.transform(patched, loader, "fixture lighting shutdown", n -> {
                    var method = AsmSupport.findMethod(n, "destroy", "()V");
                    method.access &= ~Opcodes.ACC_NATIVE;
                    method.instructions.add(new InsnNode(Opcodes.RETURN));
                    return true;
                });
            }
        });
    }
}
