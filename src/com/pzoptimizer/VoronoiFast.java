package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.List;

/**
 * Zombie density noise while the map loads. ClosestSelectionType.getClosest boxes the squared distance to every
 * nearby point, sorts the whole list and keeps the first one or two; the loader threads run it 1024 times per cell.
 * I keep the two smallest in one pass instead. Same order as the sort (Double.compare), so the same answer.
 */
public final class VoronoiFast {

    static final int FIRST = 0, SECOND = 1, SECOND_MINUS_FIRST = 2;

    private VoronoiFast() {}

    public static double closest(double x, double y, List<?> points, int kind) {
        int n = points.size();
        if (n < (kind == FIRST ? 1 : 2)) throw new IndexOutOfBoundsException("Index " + (kind == FIRST ? 0 : 1) + " out of bounds for length " + n);
        double a = Double.POSITIVE_INFINITY, b = Double.POSITIVE_INFINITY;
        boolean haveA = false, haveB = false;
        for (int i = 0; i < n; i++) {
            zombie.iso.worldgen.zombie.Coord c = (zombie.iso.worldgen.zombie.Coord) points.get(i);
            double d = (x - c.x()) * (x - c.x()) + (y - c.y()) * (y - c.y());
            if (!haveA || Double.compare(d, a) < 0) {
                b = a;
                haveB = haveA;
                a = d;
                haveA = true;
            } else if (!haveB || Double.compare(d, b) < 0) {
                b = d;
                haveB = true;
            }
        }
        return kind == FIRST ? a : kind == SECOND ? b : b - a;
    }

    // ClosestSelectionType$1/$2/$3. The distance math is in lambdas, so the body's only dsub is SECOND_MINUS_FIRST's.
    // Which one a class is comes from its body, not its name: a dsub means
    // SECOND_MINUS_FIRST, a List.get(1) without one means SECOND, otherwise FIRST.
    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getClosest", "(DDLjava/util/List;)D");
        if (m == null || (m.access & Opcodes.ACC_STATIC) != 0) return false;
        boolean sub = false, one = false, sorted = false;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.DSUB) sub = true;
            if (insn.getOpcode() == Opcodes.ICONST_1 && realNext(insn) instanceof MethodInsnNode mi && "get".equals(mi.name)) one = true;
            if (insn instanceof MethodInsnNode mi && "sorted".equals(mi.name)) sorted = true;
            if (insn instanceof MethodInsnNode mi && "com/pzoptimizer/VoronoiFast".equals(mi.owner)) return false;
        }
        if (!sorted) return false;
        int kind = sub ? SECOND_MINUS_FIRST : one ? SECOND : FIRST;
        InsnList body = new InsnList();
        body.add(new VarInsnNode(Opcodes.DLOAD, 1));
        body.add(new VarInsnNode(Opcodes.DLOAD, 3));
        body.add(new VarInsnNode(Opcodes.ALOAD, 5));
        body.add(new InsnNode(Opcodes.ICONST_0 + kind));
        body.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/VoronoiFast", "closest", "(DDLjava/util/List;I)D", false));
        body.add(new InsnNode(Opcodes.DRETURN));
        m.instructions.clear();
        m.tryCatchBlocks.clear();
        m.localVariables = null;
        m.instructions.add(body);
        return true;
    }

    // javac can put a line number between the index and a chained get on its own line
    private static AbstractInsnNode realNext(AbstractInsnNode insn) {
        AbstractInsnNode n = insn.getNext();
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }
}
