package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL45C;
import zombie.core.Core;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

public final class TextureFilterCache {
    private static final String OWNER = "com/pzoptimizer/TextureFilterCache";
    private static final String STATE = "pzo$sentFilters";
    private static final String WRITE = "pzo$writeFilter";
    // GL parameter changes are issued on the render context.
    private static int epoch = 1;

    private TextureFilterCache() {}

    public static void glTexParameteri(int target, int name, int value) {
        GL11C.glTexParameteri(target, name, value);
        if (isFilter(name)) epoch++;
    }

    public static void glTextureParameteri(int texture, int name, int value) {
        GL45C.glTextureParameteri(texture, name, value);
        if (isFilter(name)) epoch++;
    }

    private static boolean isFilter(int name) {
        return name == GL11C.GL_TEXTURE_MIN_FILTER || name == GL11C.GL_TEXTURE_MAG_FILTER;
    }

    public static long begin(TextureID texture, long state) {
        var offscreen = Core.getInstance().getOffscreenBuffer();
        if (offscreen != null && offscreen.getTexture() instanceof Texture target && target.getTextureId() == texture) {
            return -1;
        }
        if ("loaded".equals(Extensions.pzoeStatus()) || JavaModLoader.hasLoadedExternalCode()
                || ZombieBuddyCompat.hasActiveExternalPatches()) return -1;
        return state == -1 ? 0 : state;
    }

    public static long write(long state, int target, int name, int value) {
        if (state == -1 || target != GL11C.GL_TEXTURE_2D || !isFilter(name) || value <= 0 || value > 0xffff) {
            GL11C.glTexParameteri(target, name, value);
            return state;
        }
        int shift = name == GL11C.GL_TEXTURE_MIN_FILTER ? 0 : 16;
        int saved = (int) (state >>> 32) == epoch ? (int) state : 0;
        if (((saved >>> shift) & 0xffff) != value) {
            GL11C.glTexParameteri(target, name, value);
            saved = (saved & ~(0xffff << shift)) | (value << shift);
        }
        return ((long) epoch << 32) | Integer.toUnsignedLong(saved);
    }

    static boolean patch(ClassNode node) {
        var filtering = AsmSupport.findMethod(node, "assignFilteringFlags", "()V");
        var generate = AsmSupport.findMethod(node, "generateHwId", "(Z)V");
        if (filtering == null || generate == null) return false;

        // The stock method takes its own GL bind and computes every debug and zoom override.
        int calls = 0;
        int locals = filtering.maxLocals;
        for (var insn = filtering.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
                    || !call.owner.startsWith("org/lwjgl/opengl/GL") || !call.name.equals("glTexParameteri")
                    || !call.desc.equals("(III)V")) continue;
            var args = new InsnList();
            for (int i = 2; i >= 0; i--) args.add(new VarInsnNode(Opcodes.ISTORE, locals + i));
            args.add(new VarInsnNode(Opcodes.ALOAD, 0));
            for (int i = 0; i < 3; i++) args.add(new VarInsnNode(Opcodes.ILOAD, locals + i));
            filtering.instructions.insertBefore(call, args);
            call.setOpcode(Opcodes.INVOKESPECIAL);
            call.owner = node.name;
            call.name = WRITE;
            calls++;
        }
        if (calls != 14) return false;
        filtering.maxLocals += 3;

        node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE | Opcodes.ACC_TRANSIENT, STATE, "J", null, null));
        var start = new InsnList();
        start.add(new VarInsnNode(Opcodes.ALOAD, 0));
        start.add(new InsnNode(Opcodes.DUP));
        start.add(new InsnNode(Opcodes.DUP));
        start.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, STATE, "J"));
        start.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "begin",
            "(Lzombie/core/textures/TextureID;J)J", false));
        start.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, STATE, "J"));
        filtering.instructions.insert(start);

        var clear = new InsnList();
        clear.add(new VarInsnNode(Opcodes.ALOAD, 0));
        clear.add(new InsnNode(Opcodes.LCONST_0));
        clear.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, STATE, "J"));
        generate.instructions.insert(clear);

        var writer = new MethodNode(Opcodes.ACC_PRIVATE, WRITE, "(III)V", null, null);
        var body = writer.instructions;
        body.add(new VarInsnNode(Opcodes.ALOAD, 0));
        body.add(new InsnNode(Opcodes.DUP));
        body.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, STATE, "J"));
        for (int i = 1; i <= 3; i++) body.add(new VarInsnNode(Opcodes.ILOAD, i));
        body.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "write", "(JIII)J", false));
        body.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, STATE, "J"));
        body.add(new InsnNode(Opcodes.RETURN));
        node.methods.add(writer);
        return true;
    }
}
