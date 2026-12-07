package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/**
 * World map explored-area test with direct reads (JVM_MapCellCheck).
 *
 * WorldMapVisited.hasFlags answers "is anything in this square range visited/known". The map and minimap call it
 * through isCellVisible for every cell in view, every frame, with a 258x258 square range: about 100 2-bit units,
 * and for each one getFlags works the row width out again through IsoWorld's meta grid. Unexplored cells (most of
 * a zoomed-out map) scan all of them.
 *
 * Same answers: the same clamping and unit range as stock, the width read once per call instead of once per unit,
 * and for "any unit has a flag" (every call the game makes) a whole byte of 4 units is tested at once with a mask
 * over the units in range. "Every unit has all flags" keeps the per-unit loop. The method only gets the call at its
 * head when it still has stock's shape, so a mod that rewrote it keeps its version.
 *
 * No game type is named here, so loading this class while WorldMapVisited is being defined is safe.
 */
public final class MapCellCheck {

    public static volatile boolean active = true;
    public static final String OWNER = "zombie/worldMap/WorldMapVisited";
    public static volatile boolean applied;

    private MapCellCheck() {}

    /** Stock hasFlags with the meta grid sizes passed in; minX/minY are in cells. */
    public static boolean hasFlags(byte[] visited, int minX, int minY, int widthInCells, int heightInCells,
                                   int xMin, int yMin, int xMax, int yMax, int flags, boolean anyOk) {
        xMin -= minX * 256;
        yMin -= minY * 256;
        xMax -= minX * 256;
        yMax -= minY * 256;
        xMin = clamp(xMin, widthInCells * 256 - 1);
        yMin = clamp(yMin, heightInCells * 256 - 1);
        xMax = clamp(xMax, widthInCells * 256 - 1);
        yMax = clamp(yMax, heightInCells * 256 - 1);
        if (xMin == xMax || yMin == yMax) return false;
        int xMinUnit = xMin / 32, xMaxUnit = xMax / 32, yMinUnit = yMin / 32, yMaxUnit = yMax / 32;
        if (xMax % 32 == 0) xMaxUnit--;
        if (yMax % 32 == 0) yMaxUnit--;
        int span = widthInCells * 8 / 4;
        if (anyOk) {
            // A unit is 2 bits, so only the low 2 bits of flags can ever match
            int f = flags & 3;
            // f == 0 still reads every unit like stock, so a short array throws the same way
            if (xMinUnit > xMaxUnit) return false;
            int firstByte = xMinUnit >> 2, lastByte = xMaxUnit >> 2;
            int pattern = f * 0x55;
            int firstMask = pattern & (0xFF << ((xMinUnit & 3) * 2)) & 0xFF;
            int lastMask = pattern & (0xFF >>> ((3 - (xMaxUnit & 3)) * 2));
            for (int y = yMinUnit; y <= yMaxUnit; y++) {
                int row = y * span;
                if (firstByte == lastByte) {
                    if ((visited[firstByte + row] & firstMask & lastMask) != 0) return true;
                    continue;
                }
                if ((visited[firstByte + row] & firstMask) != 0) return true;
                for (int b = firstByte + 1; b < lastByte; b++) {
                    if ((visited[b + row] & pattern) != 0) return true;
                }
                if ((visited[lastByte + row] & lastMask) != 0) return true;
            }
            return false;
        }
        for (int y = yMinUnit; y <= yMaxUnit; y++) {
            int row = y * span;
            for (int x = xMinUnit; x <= xMaxUnit; x++) {
                if ((visited[x / 4 + row] >> x % 4 * 2 & 3 & flags) != flags) return false;
            }
        }
        return true;
    }

    // The stock loop, kept for the offline parity test
    static boolean stockHasFlags(byte[] visited, int minX, int minY, int widthInCells, int heightInCells,
                                 int xMin, int yMin, int xMax, int yMax, int flags, boolean anyOk) {
        xMin -= minX * 256;
        yMin -= minY * 256;
        xMax -= minX * 256;
        yMax -= minY * 256;
        xMin = clamp(xMin, widthInCells * 256 - 1);
        yMin = clamp(yMin, heightInCells * 256 - 1);
        xMax = clamp(xMax, widthInCells * 256 - 1);
        yMax = clamp(yMax, heightInCells * 256 - 1);
        if (xMin == xMax || yMin == yMax) return false;
        int xMinUnit = xMin / 32, xMaxUnit = xMax / 32, yMinUnit = yMin / 32, yMaxUnit = yMax / 32;
        if (xMax % 32 == 0) xMaxUnit--;
        if (yMax % 32 == 0) yMaxUnit--;
        for (int y = yMinUnit; y <= yMaxUnit; y++) {
            for (int x = xMinUnit; x <= xMaxUnit; x++) {
                int span = widthInCells * 8 / 4;
                int it = visited[x / 4 + y * span] >> x % 4 * 2 & 3;
                if (anyOk) {
                    if ((it & flags) != 0) return true;
                } else if ((it & flags) != flags) {
                    return false;
                }
            }
        }
        return !anyOk;
    }

    // PZMath.clamp(v, 0, max) for ints
    private static int clamp(int v, int max) {
        return v < 0 ? 0 : (v > max ? max : v);
    }

    /** Head of hasFlags: if (active) return MapCellCheck.hasFlags(visited, minX, minY, width, height, args...). */
    static boolean patch(ClassNode node) {
        if (!OWNER.equals(node.name)) return false;
        MethodNode m = AsmSupport.findMethod(node, "hasFlags", "(IIIIIZ)Z");
        if (m == null || (m.access & Opcodes.ACC_STATIC) != 0) return false;
        if (!hasField(node, "visited", "[B") || !hasField(node, "minX", "I") || !hasField(node, "minY", "I")) return false;
        if (AsmSupport.findMethod(node, "getWidthInCells", "()I") == null || AsmSupport.findMethod(node, "getHeightInCells", "()I") == null) return false;
        // Stock shape: one getFlags(II)I read inside the loop, the meta grid width asked once at the top
        int reads = 0, widths = 0;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && OWNER.equals(mi.owner)) {
                if ("getFlags".equals(mi.name) && "(II)I".equals(mi.desc)) reads++;
                if ("getWidthInCells".equals(mi.name)) widths++;
            }
        }
        if (reads != 1 || widths != 1) return false;
        InsnList head = new InsnList();
        LabelNode stock = new LabelNode();
        head.add(new FieldInsnNode(Opcodes.GETSTATIC, "com/pzoptimizer/MapCellCheck", "active", "Z"));
        head.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "visited", "[B"));
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "minX", "I"));
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new FieldInsnNode(Opcodes.GETFIELD, OWNER, "minY", "I"));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "getWidthInCells", "()I", false));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "getHeightInCells", "()I", false));
        for (int i = 1; i <= 6; i++) head.add(new VarInsnNode(Opcodes.ILOAD, i));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/MapCellCheck", "hasFlags", "([BIIIIIIIIIZ)Z", false));
        head.add(new InsnNode(Opcodes.IRETURN));
        head.add(stock);
        m.instructions.insert(head);
        applied = true;
        return true;
    }

    private static boolean hasField(ClassNode node, String name, String desc) {
        for (FieldNode f : node.fields) {
            if (name.equals(f.name) && desc.equals(f.desc) && (f.access & Opcodes.ACC_STATIC) == 0) return true;
        }
        return false;
    }
}
