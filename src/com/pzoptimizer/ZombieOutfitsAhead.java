package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Dresses zombies just before they come into view (JVM_ZombieOutfitsAhead).
 *
 * Stock dresses a zombie inside ModelManager.Add, the frame its feet get within 100 px of the screen. When a horde
 * wakes up, dozens arrive in the same few frames and each one builds its outfit, hair and clothing on the game
 * thread there. I make the same ModelManager.dressInRandomOutfit call Add makes, a little earlier: a zombie with a
 * persistent outfit id gets the same outfit, and Add then finds it dressed and skips that part.
 *
 * At the end of IsoWorld.sceneCullZombies I take the zombies without a model that stand in a band outside the view,
 * nearest the edge first, and dress them within a small time budget. Frames that already ran long get none.
 *
 * Every Lua file run marks the outfit definition tables dirty, and the first dress after that rebuilds all of them
 * in one go. I rebuild them on the loading thread when the world finishes loading (Lua is still owned by that thread
 * there), and in game one per frame if a later Lua run dirtied them again.
 *
 * No game type is named in a static initialiser, so loading this class while IsoWorld is being defined is safe.
 */
public final class ZombieOutfitsAhead {

    public static volatile boolean active = true;
    public static volatile boolean applied;
    public static long dressed, rebuilt, skippedSlow;

    // Budget per frame for dressing; one zombie is always allowed so a slow dress can't stall the queue
    private static final long BUDGET_NANOS = 600_000L;
    // How far outside the view counts as "about to arrive", as a share of the view plus a fixed margin
    private static final float BAND_SHARE = 0.6f;
    private static final float BAND_MIN_PX = 192f;
    // Stock's own model margin; inside it the zombie already has a model
    private static final float STOCK_MARGIN_PX = 100f;
    private static final int PICK = 24;

    // Class and singleton field (null: the class's own statics)
    static final String[][] DEFS = {
        {"zombie.characters.UnderwearDefinition", "instance"},
        {"zombie.characters.HairOutfitDefinitions", "instance"},
        {"zombie.characters.AttachedItems.AttachedWeaponDefinitions", "instance"},
        {"zombie.core.skinnedmodel.population.DefaultClothing", "instance"},
        {"zombie.characters.ZombiesZoneDefinition", null},
    };

    // Game thread only
    private static long lastCall, smoothFrame;
    private static long dressEstimate = 250_000L;
    private static final Object[] picked = new Object[PICK];
    private static final float[] pickedEdge = new float[PICK];
    private static Method[] defChecks;
    private static Object[] defOwners;
    private static java.lang.reflect.Field[] defDirty;

    private ZombieOutfitsAhead() {}

    /** GameLoadingState.SendDone / Done, through ModelShadersAhead.worldLoaded. */
    static void worldLoaded() {
        if (!active || !"GameLoadingThread".equals(Thread.currentThread().getName())) return;
        long t0 = System.nanoTime();
        int n = 0;
        try {
            bindDefs();
            for (int i = 0; i < defChecks.length; i++) {
                if (rebuildIfDirty(i)) n++;
            }
        } catch (Throwable t) {
            PZOLogger.warn("[ZombieOutfitsAhead] outfit definitions left to the first dress: " + t);
            return;
        }
        if (n > 0) {
            PZOLogger.info("[ZombieOutfitsAhead] " + n + " outfit definition tables built during loading in "
                + (System.nanoTime() - t0) / 1_000_000L + " ms");
        }
    }

    /** End of IsoWorld.sceneCullZombies with its zombieWithoutModel list. */
    public static void after(List<zombie.characters.IsoZombie> withoutModel) {
        long now = System.nanoTime();
        long frame = lastCall == 0 ? 0 : now - lastCall;
        lastCall = now;
        if (!active || withoutModel == null || withoutModel.isEmpty()) return;
        if (zombie.core.skinnedmodel.ModelManager.noOpenGL || !zombie.core.skinnedmodel.ModelManager.instance.isCreated()) return;
        // A frame that already ran well past the usual one gets no extra work
        if (frame > 0) {
            boolean slow = smoothFrame > 0 && frame > smoothFrame * 3 / 2 + 2_000_000L;
            smoothFrame = smoothFrame == 0 ? frame : smoothFrame + (frame - smoothFrame) / 16;
            if (slow) {
                skippedSlow++;
                return;
            }
        }
        try {
            if (rebuildOneDirtyDef()) return;
            dressAhead(withoutModel, now);
        } catch (Throwable t) {
            active = false;
            PZOLogger.warn("[ZombieOutfitsAhead] turned off after an error; zombies dress as they appear: " + t);
        }
    }

