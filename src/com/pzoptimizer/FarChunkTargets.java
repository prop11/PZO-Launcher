package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import zombie.core.Core;
import zombie.debug.DebugOptions;
import zombie.iso.IsoChunk;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;

/** Half-size color and depth for new wide-zoom chunk bakes. Projection and world dimensions stay nominal. */
public final class FarChunkTargets {
    private static final String SELF = "com/pzoptimizer/FarChunkTargets";
    private static final String CHUNK = "zombie/iso/fboRenderChunk/FBORenderChunk";
    private static final String MANAGER = CHUNK + "Manager";
    private static final String ALLOC = "(Lzombie/iso/IsoChunk;II)L" + CHUNK + ";";
    private static final ThreadLocal<Boolean> reduceAllocation = ThreadLocal.withInitial(() -> false);
    private static final Set<FBORenderChunk> halfTargets =
        Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    static volatile boolean managerReady, chunkReady;
    private static final float[] priorBias = new float[4];
    private static boolean biasChanged;

    private FarChunkTargets() {}

    static boolean wantsHalf(float zoom) {
        return zoom >= 2.0f && !DebugOptions.instance.fboRenderChunk.combinedFbo.getValue()
            && !ShaderPatchHost.anyLive()
            && !(ViewpointStanddownGovernor.isStanddownActive() && ViewpointStanddownGovernor.isOwnViewActive())
            && !System.getProperty("os.name", "").startsWith("Mac");
    }

    public static FBORenderChunk allocate(FBORenderChunkManager manager, IsoChunk chunk, int width, int height, float zoom) {
        boolean previous = reduceAllocation.get();
        reduceAllocation.set(managerReady && chunkReady && width >= 128 && height >= 128
            && ((width | height) & 1) == 0 && wantsHalf(zoom));
        try {
            return manager.getFullRenderChunk(chunk, width, height);
        } finally {
            reduceAllocation.set(previous);
        }
    }

    public static int poolKey(int height) {
        return reduceAllocation.get() ? -height : height;
    }

    public static void selectSize(FBORenderChunk chunk) {
        if (reduceAllocation.get()) {
            halfTargets.add(chunk);
        } else {
            halfTargets.remove(chunk);
        }
    }

    public static int physicalWidth(FBORenderChunk chunk) {
        return half(chunk) ? chunk.w / 2 : chunk.w;
    }

    public static int physicalHeight(FBORenderChunk chunk) {
        return half(chunk) ? chunk.h / 2 : chunk.h;
    }

    public static int recycledHeight(FBORenderChunk chunk) {
        return half(chunk) ? -chunk.h : chunk.h;
    }

    private static boolean half(FBORenderChunk chunk) {
        return halfTargets.contains(chunk);
    }

    public static boolean valid(FBORenderChunk chunk, float zoom) {
        return chunk == null || !half(chunk) || wantsHalf(zoom);
    }

