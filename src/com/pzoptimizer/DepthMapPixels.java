package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.nio.ByteBuffer;

public final class DepthMapPixels {
    private static final ThreadLocal<byte[]> ROW = ThreadLocal.withInitial(() -> new byte[0]);

    private DepthMapPixels() {}

    public static boolean read(float[] depths, ByteBuffer pixels, int stride, int left, int top, int width, int height) {
        int rowBytes = width * 4;
        byte[] row = ROW.get();
        if (row.length < rowBytes) {
            row = new byte[rowBytes];
            ROW.set(row);
        }
        boolean empty = true;
        for (int y = 0; y < height; y++) {
            pixels.get((top + y) * stride + left * 4, row, 0, rowBytes);
            int output = y * width;
            for (int x = 0, offset = 0; x < width; x++, offset += 4) {
                boolean transparent = row[offset + 3] == 0;
                depths[output + x] = transparent ? -1.0f : (row[offset + 2] & 255) / 255.0f;
                empty &= transparent;
            }
        }
        return empty;
    }

    static boolean patch(ClassNode node) {
        var load = AsmSupport.findMethod(node, "load", "([FLjava/nio/ByteBuffer;III)V");
        if (load == null) return false;

        LabelNode afterRows = null;
        for (var insn : load.instructions) {
            if (insn instanceof JumpInsnNode branch && branch.getOpcode() == Opcodes.IF_ICMPGE) {
                afterRows = branch.label;
                break;
            }
        }
        if (afterRows == null) return false;
        var next = afterRows.getNext();
        while (next != null && next.getOpcode() < 0) next = next.getNext();
        if (!(next instanceof VarInsnNode self) || self.getOpcode() != Opcodes.ALOAD || self.var != 0
                || !(next.getNext() instanceof FieldInsnNode empty) || empty.getOpcode() != Opcodes.GETFIELD
                || !empty.owner.equals(node.name) || !empty.name.equals("empty") || !empty.desc.equals("Z")) return false;

        var bulk = new InsnList();
        bulk.add(new VarInsnNode(Opcodes.ALOAD, 0));
        bulk.add(new VarInsnNode(Opcodes.ALOAD, 1));
        bulk.add(new VarInsnNode(Opcodes.ALOAD, 2));
        for (int argument = 3; argument <= 5; argument++) bulk.add(new VarInsnNode(Opcodes.ILOAD, argument));
        for (String dimension : new String[]{"width", "height"}) {
            bulk.add(new VarInsnNode(Opcodes.ALOAD, 0));
            bulk.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, dimension, "I"));
        }
        bulk.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/DepthMapPixels", "read",
            "([FLjava/nio/ByteBuffer;IIIII)Z", false));
        bulk.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, "empty", "Z"));
        bulk.add(new JumpInsnNode(Opcodes.GOTO, afterRows));
        load.instructions.insert(bulk);
        return true;
    }
}