    private static void dressAhead(List<zombie.characters.IsoZombie> list, long start) {
        zombie.core.Core core = zombie.core.Core.getInstance();
        int found = 0;
        for (int i = 0, n = list.size(); i < n; i++) {
            zombie.characters.IsoZombie z = list.get(i);
            if (z == null) continue;
            // Fresh spawns carry dressInRandomOutfit instead of an id; Add would pick from their zone the same way
            if (!z.dressInRandomOutfit && (z.isPersistentOutfitInit() || z.getPersistentOutfitID() == 0)) continue;
            if (z.getCurrentSquare() == null || z.isAddedToModelManager() || z.isReanimatedPlayer() || z.wasFakeDead()) continue;
            if (RealLimbsCompat.isBody(z)) continue;
            float edge = edgeDistance(z, core);
            if (edge < 0) continue;
            found = keep(z, edge, found);
        }
        long spent = 0;
        for (int i = 0; i < found; i++) {
            if (spent > 0 && spent + dressEstimate > BUDGET_NANOS) break;
            zombie.characters.IsoZombie z = (zombie.characters.IsoZombie) picked[i];
            picked[i] = null;
            long t0 = System.nanoTime();
            zombie.core.skinnedmodel.ModelManager.instance.dressInRandomOutfit(z);
            long took = System.nanoTime() - t0;
            spent += took;
            dressEstimate += (took - dressEstimate) / 8;
            dressed++;
        }
        for (int i = 0; i < found; i++) picked[i] = null;
    }

    // Pixels outside the nearest player's view, or -1 when inside stock's margin or past the band
    private static float edgeDistance(zombie.characters.IsoZombie z, zombie.core.Core core) {
        float best = -1;
        for (int pn = 0; pn < zombie.characters.IsoPlayer.numPlayers; pn++) {
            if (zombie.characters.IsoPlayer.players[pn] == null) continue;
            float w = core.getOffscreenWidth(pn), h = core.getOffscreenHeight(pn);
            float x = z.getScreenProperX(pn), y = z.getScreenProperY(pn);
            float out = Math.max(Math.max(-x, x - w), Math.max(-y, y - h));
            float band = Math.max(BAND_MIN_PX, Math.max(w, h) * BAND_SHARE);
            if (out < STOCK_MARGIN_PX - 1 || out > STOCK_MARGIN_PX + band) continue;
            if (best < 0 || out < best) best = out;
        }
        return best;
    }

    // Keeps the PICK zombies nearest the edge, sorted
    private static int keep(Object z, float edge, int found) {
        int at = found < PICK ? found : PICK - 1;
        if (found >= PICK && edge >= pickedEdge[at]) return found;
        while (at > 0 && pickedEdge[at - 1] > edge) {
            picked[at] = picked[at - 1];
            pickedEdge[at] = pickedEdge[at - 1];
            at--;
        }
        picked[at] = z;
        pickedEdge[at] = edge;
        return Math.min(found + 1, PICK);
    }

    private static boolean rebuildOneDirtyDef() throws Exception {
        if (defChecks == null) bindDefs();
        for (int i = 0; i < defChecks.length; i++) {
            if (rebuildIfDirty(i)) return true;
        }
        return false;
    }

    private static boolean rebuildIfDirty(int i) throws Exception {
        Object owner = defOwners[i];
        if (owner == null) {
            if (!defDirty[i].getBoolean(null)) return false;
        } else if (!defDirty[i].getBoolean(owner)) {
            return false;
        }
        defChecks[i].invoke(owner);
        rebuilt++;
        return true;
    }

    // The tables LuaManager.RunLua marks dirty that a dress reads. Two have a private checkDirty; any that is missing
    // is left to the dress.
    private static synchronized void bindDefs() {
        if (defChecks != null) return;
        java.util.ArrayList<Method> checks = new java.util.ArrayList<>();
        java.util.ArrayList<Object> owners = new java.util.ArrayList<>();
        java.util.ArrayList<java.lang.reflect.Field> dirty = new java.util.ArrayList<>();
        ClassLoader loader = zombie.characters.IsoZombie.class.getClassLoader();
        for (String[] d : DEFS) {
            try {
                Class<?> c = Class.forName(d[0], false, loader);
                Object owner = d[1] == null ? null : c.getField(d[1]).get(null);
                java.lang.reflect.Field f = c.getDeclaredField("dirty");
                Method m = c.getDeclaredMethod("checkDirty");
                if (owner == null != java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                f.setAccessible(true);
                m.setAccessible(true);
                checks.add(m);
                owners.add(owner);
                dirty.add(f);
            } catch (Throwable ignored) {}
        }
        defOwners = owners.toArray();
        defDirty = dirty.toArray(new java.lang.reflect.Field[0]);
        defChecks = checks.toArray(new Method[0]);
    }

    /** Before every return of sceneCullZombies: ZombieOutfitsAhead.after(this.zombieWithoutModel). */
    static boolean patch(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "sceneCullZombies", "()V");
        if (m == null) return false;
        boolean field = false;
        for (FieldNode f : node.fields) {
            if ("zombieWithoutModel".equals(f.name) && "Ljava/util/List;".equals(f.desc) && (f.access & Opcodes.ACC_STATIC) == 0) field = true;
        }
        if (!field) return false;
        int returns = 0;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && "com/pzoptimizer/ZombieOutfitsAhead".equals(mi.owner)) return false;
            if (insn.getOpcode() == Opcodes.RETURN) {
                InsnList call = new InsnList();
                call.add(new VarInsnNode(Opcodes.ALOAD, 0));
                call.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, "zombieWithoutModel", "Ljava/util/List;"));
                call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/ZombieOutfitsAhead", "after", "(Ljava/util/List;)V", false));
                m.instructions.insertBefore(insn, call);
                returns++;
            }
        }
        if (returns == 0) return false;
        applied = true;
        return true;
    }
}
