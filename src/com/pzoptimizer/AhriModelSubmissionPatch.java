package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Sends the shader, texture and draw calls of Model.DrawVehicle and AnimatedModel.DrawCharSingular through
 * AhriModelSubmission. The tint calls stay: PZO Enhancements hooks them for snow, wear and gore.
 */
final class AhriModelSubmissionPatch {
    static final String MODEL = "zombie/core/skinnedmodel/model/Model";
    static final String ANIMATED = "zombie/core/skinnedmodel/advancedanimation/AnimatedModel";
    private static final String SLOT = "zombie/core/skinnedmodel/model/ModelSlotRenderData";
    private static final String PART = "zombie/core/skinnedmodel/model/ModelInstanceRenderData";
    private static final String SHADER = "zombie/core/skinnedmodel/shader/Shader";
    private static final String TEXTURE = "zombie/core/textures/Texture";
    private static final String MESH = "zombie/core/skinnedmodel/model/ModelMesh";
    private static final String VEHICLE = "zombie/core/skinnedmodel/model/VehicleModelInstance";
    private static final String INSTANCE = "zombie/core/skinnedmodel/model/ModelInstance";
    private static final String TO = "com/pzoptimizer/AhriModelSubmission";

    // What DrawVehicle sends for the vehicle material, in order. With anything else in there it stays the game's.
    private static final List<String> MATERIAL = List.of("setTexture", "setTexture", "setTexture", "setTexture", "setTexture",
        "setTexture", "setTexture", "setTexture", "setTexture", "setTexture", "setReflectionParam", "setTextureUninstall1",
        "setTextureUninstall2", "setTextureLightsEnables1", "setTextureLightsEnables2", "setTextureDamage1Enables1",
        "setTextureDamage1Enables2", "setTextureDamage2Enables1", "setTextureDamage2Enables2", "setMatrixBlood1",
        "setMatrixBlood2", "setTextureRustA", "setTexturePainColor");

    private AhriModelSubmissionPatch() {}

    static byte[] transform(String name, byte[] current, ClassLoader loader) {
        if (ZombieBuddyCompat.keepClassShape(name)) return null;
        boolean model = MODEL.equals(name);
        byte[] patched = AsmSupport.transform(current, loader, model ? "Ahri vehicle drawing" : "Ahri preview drawing",
            model ? AhriModelSubmissionPatch::vehicles : AhriModelSubmissionPatch::previews);
        if (patched != null) PZOLogger.info(model ? "[Ahri] Vehicle drawing armed" : "[Ahri] Preview drawing armed");
        return patched;
    }

    static boolean vehicles(ClassNode node) {
        var method = AsmSupport.findMethod(node, "DrawVehicle", "(L" + SLOT + ";L" + PART + ";)V");
        if (method == null || !material(method)) return false;
        // The wireframe view has its own start, depth, draw and end. After material(), 10 of the 12 texture calls are its block.
        return shader(method, "Start", "()V", "start") == 2
            && shader(method, "End", "()V", "stop") == 2
            && shader(method, "setTransformMatrix", "(Lorg/joml/Matrix4f;Z)V", "transform") == 3
            && shader(method, "setAmbient", "(FFF)V", "ambient") == 1
            && shader(method, "setTargetDepth", "(F)V", "depth") == 2
            && shader(method, "setShaderAlpha", "(F)V", "alpha") == 1
            && shader(method, "setTexture", "(L" + TEXTURE + ";Ljava/lang/String;I)V", "texture") == 12
            && AsmSupport.redirectCalls(method, MODEL, "setLights", "(L" + SLOT + ";I)V", TO, "lights", "(L" + MODEL + ";L" + SLOT + ";I)V") == 1
            && draw(method) == 2;
    }

