package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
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

/**
 * Offline test agent: applies real DrawPlanPatch + ModDrawListsPatch and replaces
 * FBORenderCell.renderTranslucent(IsoObject) with TileReplayCheck.emitObject(IsoObject)
 * so real TextureDraws flow through SpriteRenderer without needing an OpenGL context.
 */
public final class TileReplayAgent {
    public static volatile boolean drawPlanPatched;
    public static volatile boolean modDrawPatched;

    public static void premain(String args, Instrumentation inst) {
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> cls, ProtectionDomain pd, byte[] bytes) {
                if (name == null) return null;
                if (name.equals("zombie/core/SpriteRenderer")) {
                    byte[] edited = AsmSupport.transform(bytes, loader, "test " + name, ModDrawListsPatch::patchRenderer);
                    if (edited != null) {
                        modDrawPatched = true;
                        return edited;
                    }
                    return null;
                }
                if (name.equals("zombie/core/sprite/SpriteRendererStates")) {
                    byte[] edited = AsmSupport.transform(bytes, loader, "test " + name, ModDrawListsPatch::patchStates);
                    if (edited != null) {
                        modDrawPatched = true;
                        return edited;
                    }
                    return null;
                }
                if (name.equals(DrawPlanPatch.CELL)) {
                    byte[] edited = DrawPlanPatch.transform(name, bytes, bytes, loader);
                    if (edited == null) return null;
                    drawPlanPatched = true;
                    return AsmSupport.transform(edited, loader, "test FBORenderCell", n ->
                            stub(n, "renderTranslucent", "(Lzombie/iso/IsoObject;)V", "emitObject")
                            & stub(n, "isBlackedOutBuildingSquare", "(Lzombie/iso/IsoGridSquare;)Z", "isBlackedOut"));
                }
                return null;
            }
        });
    }

    private static boolean stub(ClassNode node, String method, String desc, String target) {
        int done = 0;
        for (MethodNode m : node.methods) {
            if (!m.name.equals(method) || !m.desc.equals(desc)) continue;
            var insns = new InsnList();
            m.instructions.clear();
            m.tryCatchBlocks.clear();
            if (m.localVariables != null) m.localVariables.clear();
            int slot = 1;
            for (Type t : Type.getArgumentTypes(m.desc)) {
                insns.add(new VarInsnNode(t.getOpcode(Opcodes.ILOAD), slot));
                slot += t.getSize();
            }
            insns.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/TileReplayCheck", target, m.desc, false));
            insns.add(new InsnNode(Type.getReturnType(m.desc).getOpcode(Opcodes.IRETURN)));
            m.instructions.insert(insns);
            done++;
        }
        return done == 1;
    }
}
