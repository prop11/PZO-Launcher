package com.pzoptimizer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;
import zombie.core.Core;
import zombie.core.skinnedmodel.model.ModelInstanceRenderDataList;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;

/** Draw pooling and error containment in the character model pass. Runs last: it leaves the pass failed. */
final class PassProbe {
    static final class Broken extends zombie.core.textures.Texture {
        @Override public void bind() { throw new IllegalStateException("probe texture failure"); }
    }

    static void check(AhriOpaqueMeshRenderer renderer, int verts, int idx, OpaqueProbe.Image image, Matrix4f left)
            throws Exception {
        reuse(image, verts, idx, left);
        handout();
        clientState();
        containment(renderer, verts, idx, image, left);
        System.out.println("PASS: pooled draws reset skin and references, slot handouts stay distinct, "
            + "a failing draw disables the pass and restores GL state");
    }

    private static void reuse(OpaqueProbe.Image image, int verts, int idx, Matrix4f left) {
        var palette = MemoryUtil.memAllocFloat(32);
        try {
            var draw = new AhriOpaqueMeshRenderer.Draw();
            draw.skinStorage().set(32, 48, palette);
            fill(draw, image, verts, idx, left);
            draw.skin(draw.skinStorage());
            OpaqueProbe.require(draw.skin() != null && draw.skin().palette() == palette, "skin not attached");
            fill(draw, image, verts, idx, left);
            OpaqueProbe.require(draw.skin() == null, "set() kept the previous draw's skin");
            draw.skin(draw.skinStorage());
            draw.clear();
            OpaqueProbe.require(draw.texture() == null && draw.transform() == null && draw.renderData() == null
                && draw.skin() == null && draw.skinStorage().palette() == null, "clear() kept game references");
        } finally {
            MemoryUtil.memFree(palette);
        }
    }

    // The slot's client push waits for a stock draw, and the pop matches whatever happened
    private static void clientState() {
        int depth = GL11C.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH);
        AhriOpaqueModelPass.pushClient(-1);
        OpaqueProbe.require(GL11C.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH) == depth, "client state saved with nothing stock drawn");
        AhriOpaqueModelPass.popClient();
        OpaqueProbe.require(GL11C.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH) == depth, "client stack popped without a push");
        AhriOpaqueModelPass.pushClient(-1);
        // An empty slot without animation data is rejected, so the game's own loop draws next
        OpaqueProbe.require(!AhriOpaqueModelPass.render(new ModelSlotRenderData(), new ModelInstanceRenderDataList(), false),
            "empty slot claimed");
        OpaqueProbe.require(GL11C.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH) == depth + 1, "client state not saved for the stock loop");
        AhriOpaqueModelPass.popClient();
        OpaqueProbe.require(GL11C.glGetInteger(GL11.GL_CLIENT_ATTRIB_STACK_DEPTH) == depth, "client stack left pushed");
    }

    private static void handout() throws Exception {
        Method pooled = AhriOpaqueModelPass.class.getDeclaredMethod("pooled");
        pooled.setAccessible(true);
        Field handed = AhriOpaqueModelPass.class.getDeclaredField("handedOut");
        handed.setAccessible(true);
        handed.setInt(null, 0);
        Object first = pooled.invoke(null), second = pooled.invoke(null), third = pooled.invoke(null);
        OpaqueProbe.require(first != second && second != third && first != third, "one slot reused a pooled draw");
        handed.setInt(null, 0);
        OpaqueProbe.require(pooled.invoke(null) == first, "pool did not reuse draws across slots");
        handed.setInt(null, 0);
    }

    @SuppressWarnings("unchecked")
    private static void containment(AhriOpaqueMeshRenderer renderer, int verts, int idx, OpaqueProbe.Image image,
                                    Matrix4f left) throws Exception {
        Field rendererField = AhriOpaqueModelPass.class.getDeclaredField("renderer");
        rendererField.setAccessible(true);
        rendererField.set(null, renderer);
        Field pendingField = AhriOpaqueModelPass.class.getDeclaredField("pending");
        pendingField.setAccessible(true);
        var pending = (ArrayList<AhriOpaqueMeshRenderer.Draw>) pendingField.get(null);
        Field failedField = AhriOpaqueModelPass.class.getDeclaredField("failed");
        failedField.setAccessible(true);
        Method flush = AhriOpaqueModelPass.class.getDeclaredMethod("flush", Core.class, int.class, float.class,
            AhriPzoeModelProgram.class);
        flush.setAccessible(true);

        Core core = Core.getInstance();
        core.projectionMatrixStack.push(new Matrix4f());
        core.modelViewMatrixStack.push(new Matrix4f());
        int program = GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM);
        int array = GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING);
        boolean depth = GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST);
        try {
            var good = fill(new AhriOpaqueMeshRenderer.Draw(), image, verts, idx, left);
            var broken = fill(new AhriOpaqueMeshRenderer.Draw(), new Broken(), verts, idx, left);
            OpaqueProbe.require(errors().isEmpty(), "OpenGL error before the failure check");
            // Without a game frame the game's state cache is unprimed, so its restore() raises errors of its own here
            zombie.core.opengl.GLStateRenderThread.restore();
            var harness = errors();
            pending.add(good);
            pending.add(broken);
            // The game's slot saves and restores the attributes around the pass
            GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
            flush.invoke(null, core, 0, 1f, null);
            GL11.glPopAttrib();
            var afterFlush = errors();
            OpaqueProbe.require(failedField.getBoolean(null), "a throwing draw did not disable the pass");
            OpaqueProbe.require(pending.isEmpty(), "failed batch left draws queued");
            OpaqueProbe.require(GL11C.glGetInteger(GL20C.GL_CURRENT_PROGRAM) == zombie.core.SceneShaderStore.defaultShaderId,
                "default program not bound after failure");
            OpaqueProbe.require(GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == 0, "vertex array left bound after failure");
            OpaqueProbe.require(GL11C.glIsEnabled(GL11C.GL_DEPTH_TEST) == depth, "enable state not restored after failure");
            OpaqueProbe.require(!AhriOpaqueModelPass.render(new ModelSlotRenderData(), new ModelInstanceRenderDataList(), false),
                "failed pass still claimed a slot");
            OpaqueProbe.require(afterFlush.equals(harness), "OpenGL error after contained failure: " + afterFlush
                + " (harness restore alone: " + harness + ")");
        } finally {
            core.projectionMatrixStack.pop();
            core.modelViewMatrixStack.pop();
            rendererField.set(null, null);
        }
    }

    private static java.util.Set<Integer> errors() {
        var found = new java.util.TreeSet<Integer>();
        for (int e, guard = 0; (e = GL11C.glGetError()) != GL11C.GL_NO_ERROR && guard < 16; guard++) found.add(e);
        return found;
    }

    private static AhriOpaqueMeshRenderer.Draw fill(AhriOpaqueMeshRenderer.Draw draw, zombie.core.textures.Texture image,
                                                    int verts, int idx, Matrix4f left) {
        return draw.set(verts, idx, 3, 32, 0, 12, 24, image, left, 1, .35f, 0, 1, 1, 1, 1, 1, 1, 1, 1, null);
    }
}
