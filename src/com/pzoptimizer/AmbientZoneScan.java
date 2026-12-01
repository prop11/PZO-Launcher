package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.TryCatchBlockNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.ArrayList;
import zombie.iso.IsoMetaGrid;
import zombie.iso.zones.Zone;

/** Share the zone search during a single group of ambient audio updates. */
public final class AmbientZoneScan {
    private static final String SELF = "com/pzoptimizer/AmbientZoneScan";
    private static final String GRID = "zombie/iso/IsoMetaGrid";
    private static final String PARAMETER = "zombie/audio/parameters/ParameterZone";
    private static final String QUERY = "(IIIIILjava/util/ArrayList;)Ljava/util/ArrayList;";
    private static final ThreadLocal<Scan> CURRENT = ThreadLocal.withInitial(Scan::new);

    private static final class Scan {
        final ArrayList<Zone> zones = new ArrayList<>();
        IsoMetaGrid grid;
        int depth, x, y, z, width, height;
    }

    private AmbientZoneScan() {}

    public static void begin() {
        CURRENT.get().depth++;
    }

    public static void end() {
        Scan scan = CURRENT.get();
        scan.depth--;
        scan.grid = null;
        scan.zones.clear();
    }

    public static ArrayList<Zone> query(IsoMetaGrid grid, int x, int y, int z, int width, int height,
                                       ArrayList<Zone> result) {
        Scan scan = CURRENT.get();
        if (scan.depth != 1 || grid == null) return grid.getZonesIntersecting(x, y, z, width, height, result);
        if (scan.grid != grid || scan.x != x || scan.y != y || scan.z != z
            || scan.width != width || scan.height != height) {
            scan.grid = null;
            scan.zones.clear();
            grid.getZonesIntersecting(x, y, z, width, height, scan.zones);
            scan.x = x;
            scan.y = y;
            scan.z = z;
            scan.width = width;
            scan.height = height;
            scan.grid = grid;
        }
        for (int i = 0, n = scan.zones.size(); i < n; i++) result.add(scan.zones.get(i));
        return result;
    }

    static boolean patchParameter(ClassNode node) {
        var method = AsmSupport.findMethod(node, "calculateCurrentValue", "()F");
        return method != null && AsmSupport.redirectCalls(method, GRID, "getZonesIntersecting", QUERY, SELF, "query",
            "(Lzombie/iso/IsoMetaGrid;IIIIILjava/util/ArrayList;)Ljava/util/ArrayList;") == 1;
    }

    static boolean patchAmbient(ClassNode node) {
        var method = AsmSupport.findMethod(node, "update", "()V");
        if (method == null) return false;
        AbstractInsnNode first = null, last = null;
        int count = 0;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.owner.equals(SELF)) return false;
            if (insn instanceof MethodInsnNode call && call.owner.equals(PARAMETER)
                && call.name.equals("update") && call.desc.equals("()V")
                && call.getPrevious() instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                && field.owner.equals(node.name) && field.desc.equals("L" + PARAMETER + ";")
                && field.getPrevious() instanceof VarInsnNode self && self.getOpcode() == Opcodes.ALOAD && self.var == 0) {
                if (last != null) {
                    AbstractInsnNode next = last.getNext();
                    while (next != null && next.getOpcode() < 0) next = next.getNext();
                    if (next != self) return false;
                }
                if (first == null) first = self;
                last = call;
                count++;
            }
        }
        if (count != 7) return false;
        LabelNode start = new LabelNode(), finish = new LabelNode(), failure = new LabelNode(), resume = new LabelNode();
        InsnList enter = new InsnList();
        enter.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "begin", "()V", false));
        enter.add(start);
        method.instructions.insertBefore(first, enter);
        InsnList exit = new InsnList();
        exit.add(finish);
        exit.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "end", "()V", false));
        exit.add(new JumpInsnNode(Opcodes.GOTO, resume));
        exit.add(failure);
        exit.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "end", "()V", false));
        exit.add(new InsnNode(Opcodes.ATHROW));
        exit.add(resume);
        method.instructions.insert(last, exit);
        method.tryCatchBlocks.add(0, new TryCatchBlockNode(start, finish, failure, null));
        return true;
    }
}
