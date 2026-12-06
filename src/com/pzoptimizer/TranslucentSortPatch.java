package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Handle;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InvokeDynamicInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.ArrayList;
import java.util.List;

/**
 * FBORenderCell.renderOneLevel_Translucent (JVM_TranslucentSort): the square list it builds every frame for every chunk
 * level is deduped with ArrayList.contains (quadratic) and sorted with a comparingInt lambda. Both calls go to
 * TranslucentSort, which gives the same list in the same order. No game type is named here.
 */
final class TranslucentSortPatch {

    static final String OWNER = "zombie/iso/fboRenderChunk/FBORenderCell";
    private static final String LIST = "java/util/ArrayList";
    private static final String HELPER = "com/pzoptimizer/TranslucentSort";

    private TranslucentSortPatch() {}

    /** Bit 1 sort replaced, bit 2 dedupe replaced. */
    static int lastPatched;

    static boolean patch(ClassNode node) {
        lastPatched = 0;
        if (!OWNER.equals(node.name)) return false;
        MethodNode m = AsmSupport.findMethod(node, "renderOneLevel_Translucent", "(ILzombie/iso/IsoChunk;I)V");
        if (m == null) return false;

        // The sort: ILOAD w; INVOKEDYNAMIC applyAsInt(I) -> lambda (x + y * w); Comparator.comparingInt; ArrayList.sort
        List<AbstractInsnNode[]> sorts = new ArrayList<>();
        for (AbstractInsnNode n : m.instructions) {
            if (!(n instanceof InvokeDynamicInsnNode indy) || !indy.desc.equals("(I)Ljava/util/function/ToIntFunction;")) continue;
            AbstractInsnNode cmp = real(indy.getNext()), sort = cmp == null ? null : real(cmp.getNext());
            if (cmp instanceof MethodInsnNode c && c.getOpcode() == Opcodes.INVOKESTATIC && c.owner.equals("java/util/Comparator")
                    && c.name.equals("comparingInt") && sort instanceof MethodInsnNode s && s.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && s.owner.equals(LIST) && s.name.equals("sort") && s.desc.equals("(Ljava/util/Comparator;)V")
                    && keyLambda(node, indy)) {
                sorts.add(new AbstractInsnNode[] {indy, cmp, sort});
            }
        }
        if (sorts.size() != 1) return false;
        List<MethodInsnNode> contains = new ArrayList<>(), clears = new ArrayList<>();
        for (AbstractInsnNode n : m.instructions) {
            if (!(n instanceof MethodInsnNode c) || c.getOpcode() != Opcodes.INVOKEVIRTUAL || !c.owner.equals(LIST)) continue;
            if (c.name.equals("contains") && c.desc.equals("(Ljava/lang/Object;)Z")) contains.add(c);
            if (c.name.equals("clear") && c.desc.equals("()V")) clears.add(c);
        }

        AbstractInsnNode[] s = sorts.get(0);
        m.instructions.remove(s[0]);
        m.instructions.remove(s[1]);
        m.instructions.set(s[2], new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "sort", "(L" + LIST + ";I)V", false));
        lastPatched |= 1;

        // The dedupe set is only safe while the list is cleared through it, so both or neither
        if (contains.size() == 2 && clears.size() == 1 && isTempSquaresClear(clears.get(0))) {
            m.instructions.set(clears.get(0), new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "clear", "(L" + LIST + ";)V", false));
            for (MethodInsnNode c : contains) {
                m.instructions.set(c, new MethodInsnNode(Opcodes.INVOKESTATIC, HELPER, "contains",
                    "(L" + LIST + ";Ljava/lang/Object;)Z", false));
            }
            lastPatched |= 2;
        }
        return true;
    }

    private static AbstractInsnNode real(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    // ALOAD tempSquares-copy; INVOKEVIRTUAL clear, where the list came from this.tempSquares just before
    private static boolean isTempSquaresClear(MethodInsnNode clear) {
        AbstractInsnNode p = clear.getPrevious();
        while (p != null && p.getOpcode() < 0) p = p.getPrevious();
        if (!(p instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD) return false;
        AbstractInsnNode st = p.getPrevious();
        while (st != null && st.getOpcode() < 0) st = st.getPrevious();
        if (!(st instanceof VarInsnNode store) || store.getOpcode() != Opcodes.ASTORE || store.var != load.var) return false;
        AbstractInsnNode f = st.getPrevious();
        while (f != null && f.getOpcode() < 0) f = f.getPrevious();
        return f instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD && fi.name.equals("tempSquares");
    }

    // The lambda has to be exactly: return sq.x + sq.y * w
    private static boolean keyLambda(ClassNode node, InvokeDynamicInsnNode indy) {
        if (indy.bsmArgs.length < 2 || !(indy.bsmArgs[1] instanceof Handle h) || !h.getOwner().equals(node.name)) return false;
        MethodNode l = AsmSupport.findMethod(node, h.getName(), h.getDesc());
        if (l == null || !h.getDesc().equals("(ILzombie/iso/IsoGridSquare;)I")) return false;
        List<AbstractInsnNode> code = new ArrayList<>();
        for (AbstractInsnNode n : l.instructions) if (n.getOpcode() >= 0) code.add(n);
        return code.size() == 8
            && isVar(code.get(0), Opcodes.ALOAD, 1) && isField(code.get(1), "x")
            && isVar(code.get(2), Opcodes.ALOAD, 1) && isField(code.get(3), "y")
            && isVar(code.get(4), Opcodes.ILOAD, 0) && code.get(5).getOpcode() == Opcodes.IMUL
            && code.get(6).getOpcode() == Opcodes.IADD && code.get(7).getOpcode() == Opcodes.IRETURN;
    }

    private static boolean isVar(AbstractInsnNode n, int op, int var) {
        return n instanceof VarInsnNode v && v.getOpcode() == op && v.var == var;
    }

    private static boolean isField(AbstractInsnNode n, String name) {
        return n instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && f.owner.equals("zombie/iso/IsoGridSquare")
            && f.name.equals(name) && f.desc.equals("I");
    }
}
