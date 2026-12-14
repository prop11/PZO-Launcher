package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.LdcInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

/** Bytecode side of ModDrawLists, no game types. Calls are matched by name because 42.22 and 42.23 differ in arguments. */
final class ModDrawListsPatch {
    private static final String LISTS = "com/pzoptimizer/ModDrawLists";
    private static final String CELL = "zombie/iso/fboRenderChunk/FBORenderCell";

    private ModDrawListsPatch() {}

    static boolean patchStates(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getPopulatingActiveState", "()Lzombie/core/sprite/GenericSpriteRenderState;");
        if (m == null) return false;
        return AsmSupport.redirectCalls(m, "zombie/core/sprite/SpriteRenderState", "getActiveState", "()Lzombie/core/sprite/GenericSpriteRenderState;",
            LISTS, "active", "(Lzombie/core/sprite/SpriteRenderState;)Lzombie/core/sprite/GenericSpriteRenderState;") == 1;
    }

    /** Goes on after FrameCapturePatch, so the capture sees the finished list. */
    static boolean patchRenderer(ClassNode node) {
        MethodNode start = AsmSupport.findMethod(node, "prePopulating", "()V");
        MethodNode push = AsmSupport.findMethod(node, "pushFrameDown", "()V");
        if (start == null || push == null) return false;
        atHead(start, "frameStart");
        atHead(push, "finish");
        return true;
    }

    private static void atHead(MethodNode m, String name) {
        InsnList c = new InsnList();
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, LISTS, name, "(Ljava/lang/Object;)V", false));
        m.instructions.insert(c);
    }

    /** The event a mod draws opaque things in, build previews, and the floor markers between the world's layers. */
    static boolean patchCell(ClassNode node) {
        return wrap(node, CELL, "renderOpaqueObjectsEvent", null) == 1
            & wrap(node, CELL, "callBeforeWorldRender", null) == 1
            & wrap(node, "zombie/iso/IsoCell", "DoBuilding", null) == 1
            & wrap(node, "zombie/iso/WorldMarkers", "renderGridSquareMarkers", null) == 1
            & wrap(node, "zombie/iso/IsoMarkers", "renderIsoMarkers", null) == 1;
    }

    /** OnPostRender, and the pass over the finished world: elements that follow it, markers and text. */
    static boolean patchIngame(ClassNode node) {
        return wrap(node, "zombie/Lua/LuaEventManager", "triggerEvent", "OnPostRender") == 1
            & wrap(node, "zombie/gameStates/IngameState", "renderFrameTextInternal", null) == 1;
    }

    static boolean patchWindow(ClassNode node) {
        return wrap(node, "zombie/Lua/LuaEventManager", "triggerEvent", "OnRenderTick") == 1;
    }

    private static AbstractInsnNode previousReal(AbstractInsnNode insn) {
        AbstractInsnNode p = insn.getPrevious();
        while (p != null && p.getOpcode() < 0) p = p.getPrevious();
        return p;
    }

    // With an event name, only the call that has it as its first argument, loaded right before
    private static int wrap(ClassNode node, String owner, String name, String event) {
        int n = 0;
        for (MethodNode m : node.methods) {
            for (AbstractInsnNode insn : m.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(owner) || !call.name.equals(name)) continue;
                if (event != null && !(previousReal(insn) instanceof LdcInsnNode ldc && event.equals(ldc.cst))) continue;
                m.instructions.insertBefore(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, LISTS, "begin", "()V", false));
                m.instructions.insert(insn, new MethodInsnNode(Opcodes.INVOKESTATIC, LISTS, "end", "()V", false));
                n++;
            }
        }
        return n;
    }
}
