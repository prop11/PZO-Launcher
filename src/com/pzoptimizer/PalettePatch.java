package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.IincInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.LocalVariableNode;
import com.pzoptimizer.shaded.asm.tree.LookupSwitchInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.TableSwitchInsnNode;
import com.pzoptimizer.shaded.asm.tree.TryCatchBlockNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Swaps the two matrix palette loops in AnimatedModel$AnimatedModelInstanceRenderData for one call each
 * (JVM_PaletteBulkCopy):
 *
 *   initMatrixPalette: for (i < arr.length) arr[i].store(this.matrixPalette)  ->  PaletteBuffers.storeAll(arr, matrixPalette)
 *   init:              for (i < numBones)   arr[i].load(this.matrixPalette)   ->  PaletteBuffers.loadShaderPalette(...)
 *
 * Each loop is matched instruction by instruction before being replaced.
 */
final class PalettePatch {

    static final String OWNER = "zombie/core/skinnedmodel/advancedanimation/AnimatedModel$AnimatedModelInstanceRenderData";
    private static final String M4 = "org/lwjgl/util/vector/Matrix4f";
    private static final String FB = "Ljava/nio/FloatBuffer;";
    private static final String PROPERTIES = "Lzombie/core/rendering/ShaderPropertyBlock;";
    private static final String HELPER = "com/pzoptimizer/PaletteBuffers";

    private PalettePatch() {}

    /** Bit 1 store loop replaced, bit 2 load loop replaced. */
    static int lastPatched;

    static boolean patch(ClassNode node) {
        lastPatched = 0;
        if (!OWNER.equals(node.name)) return false;
        boolean hasProperties = node.fields.stream().anyMatch(f -> f.name.equals("properties") && f.desc.equals(PROPERTIES)
            && (f.access & Opcodes.ACC_STATIC) == 0);
        for (MethodNode m : node.methods) {
            if (m.name.equals("initMatrixPalette") && m.desc.equals("()V") && replaceLoop(m, "store", false)) lastPatched |= 1;
            if (hasProperties && m.name.equals("init") && m.desc.startsWith("()") && replaceLoop(m, "load", true)) lastPatched |= 2;
        }
        return lastPatched != 0;
    }

    private static AbstractInsnNode real(AbstractInsnNode n, boolean forward) {
        while (n != null && n.getOpcode() < 0) n = forward ? n.getNext() : n.getPrevious();
        return n;
    }

    private static boolean isPaletteField(AbstractInsnNode n) {
        return n instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && f.owner.equals(OWNER)
            && f.name.equals("matrixPalette") && f.desc.equals(FB);
    }

    private static boolean isVar(AbstractInsnNode n, int op, int var) {
        return n instanceof VarInsnNode v && v.getOpcode() == op && (var < 0 || v.var == var);
    }

