package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Faster scanline reconstruction and palette expansion for the PNG loader. */
public final class AssetPixelDecode {
    private static final String OWNER = "com/pzoptimizer/AssetPixelDecode";

    private AssetPixelDecode() {}

    public static void paethRgba(byte[] row, byte[] above) {
        for (int i = 1; i <= 4; i++) row[i] += above[i];
        for (int i = 5; i < row.length; i += 4) {
            reconstruct(row, above, i);
            reconstruct(row, above, i + 1);
            reconstruct(row, above, i + 2);
            reconstruct(row, above, i + 3);
        }
    }

    private static void reconstruct(byte[] row, byte[] above, int i) {
        int left = row[i - 4] & 255;
        int up = above[i] & 255;
        int diagonal = above[i - 4] & 255;
        int fromLeft = up - diagonal;
        int fromUp = left - diagonal;
        int dl = Math.abs(fromLeft);
        int du = Math.abs(fromUp);
        int dd = Math.abs(fromLeft + fromUp);
        row[i] += dl <= du && dl <= dd ? left : du <= dd ? up : diagonal;
    }

    public static int[] packPalette(ByteBuffer out, byte[] rgb, byte[] alpha) {
        boolean bigEndian = out.order() == ByteOrder.BIG_ENDIAN;
        int[] packed = new int[rgb.length / 3];
        for (int index = 0; index < packed.length; index++) {
            int base = index * 3;
            int opacity = alpha == null ? 255 : alpha[index] & 255;
            int rgba = (rgb[base] & 255) << 24 | (rgb[base + 1] & 255) << 16
                | (rgb[base + 2] & 255) << 8 | opacity;
            packed[index] = bigEndian ? rgba : Integer.reverseBytes(rgba);
        }
        return packed;
    }

    public static boolean copyPalette(ByteBuffer out, byte[] row, int[] packed) {
        if (row.length - 1 > out.remaining() / 4) return false;
        for (int i = 1; i < row.length; i++) out.putInt(packed[row[i] & 255]);
        return true;
    }

    static boolean patchPng(ClassNode node) {
        MethodNode paeth = AsmSupport.findMethod(node, "unfilterPaeth", "([B[B)V");
        boolean filtered = paeth != null && hasField(node, "bytesPerPixel", "I") && !callsHelper(paeth);
        if (filtered) patchPaeth(node, paeth);
        return patchPalette(node) || filtered;
    }

    private static void patchPaeth(ClassNode node, MethodNode paeth) {
        InsnList filter = new InsnList();
        LabelNode stockFilter = new LabelNode();
        field(filter, node, "bytesPerPixel", "I");
        filter.add(new InsnNode(Opcodes.ICONST_4));
        filter.add(new JumpInsnNode(Opcodes.IF_ICMPNE, stockFilter));
        filter.add(new VarInsnNode(Opcodes.ALOAD, 1));
        filter.add(new VarInsnNode(Opcodes.ALOAD, 2));
        filter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "paethRgba", "([B[B)V", false));
        filter.add(new InsnNode(Opcodes.RETURN));
        filter.add(stockFilter);
        paeth.instructions.insert(filter);
    }

    private static boolean patchPalette(ClassNode node) {
        MethodNode decode = AsmSupport.findMethod(node, "decode", "(Ljava/nio/ByteBuffer;IILzombie/core/textures/PNGDecoder$Format;I)V");
        if (decode == null || !hasField(node, "palette", "[B") || !hasField(node, "paletteA", "[B")
            || callsHelper(decode)) return false;
        for (AbstractInsnNode insn : decode.instructions) {
            if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(node.name)
                || !call.name.equals("copyPALtoRGBA") || !call.desc.equals("(Ljava/nio/ByteBuffer;[B)V")
                || !(call.getPrevious() instanceof VarInsnNode row) || row.getOpcode() != Opcodes.ALOAD
                || !(row.getPrevious() instanceof VarInsnNode out) || out.getOpcode() != Opcodes.ALOAD || out.var != 1
                || !(out.getPrevious() instanceof VarInsnNode self) || self.getOpcode() != Opcodes.ALOAD || self.var != 0) continue;

            int table = decode.maxLocals++;
            InsnList init = new InsnList();
            init.add(new InsnNode(Opcodes.ACONST_NULL));
            init.add(new VarInsnNode(Opcodes.ASTORE, table));
            decode.instructions.insert(init);

            LabelNode ready = new LabelNode(), stock = new LabelNode(), done = new LabelNode();
            InsnList copy = new InsnList();
            copy.add(new VarInsnNode(Opcodes.ALOAD, table));
            copy.add(new JumpInsnNode(Opcodes.IFNONNULL, ready));
            copy.add(new VarInsnNode(Opcodes.ALOAD, out.var));
            field(copy, node, "palette", "[B");
            field(copy, node, "paletteA", "[B");
            copy.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "packPalette", "(Ljava/nio/ByteBuffer;[B[B)[I", false));
            copy.add(new VarInsnNode(Opcodes.ASTORE, table));
            copy.add(ready);
            copy.add(new VarInsnNode(Opcodes.ALOAD, out.var));
            copy.add(new VarInsnNode(Opcodes.ALOAD, row.var));
            copy.add(new VarInsnNode(Opcodes.ALOAD, table));
            copy.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "copyPalette", "(Ljava/nio/ByteBuffer;[B[I)Z", false));
            copy.add(new JumpInsnNode(Opcodes.IFEQ, stock));
            copy.add(new JumpInsnNode(Opcodes.GOTO, done));
            copy.add(stock);
            decode.instructions.insertBefore(self, copy);
            decode.instructions.insert(call, done);
            return true;
        }
        return false;
    }

    private static boolean hasField(ClassNode node, String name, String desc) {
        return node.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(desc));
    }

    private static boolean callsHelper(MethodNode method) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(OWNER)) return true;
        }
        return false;
    }

    private static void field(InsnList list, ClassNode node, String name, String desc) {
        list.add(new VarInsnNode(Opcodes.ALOAD, 0));
        list.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, name, desc));
    }
}
