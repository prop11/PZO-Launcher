package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/** Bytecode side of SpriteQuadWriter, free of game types. */
final class SpriteQuadWriterPatch {
    private static final String RING = "zombie/core/SpriteRenderer$RingBuffer";
    private static final String ADD = "(Lzombie/core/textures/TextureDraw;Lzombie/core/textures/TextureDraw;Lzombie/core/Styles/Style;)V";

    private SpriteQuadWriterPatch() {}

    /**
     * RingBuffer.add: from "FloatBuffer floats = this.currentVertices" up to "this.indexCursor += 6", the writes become
     * SpriteQuadWriter.write(currentVertices, currentIndices, draw, newStyle, vertexCursor). Labels stay (the local
     * variable table points at them); the cursor and run updates after it are stock.
     */
    static boolean patch(ClassNode node) {
        return patch(node, "com/pzoptimizer/SpriteQuadWriter");
    }

    static byte[] transformAhri(byte[] bytes, ClassLoader loader) {
        var stock = new ClassNode();
        new ClassReader(bytes).accept(stock, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!"cac6b03340074175542f99a10d2d35fa297a36c4145b1d3e7cccfed9b6e3e4e5".equals(DrawPlanPatch.digest(stock, "add" + ADD))) {
            PZOLogger.info("[Ahri] Sprite packing differs from the supported build");
            return null;
        }
        return AsmSupport.transform(bytes, loader, "Ahri sprite packing", node -> patch(node, "com/pzoptimizer/AhriSpritePacker"));
    }

    private static boolean patch(ClassNode node, String writer) {
        MethodNode m = AsmSupport.findMethod(node, "add", ADD);
        if (m == null) return false;
        AbstractInsnNode start = null, end = null;
        int vertexReads = 0;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && f.owner.equals(RING)) {
                if (f.name.equals("currentVertices")) {
                    vertexReads++;
                    if (start == null && f.getPrevious() != null && f.getPrevious().getOpcode() == Opcodes.ALOAD
                            && ((VarInsnNode) f.getPrevious()).var == 0 && f.getNext() != null && f.getNext().getOpcode() == Opcodes.ASTORE) {
                        start = f.getPrevious();
                    }
                } else if (start != null && end == null && f.name.equals("indexCursor")) {
                    // "this.indexCursor += 6": ALOAD 0, DUP, GETFIELD indexCursor, BIPUSH 6
                    AbstractInsnNode dup = f.getPrevious(), self = dup == null ? null : dup.getPrevious();
                    AbstractInsnNode six = f.getNext();
                    if (dup != null && dup.getOpcode() == Opcodes.DUP && self != null && self.getOpcode() == Opcodes.ALOAD
                            && ((VarInsnNode) self).var == 0 && six instanceof IntInsnNode i && i.operand == 6) {
                        end = self;
                    }
                }
            }
        }
        if (start == null || end == null || vertexReads != 1) return false;
        // Anything jumping into the middle of the writes from outside them would lose its target
        java.util.Set<LabelNode> inside = new java.util.HashSet<>();
        for (AbstractInsnNode i = start; i != end; i = i.getNext()) if (i instanceof LabelNode l) inside.add(l);
        for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
            boolean in = false;
            for (AbstractInsnNode j = start; j != end; j = j.getNext()) if (j == i) { in = true; break; }
            if (in) continue;
            if (i instanceof JumpInsnNode j && inside.contains(j.label)) return false;
            if (i instanceof TableSwitchInsnNode || i instanceof LookupSwitchInsnNode) return false;
        }
        if (m.tryCatchBlocks != null && !m.tryCatchBlocks.isEmpty()) return false;

        for (AbstractInsnNode i = start, next; i != end; i = next) {
            next = i.getNext();
            if (!(i instanceof LabelNode) && !(i instanceof LineNumberNode)) m.instructions.remove(i);
        }
        InsnList call = new InsnList();
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "currentVertices", "Ljava/nio/FloatBuffer;"));
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "currentIndices", "Ljava/nio/ShortBuffer;"));
        call.add(new VarInsnNode(Opcodes.ALOAD, 1));
        call.add(new VarInsnNode(Opcodes.ALOAD, 3));
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new FieldInsnNode(Opcodes.GETFIELD, RING, "vertexCursor", "I"));
        call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, writer, "write",
            "(Ljava/nio/FloatBuffer;Ljava/nio/ShortBuffer;Lzombie/core/textures/TextureDraw;Lzombie/core/Styles/Style;I)V", false));
        m.instructions.insertBefore(end, call);
        return true;
    }
}
