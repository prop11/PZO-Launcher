package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import java.util.ArrayList;
import java.util.List;

/**
 * VertexBufferObject.setModelViewProjection(ShaderProgram) runs before nearly every batch the render thread sends and
 * checks the camera matrices against the ones the program last got with joml's Matrix4f.equals, about 17 ns a matrix on
 * the game's Java. Both equals calls go to MatrixCheck.same (JVM_MatrixCheck). Only those two calls change; if the
 * method doesn't have exactly two, it stays stock. No game type is named here.
 */
final class ModelViewCheckPatch {

    static final String OWNER = "zombie/core/skinnedmodel/model/VertexBufferObject";
    static volatile boolean applied;

    private ModelViewCheckPatch() {}

    static boolean patch(ClassNode node) {
        if (!OWNER.equals(node.name)) return false;
        for (MethodNode m : node.methods) {
            if (!m.name.equals("setModelViewProjection") || !m.desc.equals("(Lzombie/core/opengl/ShaderProgram;)V")) continue;
            List<MethodInsnNode> calls = new ArrayList<>();
            for (AbstractInsnNode n : m.instructions) {
                if (n instanceof MethodInsnNode c && c.getOpcode() == Opcodes.INVOKEVIRTUAL && c.owner.equals("org/joml/Matrix4f")
                        && c.name.equals("equals") && c.desc.equals("(Ljava/lang/Object;)Z")) {
                    calls.add(c);
                }
            }
            if (calls.size() != 2) return false;
            for (MethodInsnNode c : calls) {
                m.instructions.set(c, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/MatrixCheck", "same",
                    "(Lorg/joml/Matrix4f;Ljava/lang/Object;)Z", false));
            }
            applied = true;
            return true;
        }
        return false;
    }
}