    static boolean previews(ClassNode node) {
        var method = AsmSupport.findMethod(node, "DrawCharSingular", "(L" + ANIMATED + "$AnimatedModelInstanceRenderData;)V");
        var render = AsmSupport.findMethod(node, "Render", "()V");
        if (method == null || render == null) return false;
        boolean changed = shader(method, "Start", "()V", "start") == 1
            && shader(method, "End", "()V", "stop") == 1
            && shader(method, "setLight", "(IFFFFFFFFL" + INSTANCE + ";)V", "light") == 6
            && shader(method, "setLight", "(IFFFFFFFFFFFLzombie/iso/IsoMovingObject;)V", "light") == 4
            && shader(method, "setTexture", "(L" + TEXTURE + ";Ljava/lang/String;I)V", "texture") == 2
            && shader(method, "setTargetDepth", "(F)V", "depth") == 1
            && shader(method, "setDepthBias", "(F)V", "depthBias") == 1
            && shader(method, "setAmbient", "(FFF)V", "ambient") == 2
            && shader(method, "setLightingAmount", "(F)V", "lightingAmount") == 1
            && shader(method, "setHueShift", "(F)V", "hue") == 1
            && shader(method, "setAlpha", "(F)V", "alpha") == 1
            && shader(method, "setScale", "(F)V", "scale") == 2
            && shader(method, "setHighResDepthMultiplier", "(F)V", "highResDepth") == 2
            && draw(method) == 1
            && redirectStatic(method, "zombie/core/ShaderHelper", "forgetCurrentlyBound", "forgetProgram") == 1
            && redirectStatic(method, "zombie/core/ShaderHelper", "glUseProgramObjectARB", "defaultProgram") == 1
            && redirectStatic(method, "org/lwjgl/opengl/GL20", "glUseProgram", "useProgram") == 1;
        if (!changed) return false;
        render.instructions.insert(call("beginPreview", "()V"));
        for (var i = render.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i.getOpcode() == Opcodes.RETURN) render.instructions.insertBefore(i, call("end", "()V"));
        }
        return true;
    }

    /** ModelSlotRenderData.renderVehicle: the parts between its state save and restore are one batch. */
    static boolean slot(ClassNode node) {
        var method = AsmSupport.findMethod(node, "renderVehicle", "()V");
        if (method == null) return false;
        MethodInsnNode save = null, restore = null;
        int parts = 0;
        for (var i : method.instructions) {
            if (!(i instanceof MethodInsnNode m)) continue;
            if (m.name.equals("glPushAttrib")) save = m;
            if (m.name.equals("glPopAttrib")) restore = m;
            if (m.name.equals("RenderVehicle")) parts++;
        }
        if (save == null || restore == null || parts != 1 || !AhriOpaqueModelPatch.deferClientState(method)) return false;
        method.instructions.insert(save, call("beginVehicle", "()V"));
        method.instructions.insertBefore(restore, call("end", "()V"));
        return true;
    }

    // Puts "if (AhriModelSubmission.material(...)) skip" in front of the block
    private static boolean material(MethodNode method) {
        AbstractInsnNode first = null;
        for (var i : method.instructions) {
            if (!(i instanceof LdcInsnNode text) || !"Texture0".equals(text.cst)) continue;
            if (first != null) return false;
            first = i;
        }
        if (first == null || !(before(first) instanceof FieldInsnNode tex) || !tex.owner.equals(VEHICLE)
                || !(before(tex) instanceof VarInsnNode vehicle) || vehicle.getOpcode() != Opcodes.ALOAD
                || !(before(vehicle) instanceof VarInsnNode shader) || shader.getOpcode() != Opcodes.ALOAD) return false;
        var sent = new ArrayList<String>();
        AbstractInsnNode last = null;
        for (var i = first; i != null && last == null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode m) || !m.owner.equals(SHADER)) continue;
            sent.add(m.name);
            if (m.name.equals("setTexturePainColor")) last = m;
        }
        if (last == null || !sent.equals(MATERIAL)) return false;
        var after = new LabelNode();
        method.instructions.insert(last, after);
        var ours = new InsnList();
        ours.add(new VarInsnNode(Opcodes.ALOAD, shader.var));
        ours.add(new VarInsnNode(Opcodes.ALOAD, vehicle.var));
        ours.add(new VarInsnNode(Opcodes.ALOAD, 1));
        ours.add(call("material", "(L" + SHADER + ";L" + VEHICLE + ";L" + SLOT + ";)Z"));
        ours.add(new JumpInsnNode(Opcodes.IFNE, after));
        method.instructions.insertBefore(shader, ours);
        return true;
    }

    private static AbstractInsnNode before(AbstractInsnNode i) {
        do {
            i = i.getPrevious();
        } while (i != null && i.getOpcode() < 0);
        return i;
    }

    private static int shader(MethodNode method, String name, String desc, String to) {
        return AsmSupport.redirectCalls(method, SHADER, name, desc, TO, to, "(L" + SHADER + ";" + desc.substring(1));
    }

    private static int draw(MethodNode method) {
        return AsmSupport.redirectCalls(method, MESH, "Draw", "(L" + SHADER + ";)V", TO, "draw", "(L" + MESH + ";L" + SHADER + ";)V");
    }

    private static int redirectStatic(MethodNode method, String owner, String name, String to) {
        int n = 0;
        for (var i : method.instructions) {
            if (!(i instanceof MethodInsnNode m) || !m.owner.equals(owner) || !m.name.equals(name)) continue;
            m.owner = TO;
            m.name = to;
            n++;
        }
        return n;
    }

    private static MethodInsnNode call(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, TO, name, desc, false);
    }
}