    // Expected: ICONST_0; ISTORE i; Lcond: ILOAD i; <bound>; IF_ICMPGE Lend; ALOAD arr; ILOAD i; AALOAD; ALOAD 0;
    // GETFIELD matrixPalette; INVOKEVIRTUAL Matrix4f.<name>; POP; IINC i 1; GOTO Lcond
    private static boolean replaceLoop(MethodNode m, String name, boolean passCount) {
        MethodInsnNode call = null;
        for (AbstractInsnNode n : m.instructions) {
            if (n instanceof MethodInsnNode c && c.getOpcode() == Opcodes.INVOKEVIRTUAL && c.owner.equals(M4) && c.name.equals(name)
                    && c.desc.equals("(" + FB + ")Lorg/lwjgl/util/vector/Matrix;")) {
                if (call != null) return false;
                call = c;
            }
        }
        if (call == null) return false;
        AbstractInsnNode field = real(call.getPrevious(), false);
        AbstractInsnNode self = field == null ? null : real(field.getPrevious(), false);
        AbstractInsnNode aaload = self == null ? null : real(self.getPrevious(), false);
        AbstractInsnNode loadI = aaload == null ? null : real(aaload.getPrevious(), false);
        AbstractInsnNode loadArr = loadI == null ? null : real(loadI.getPrevious(), false);
        AbstractInsnNode exit = loadArr == null ? null : real(loadArr.getPrevious(), false);
        if (!isPaletteField(field) || !isVar(self, Opcodes.ALOAD, 0) || aaload == null || aaload.getOpcode() != Opcodes.AALOAD
                || !isVar(loadI, Opcodes.ILOAD, -1) || !isVar(loadArr, Opcodes.ALOAD, -1)
                || !(exit instanceof JumpInsnNode ex) || ex.getOpcode() != Opcodes.IF_ICMPGE) return false;
        int i = ((VarInsnNode) loadI).var, arr = ((VarInsnNode) loadArr).var;
        AbstractInsnNode pop = real(call.getNext(), true);
        AbstractInsnNode inc = pop == null ? null : real(pop.getNext(), true);
        AbstractInsnNode back = inc == null ? null : real(inc.getNext(), true);
        if (pop == null || pop.getOpcode() != Opcodes.POP || !(inc instanceof IincInsnNode ii) || ii.var != i || ii.incr != 1
                || !(back instanceof JumpInsnNode bj) || bj.getOpcode() != Opcodes.GOTO) return false;
        LabelNode cond = bj.label;
        AbstractInsnNode condLoad = real(cond, true);
        if (!isVar(condLoad, Opcodes.ILOAD, i)) return false;
        // The bound: everything between ILOAD i and IF_ICMPGE, either ALOAD arr; ARRAYLENGTH or one ILOAD n
        List<AbstractInsnNode> bound = new ArrayList<>();
        for (AbstractInsnNode n = real(condLoad.getNext(), true); n != exit; n = real(n.getNext(), true)) {
            if (n == null) return false;
            bound.add(n);
        }
        boolean lengthBound = bound.size() == 2 && isVar(bound.get(0), Opcodes.ALOAD, arr) && bound.get(1).getOpcode() == Opcodes.ARRAYLENGTH;
        boolean varBound = bound.size() == 1 && isVar(bound.get(0), Opcodes.ILOAD, -1) && ((VarInsnNode) bound.get(0)).var != i;
        if (passCount ? !varBound : !lengthBound) return false;
        AbstractInsnNode store = real(cond.getPrevious(), false);
        AbstractInsnNode zero = store == null ? null : real(store.getPrevious(), false);
        if (!isVar(store, Opcodes.ISTORE, i) || zero == null || zero.getOpcode() != Opcodes.ICONST_0) return false;

        // Range [zero .. back]; nothing outside it may jump in, and no handler may start or end inside
        Set<AbstractInsnNode> range = new HashSet<>();
        for (AbstractInsnNode n = zero; ; n = n.getNext()) {
            range.add(n);
            if (n == back) break;
        }
        for (AbstractInsnNode n : m.instructions) {
            if (range.contains(n)) continue;
            if (n instanceof JumpInsnNode j && range.contains(j.label)) return false;
            if (n instanceof TableSwitchInsnNode t && (range.contains(t.dflt) || t.labels.stream().anyMatch(range::contains))) return false;
            if (n instanceof LookupSwitchInsnNode t && (range.contains(t.dflt) || t.labels.stream().anyMatch(range::contains))) return false;
        }
        for (TryCatchBlockNode t : m.tryCatchBlocks) {
            if (range.contains(t.start) || range.contains(t.end) || range.contains(t.handler)) return false;
        }

        InsnList c = new InsnList();
        c.add(new VarInsnNode(Opcodes.ALOAD, arr));
        c.add(new VarInsnNode(Opcodes.ALOAD, 0));
        c.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "matrixPalette", FB));
        if (passCount) {
            c.add(new VarInsnNode(Opcodes.ILOAD, ((VarInsnNode) bound.get(0)).var));
            c.add(new VarInsnNode(Opcodes.ALOAD, 0));
            c.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "properties", PROPERTIES));
            c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "loadShaderPalette",
                "([L" + M4 + ";" + FB + "I" + PROPERTIES + ")V", false));
        } else {
            c.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "storeAll", "([L" + M4 + ";" + FB + ")V", false));
        }
        m.instructions.insertBefore(zero, c);
        for (AbstractInsnNode n : range) m.instructions.remove(n);
        if (m.localVariables != null) {
            m.localVariables.removeIf((LocalVariableNode v) -> range.contains(v.start) || range.contains(v.end));
        }
        return true;
    }
}
