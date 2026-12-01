package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.util.ArrayList;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import zombie.core.ShaderHelper;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.opengl.VBORenderer;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;

/** Upload consecutive depth-atlas quads together, retaining their shader, depth uniforms and draw order. */
public final class AtlasSpriteBatch {
    static final String DRAWER = "zombie/core/skinnedmodel/DeadBodyAtlas$BodyTextureDepthDrawer";
    private static final String DRAWER_NAME = DRAWER.replace('/', '.');
    private static final String SELF = "com/pzoptimizer/AtlasSpriteBatch";
    private static final String DRAW = "zombie/core/textures/TextureDraw";
    private static boolean run, pending;
    private static int depthTexture;

    private AtlasSpriteBatch() {}

    private static boolean atlas(TextureDraw command) {
        return command.type == TextureDraw.Type.DrawModel && command.future == null && command.drawer != null
            && command.drawer.getClass().getName().equals(DRAWER_NAME);
    }

    public static void render(TextureDraw command, ArrayList<TextureDraw> commands, int index) {
        if (!atlas(command)) {
            finish();
            command.run();
            return;
        }
        boolean next = index + 1 < commands.size() && atlas(commands.get(index + 1));
        if (!run && (!next || ViewpointStanddownGovernor.isOwnViewActive())) {
            command.run();
            return;
        }
        run = true;
        boolean complete = false;
        try {
            command.run();
            complete = true;
        } finally {
            if (!complete || !next) finish();
        }
    }

    public static void bindDepth(int target, int texture) {
        if (pending && depthTexture != texture) {
            VBORenderer.getInstance().flush();
            pending = false;
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
        }
        depthTexture = texture;
        GL11.glBindTexture(target, texture);
    }

    public static boolean hold() {
        if (!run) return false;
        pending = true;
        return true;
    }

    private static void finish() {
        run = false;
        if (!pending) return;
        pending = false;
        try {
            VBORenderer.getInstance().flush();
        } finally {
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
            GL11.glDisable(GL11.GL_TEXTURE_2D);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            ShaderHelper.glUseProgramObjectARB(0);
            Texture.lastTextureID = -1;
            SpriteRenderer.ringBuffer.restoreBoundTextures = true;
            GLStateRenderThread.restore();
        }
    }

    static boolean patchRun(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, "render", "()V");
        if (method == null) return false;
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals(DRAW)
                || !call.name.equals("run") || !call.desc.equals("()V")
                || !(call.getPrevious() instanceof TypeInsnNode cast) || !cast.desc.equals(DRAW)
                || !(cast.getPrevious() instanceof MethodInsnNode get) || !get.owner.equals("java/util/ArrayList")
                || !get.name.equals("get") || !(get.getPrevious() instanceof VarInsnNode index)
                || index.getOpcode() != Opcodes.ILOAD || !(index.getPrevious() instanceof FieldInsnNode ops)
                || !ops.owner.equals(node.name) || !ops.name.equals("ops") || !ops.desc.equals("Ljava/util/ArrayList;")) continue;
            InsnList arguments = new InsnList();
            arguments.add(new VarInsnNode(Opcodes.ALOAD, 0));
            arguments.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, ops.name, ops.desc));
            arguments.add(new VarInsnNode(Opcodes.ILOAD, index.var));
            method.instructions.insertBefore(call, arguments);
            method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "render",
                "(L" + DRAW + ";Ljava/util/ArrayList;I)V", false));
            return true;
        }
        return false;
    }

    static boolean patchDrawer(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, "render", "()V");
        if (method == null) return false;
        MethodInsnNode bind = null, end = null;
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (bind == null && call.owner.equals("org/lwjgl/opengl/GL11") && call.name.equals("glBindTexture")
                && call.desc.equals("(II)V")) bind = call;
            if (call.owner.equals("zombie/core/opengl/VBORenderer") && call.name.equals("endRun")
                && call.desc.equals("()V")) end = call;
        }
        if (bind == null || end == null) return false;
        bind.owner = SELF;
        bind.name = "bindDepth";
        LabelNode stock = new LabelNode();
        InsnList defer = new InsnList();
        defer.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "hold", "()Z", false));
        defer.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        defer.add(new InsnNode(Opcodes.RETURN));
        defer.add(stock);
        method.instructions.insert(end, defer);
        return true;
    }
}
