package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.Type;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Patches the cell the way PZOptimAgent does, then swaps the draws themselves for a log. */
public final class TilePassAgent {
    static final String CELL = "zombie/iso/fboRenderChunk/FBORenderCell";
    static volatile boolean patched;
    static volatile boolean handoffPatched;

    public static void premain(String args, Instrumentation inst) {
        boolean sort = !"nosort".equals(args);
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] bytes) {
                if ("zombie/core/SpriteRenderer".equals(name)) {
                    return AsmSupport.transform(bytes, loader, "test SpriteRenderer", n -> log(n, "drawGeneric", "flush"));
                }
                if ("zombie/iso/IsoChunkMap".equals(name)) {
                    byte[] edited = AsmSupport.transform(bytes, loader, "test chunk handoff", GameThreadPatches::patchChunkMap);
                    if (edited != null) {
                        var node = new ClassNode();
                        new ClassReader(edited).accept(node, 0);
                        var update = AsmSupport.findMethod(node, "updateInternal", "()V");
                        for (var i : update.instructions) {
                            if (i instanceof MethodInsnNode call && call.owner.equals("com/pzoptimizer/GameThreadPatches")
                                    && call.name.equals("measuredChunkHandoff")) handoffPatched = true;
                        }
                    }
                    return edited;
                }
                if (DrawPlanPatch.SQUARE.equals(name) || DrawPlanPatch.SPRITE.equals(name)) {
                    byte[] water = DrawPlanPatch.transform(name, bytes, bytes, loader);
                    if (water == null) throw new AssertionError("DrawPlan water patch refused " + name);
                    return water;
                }
                if (!CELL.equals(name)) return null;
                byte[] plan = DrawPlanPatch.transform(name, bytes, bytes, loader);
                if (plan == null) return null;
                return AsmSupport.transform(plan, loader, "test FBORenderCell", n -> {
                    if (sort && !TranslucentSortPatch.patch(n)) return false;
                    patched = true;
                    return log(n, "renderTranslucent", "object") & log(n, "renderWorldInventoryObjects", "items");
                });
            }
        });
    }

    private static boolean log(ClassNode node, String method, String to) {
        int done = 0;
        for (MethodNode m : node.methods) {
            if (!m.name.equals(method) || method.equals("renderTranslucent")
                    && !m.desc.equals("(Lzombie/iso/IsoObject;)V")) continue;
            var stub = new InsnList();
            m.instructions.clear();
            m.tryCatchBlocks.clear();
            if (m.localVariables != null) m.localVariables.clear();
            int slot = 1;
            for (Type t : Type.getArgumentTypes(m.desc)) {
                stub.add(new VarInsnNode(t.getOpcode(Opcodes.ILOAD), slot));
                slot += t.getSize();
            }
            stub.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/TilePassCheck", to, m.desc, false));
            stub.add(new InsnNode(Type.getReturnType(m.desc).getOpcode(Opcodes.IRETURN)));
            m.instructions.insert(stub);
            done++;
        }
        return done == 1;
    }
}