    public static void begin(FBORenderChunk chunk) {
        end();
        if (!half(chunk) || chunk.fbo == null) return;
        GL11.glViewport(0, 0, chunk.fbo.getWidth(), chunk.fbo.getHeight());
        var projections = Core.getInstance().projectionMatrixStack;
        if (!projections.isEmpty()) projections.peek().translate(0.5f, 0.5f, 0.0f);
        int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        for (int i = 0; i < priorBias.length; i++) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
            priorBias[i] = GL11.glGetTexEnvf(GL14.GL_TEXTURE_FILTER_CONTROL, GL14.GL_TEXTURE_LOD_BIAS);
            GL11.glTexEnvf(GL14.GL_TEXTURE_FILTER_CONTROL, GL14.GL_TEXTURE_LOD_BIAS, priorBias[i] - 1f);
        }
        GL13.glActiveTexture(active);
        biasChanged = true;
    }

    public static void end() {
        if (!biasChanged) return;
        int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        for (int i = 0; i < priorBias.length; i++) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
            GL11.glTexEnvf(GL14.GL_TEXTURE_FILTER_CONTROL, GL14.GL_TEXTURE_LOD_BIAS, priorBias[i]);
        }
        GL13.glActiveTexture(active);
        biasChanged = false;
    }

    static boolean patchLevels(ClassNode node) {
        var create = AsmSupport.findMethod(node, "createFBOForLevel", "(IF)L" + CHUNK + ";");
        var validate = AsmSupport.findMethod(node, "isTextureSizeValid", "(L" + CHUNK + ";F)Z");
        if (create == null || validate == null) return false;
        MethodInsnNode allocation = null;
        for (var instruction : create.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(MANAGER)
                    && call.name.equals("getFullRenderChunk") && call.desc.equals(ALLOC)) {
                if (allocation != null) return false;
                allocation = call;
            }
        }
        if (allocation == null) return false;
        create.instructions.insertBefore(allocation, new VarInsnNode(Opcodes.FLOAD, 2));
        create.instructions.set(allocation, call("allocate", "(L" + MANAGER + ";Lzombie/iso/IsoChunk;IIF)L" + CHUNK + ";"));
        var gate = new InsnList();
        var stock = new LabelNode();
        gate.add(new VarInsnNode(Opcodes.ALOAD, 1));
        gate.add(new VarInsnNode(Opcodes.FLOAD, 2));
        gate.add(call("valid", "(L" + CHUNK + ";F)Z"));
        gate.add(new JumpInsnNode(Opcodes.IFNE, stock));
        gate.add(new InsnNode(Opcodes.ICONST_0));
        gate.add(new InsnNode(Opcodes.IRETURN));
        gate.add(stock);
        validate.instructions.insert(gate);
        return true;
    }

    static boolean patchManager(ClassNode node) {
        var allocate = AsmSupport.findMethod(node, "getFullRenderChunk", ALLOC);
        var recycle = AsmSupport.findMethod(node, "recycle", "()V");
        if (allocate == null || recycle == null) return false;
        MethodInsnNode heightBox = null;
        FieldInsnNode recycled = null;
        for (var instruction : allocate.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals("java/lang/Integer")
                    && call.name.equals("valueOf") && real(call.getPrevious()) instanceof VarInsnNode load
                    && load.getOpcode() == Opcodes.ILOAD && load.var == 3) {
                if (heightBox != null) return false;
                heightBox = call;
            }
        }
        for (var instruction : recycle.instructions) {
            if (instruction instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                    && field.owner.equals(CHUNK) && field.name.equals("h")) {
                if (recycled != null) return false;
                recycled = field;
            }
        }
        if (heightBox == null || recycled == null) return false;
        allocate.instructions.insertBefore(heightBox, call("poolKey", "(I)I"));
        recycle.instructions.set(recycled, call("recycledHeight", "(L" + CHUNK + ";)I"));
        return true;
    }

    static boolean patchChunk(ClassNode node) {
        var pre = AsmSupport.findMethod(node, "preInit", "()V");
        var init = AsmSupport.findMethod(node, "init", "()V");
        var begin = AsmSupport.findMethod(node, "beginRenderThread", "(Z)V");
        var end = AsmSupport.findMethod(node, "endRenderThread", "()V");
        if (pre == null || init == null || begin == null || end == null) return false;
        if (redirectDimensions(pre) != 4 || redirectDimensions(init) != 4) return false;

        // Deferred Texture objects have no dimensions until init runs on the render thread.
        var size = new InsnList();
        size.add(new VarInsnNode(Opcodes.ALOAD, 0));
        size.add(call("selectSize", "(L" + CHUNK + ";)V"));
        pre.instructions.insert(size);

        for (var instruction : begin.instructions.toArray()) {
            if (instruction.getOpcode() != Opcodes.RETURN) continue;
            var hook = new InsnList();
            hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
            hook.add(call("begin", "(L" + CHUNK + ";)V"));
            begin.instructions.insertBefore(instruction, hook);
        }
        end.instructions.insert(call("end", "()V"));
        return true;
    }

    private static int redirectDimensions(MethodNode method) {
        int count = 0;
        for (var instruction : method.instructions.toArray()) {
            if (!(instruction instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.GETFIELD
                    || !field.owner.equals(CHUNK) || !field.desc.equals("I")) continue;
            String getter = switch (field.name) {
                case "w" -> "physicalWidth";
                case "h" -> "physicalHeight";
                default -> null;
            };
            if (getter == null) continue;
            method.instructions.set(field, call(getter, "(L" + CHUNK + ";)I"));
            count++;
        }
        return count;
    }

    private static AbstractInsnNode real(AbstractInsnNode instruction) {
        while (instruction != null && instruction.getOpcode() < 0) instruction = instruction.getPrevious();
        return instruction;
    }

    private static MethodInsnNode call(String method, String descriptor) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, method, descriptor, false);
    }
}
