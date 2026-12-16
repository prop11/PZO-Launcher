package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.IincInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

final class ZombieFramePalettePatch {
    private static final String SHADER = "zombie/core/skinnedmodel/shader/Shader";
    private static final String MESH = "zombie/core/skinnedmodel/model/ModelMesh";
    private static final String LIST = "zombie/core/skinnedmodel/model/ModelInstanceRenderDataList";
    private static final String SLOT = "Lzombie/core/skinnedmodel/model/ModelSlotRenderData;";
    private static final String ITEM = "Lzombie/core/skinnedmodel/model/ModelInstanceRenderData;";
    private static final String PALETTE = "Ljava/nio/FloatBuffer;";
    private static final String HOST = "com/pzoptimizer/ZombieFramePalette";
    static final String PALETTE_OWNER = "zombie/core/skinnedmodel/advancedanimation/AnimatedModel$AnimatedModelInstanceRenderData";
    private static final String BAKED = "com/pzoptimizer/ZombieBakedPose";
    static volatile boolean installed, drawInstalled, paletteInitInstalled, paletteReadersInstalled;

    static boolean patchPaletteInit(ClassNode node) {
        var method = AsmSupport.findMethod(node, "initMatrixPalette", "()V");
        if (method == null) return false;
        var stock = new LabelNode();
        var pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BAKED, "useBakedPalette", "(L" + PALETTE_OWNER + ";)Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, BAKED, "renderedAngle", "(L" + PALETTE_OWNER + ";)F", false));
        pre.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, "animPlayerAngle", "F"));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new InsnNode(Opcodes.ICONST_0));
        pre.add(new FieldInsnNode(Opcodes.PUTFIELD, node.name, "matrixPaletteValid", "Z"));
        pre.add(new InsnNode(Opcodes.RETURN));
        pre.add(stock);
        method.instructions.insert(pre);
        return true;
    }

    static boolean patchPaletteReaders(ClassNode node) {
        int reads = 0;
        for (var method : node.methods) {
            for (var insn : method.instructions.toArray()) {
                if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                        && (field.owner.equals(PALETTE_OWNER) || ("L" + field.owner + ";").equals(ITEM))
                        && field.name.equals("matrixPalette") && field.desc.equals(PALETTE)) {
                    method.instructions.set(field, new MethodInsnNode(Opcodes.INVOKESTATIC, BAKED, "cpuPalette",
                        "(L" + PALETTE_OWNER + ";)" + PALETTE, false));
                    reads++;
                }
            }
        }
        return reads > 0;
    }

    private ZombieFramePalettePatch() {}

    static boolean patchSnapshot(ClassNode node) {
        var init = AsmSupport.findMethod(node, "init", "(Lzombie/core/skinnedmodel/ModelManager$ModelSlot;)" + SLOT);
        var release = AsmSupport.findMethod(node, "postRender", "()V");
        if (init == null || release == null) return false;
        int returns = 0;
        for (var insn : init.instructions.toArray()) {
            if (insn.getOpcode() == Opcodes.ARETURN) {
                init.instructions.insertBefore(insn, slotCall("capture"));
                returns++;
            }
        }
        release.instructions.insert(slotCall("release"));
        return returns == 1;
    }

    static boolean patchRun(ClassNode node) {
        var render = AsmSupport.findMethod(node, "render", "()V");
        if (render == null) return false;
        String draw = "zombie/core/textures/TextureDraw";
        MethodInsnNode run = null;
        for (var insn : render.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(draw) && call.name.equals("run") && call.desc.equals("()V")) {
                if (run != null) return false;
                run = call;
            }
        }
        if (run == null || !(nextOpcode(run) instanceof IincInsnNode increment) || increment.incr != 1) return false;
        var getter = run.getPrevious();
        while (getter != null && getter.getOpcode() < 0) getter = getter.getPrevious();
        if (getter == null || getter.getOpcode() != Opcodes.CHECKCAST
                || !(getter.getPrevious() instanceof MethodInsnNode get) || !get.name.equals("get")
                || !(get.getPrevious() instanceof VarInsnNode index) || index.getOpcode() != Opcodes.ILOAD
                || index.var != increment.var
                || !(index.getPrevious() instanceof FieldInsnNode ops) || !ops.desc.equals("Ljava/util/ArrayList;")) return false;

        var arguments = new InsnList();
        arguments.add(new VarInsnNode(Opcodes.ALOAD, 0));
        arguments.add(new FieldInsnNode(Opcodes.GETFIELD, ops.owner, ops.name, ops.desc));
        arguments.add(new VarInsnNode(Opcodes.ILOAD, index.var));
        render.instructions.insertBefore(run, arguments);
        var ordered = new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/ZombieModelBatch", "renderOrderedRun",
            "(L" + draw + ";Ljava/util/ArrayList;I)I", false);
        render.instructions.set(run, ordered);
        render.instructions.insert(ordered, new VarInsnNode(Opcodes.ISTORE, index.var));
        return true;
    }

    static boolean patchOrderedSlot(ClassNode node) {
        var render = AsmSupport.findMethod(node, "performRenderCharacter", "()V");
        if (render == null) return false;
        MethodInsnNode draw = null;
        for (var insn : render.instructions) {
            if (insn instanceof MethodInsnNode call && ("L" + call.owner + ";").equals(ITEM)
                    && call.name.equals("RenderCharacter") && call.desc.equals("(" + SLOT + ")V")) {
                if (draw != null) return false;
                draw = call;
            }
        }
        if (draw == null || !(nextOpcode(draw) instanceof IincInsnNode advance) || advance.incr != 1) return false;
        var get = draw.getPrevious();
        while (get != null && !(get instanceof MethodInsnNode call && call.owner.equals(LIST)
                && call.name.equals("get") && call.desc.equals("(I)Ljava/lang/Object;"))) get = get.getPrevious();
        if (get == null || !(get.getPrevious() instanceof VarInsnNode index) || index.getOpcode() != Opcodes.ILOAD
                || advance.var != index.var || !(index.getPrevious() instanceof VarInsnNode draws)
                || draws.getOpcode() != Opcodes.ALOAD) return false;
        var args = new InsnList();
        args.add(new VarInsnNode(Opcodes.ALOAD, draws.var));
        args.add(new VarInsnNode(Opcodes.ILOAD, index.var));
        render.instructions.insertBefore(draw, args);
        var run = new MethodInsnNode(Opcodes.INVOKESTATIC, HOST, "renderConsecutive",
            "(" + ITEM + SLOT + "L" + LIST + ";I)I", false);
        render.instructions.set(draw, run);
        render.instructions.insert(run, new VarInsnNode(Opcodes.ISTORE, index.var));
        return true;
    }

    private static AbstractInsnNode nextOpcode(AbstractInsnNode insn) {
        do {
            insn = insn.getNext();
        } while (insn != null && insn.getOpcode() < 0);
        return insn;
    }

    static boolean patchOrderedDraw(ClassNode node) {
        var method = AsmSupport.findMethod(node, "DrawSolid", "(" + SLOT + ITEM + ")V");
        if (method == null) return false;
        MethodInsnNode draw = null;
        for (var insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(MESH) && call.name.equals("Draw")
                    && call.desc.equals("(L" + SHADER + ";)V")) {
                if (draw != null) return false;
                draw = call;
            }
        }
        if (draw == null) return false;
        method.instructions.set(draw, new MethodInsnNode(Opcodes.INVOKESTATIC, HOST, "drawMesh",
            "(L" + MESH + ";L" + SHADER + ";)V", false));
        return true;
    }

    private static InsnList slotCall(String method) {
        var call = new InsnList();
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/ZombieBakedPose", method, "(" + SLOT + ")V", false));
        return call;
    }

    static boolean patch(ClassNode node) {
        var start = AsmSupport.findMethod(node, "startCharacter", "(" + SLOT + ITEM + ")V");
        var end = AsmSupport.findMethod(node, "End", "()V");
        var compiled = AsmSupport.findMethod(node, "onProgramCompiled", "(Lzombie/core/opengl/ShaderProgram;)V");
        if (start == null || end == null || compiled == null) return false;
        MethodInsnNode compiledEnd = null;
        for (var insn : compiled.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(SHADER)
                    && call.name.equals("End") && call.desc.equals("()V")) {
                if (compiledEnd != null) return false;
                compiledEnd = call;
            }
        }
        if (compiledEnd == null) return false;
        MethodInsnNode upload = null;
        for (var insn : start.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(SHADER)
                    && call.name.equals("setMatrixPalette") && call.desc.equals("(" + PALETTE + ")V")) {
                if (upload != null) return false;
                upload = call;
            }
        }
        if (upload == null) return false;

        var args = new InsnList();
        args.add(new VarInsnNode(Opcodes.ALOAD, 1));
        args.add(new VarInsnNode(Opcodes.ALOAD, 2));
        start.instructions.insertBefore(upload, args);
        start.instructions.set(upload, new MethodInsnNode(Opcodes.INVOKESTATIC, HOST, "upload",
            "(L" + SHADER + ";" + PALETTE + SLOT + ITEM + ")V", false));

        var reset = new InsnList();
        reset.add(new VarInsnNode(Opcodes.ALOAD, 0));
        reset.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOST, "endShader", "(L" + SHADER + ";)V", false));
        end.instructions.insert(reset);

        var initialize = new InsnList();
        initialize.add(new VarInsnNode(Opcodes.ALOAD, 0));
        initialize.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOST, "initializeShader", "(L" + SHADER + ";)V", false));
        compiled.instructions.insertBefore(compiledEnd, initialize);
        return true;
    }
}
