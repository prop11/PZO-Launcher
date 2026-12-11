package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bakes distant trees into the chunk texture (JVM_TreeBake, on by default).
 *
 * FBORenderCell.isTreeRenderedEveryFrame is plain "object instanceof IsoTree", so every tree on screen is drawn on its
 * own every frame, wind or not, near or far. The chunk bake already has a tree path behind it (bakes open an
 * FBORenderTrees batch, and checkTreeTranslucency re-bakes a tree's chunk when it starts or stops fading); it's just
 * never taken. Trees in chunks FoliageLod counts as far now take it. Near trees keep the stock per-frame path, since
 * those are the ones that fade, peek or sway around the player, and so do XL trees while the player drives, which stock
 * fades in the car's view cone out to 64 tiles. FoliageLod's near/far flips already re-bake the chunk.
 *
 * Driving fast (JVM_TreeBakePauseKmh, dashboard speed), a chunk lives on screen for a second or two, and baking its
 * trees costs more than drawing them for that long. So a chunk that turns far while the car is over that speed keeps
 * live trees until it re-bakes anyway. The choice is made only where FoliageLod adds a chunk or flips it to far (both
 * before its next bake) and is undone only together with a re-bake, so the bake and the per-frame draw always agree.
 * Once the car has been slow for a while those chunks re-bake with their trees, a couple per frame.
 */
public final class TreeBake {

    public static volatile boolean active = true;
    public static final AtomicLong treesBaked = new AtomicLong();

    private static boolean wasInVehicle;

    // 0 = never pause; else dashboard km/h at which far chunks stop baking their trees
    public static volatile int pauseKmh = 0;
    public static final AtomicLong chunksLeftLive = new AtomicLong(), chunksCaughtUp = new AtomicLong();
    // Slow again for this long (frames at ~60 fps) before live-tree chunks start re-baking
    private static final int CALM_FRAMES = 120;
    private static final int CATCH_UP_PER_FRAME = 2;
    // Game thread only: far chunks drawing their trees live, by FoliageLod key (primitive set: bakes() asks per tree).
    // In a holder because TreeBake loads while FBORenderCell is being transformed.
    private static final class Live {
        static final gnu.trove.set.hash.TLongHashSet SET = new gnu.trove.set.hash.TLongHashSet();
    }
    private static boolean fast;
    private static int calmFrames;

    private TreeBake() {}

    /** JVM_TreeBake: every loaded chunk re-bakes with the new answer. */
    public static void setActive(boolean value) {
        if (active == value) return;
        active = value;
        Live.SET.clear();
        FoliageLod.invalidateAllLoaded();
    }

    /** Once per frame from FoliageLod.update: getting in or out of a car changes the XL tree answer. */
    static void frame(zombie.characters.IsoPlayer player) {
        if (!active || player == null) return;
        zombie.vehicles.BaseVehicle car = player.getVehicle();
        boolean in = car != null;
        if (in != wasInVehicle) {
            wasInVehicle = in;
            FoliageLod.invalidateAllLoaded();
        }
        int limit = pauseKmh;
        float kmh = in ? Math.abs(car.getCurrentSpeedKmHour()) : 0.0f;
        if (limit > 0 && kmh >= limit) {
            fast = true;
            calmFrames = 0;
        } else if (fast && (limit <= 0 || kmh < limit * 0.8f)) {
            fast = false;
            calmFrames = 0;
        } else if (!fast) {
            calmFrames++;
        }
    }

    /** From FoliageLod.update: chunk k is new this frame or just flipped to far, i.e. it bakes next with this answer. */
    static void chunkTurnedFar(long k) {
        if (active && fast) {
            if (Live.SET.add(k)) chunksLeftLive.incrementAndGet();
        } else {
            Live.SET.remove(k);
        }
    }

    /** End of FoliageLod.update: drop chunks that left or went near, and re-bake a few live ones once it's calm. */
    static void endFrame(java.util.Map<Long, Boolean> far, zombie.iso.IsoChunkMap map) {
        if (Live.SET.isEmpty()) return;
        for (gnu.trove.iterator.TLongIterator it = Live.SET.iterator(); it.hasNext(); ) {
            if (!Boolean.TRUE.equals(far.get(it.next()))) it.remove();
        }
        if (fast || calmFrames < CALM_FRAMES || Live.SET.isEmpty()) return;
        int left = CATCH_UP_PER_FRAME;
        int n = zombie.iso.IsoChunkMap.chunkGridWidth;
        for (int y = 0; y < n && left > 0; y++) {
            for (int x = 0; x < n && left > 0; x++) {
                zombie.iso.IsoChunk c = map.getChunk(x, y);
                if (c == null || !Live.SET.remove(FoliageLod.keyOf(c))) continue;
                c.invalidateRenderChunkLevels(zombie.iso.fboRenderChunk.FBORenderChunk.DIRTY_TREES);
                chunksCaughtUp.incrementAndGet();
                left--;
            }
        }
    }

    /** Start of FBORenderCell.isTreeRenderedEveryFrame(object): true answers "not every frame", so the tree bakes. */
    public static boolean bakes(Object object) {
        if (!active || !(object instanceof zombie.iso.objects.IsoTree tree)) return false;
        zombie.iso.IsoGridSquare sq = tree.square;
        if (sq == null || sq.chunk == null || !FoliageLod.isFarChunk(sq.chunk)) return false;
        if (!Live.SET.isEmpty() && Live.SET.contains(FoliageLod.keyOf(sq.chunk))) return false;
        String name = tree.sprite == null ? null : tree.sprite.name;
        if (wasInVehicle && name != null && name.contains("XL")) return false;
        if (!fitsChunkTexture(sq, name)) return false;
        treesBaked.incrementAndGet();
        return true;
    }

    // The chunk texture is exactly the chunk's diamond wide (+-512 px round its north corner, 64 px per x - y step), so a
    // jumbo tree near the left or right corner sticks out and gets sliced at the texture edge. Half widths are
    // IsoTree.renderInner's offsetX.
    private static boolean fitsChunkTexture(zombie.iso.IsoGridSquare sq, String name) {
        int half = 64;
        if (name != null) {
            if (name.contains("JUMBOXXL")) half = 448;
            else if (name.contains("JUMBOXL")) half = 320;
            else if (name.contains("JUMBO")) half = 192;
        }
        int d = Math.abs((sq.x & 7) - (sq.y & 7));
        return d * 64 + half <= 512;
    }

    static boolean patchRenderCell(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "isTreeRenderedEveryFrame", "(Lzombie/iso/IsoObject;)Z");
        if (m == null) return false;
        LabelNode stock = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 1));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/TreeBake", "bakes", "(Ljava/lang/Object;)Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, stock));
        pre.add(new InsnNode(Opcodes.ICONST_0));
        pre.add(new InsnNode(Opcodes.IRETURN));
        pre.add(stock);
        m.instructions.insert(pre);
        return true;
    }
}
