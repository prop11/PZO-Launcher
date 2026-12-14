package com.pzoptimizer;

import com.pzoptimizer.drawplan.Hook;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import zombie.core.textures.TextureDraw;
import zombie.iso.IsoCamera;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.IsoWorld;
import zombie.iso.fboRenderChunk.FBORenderCell;
import zombie.iso.fboRenderChunk.FBORenderCutaways;
import zombie.iso.fboRenderChunk.FBORenderLevels;
import zombie.iso.fboRenderChunk.FBORenderTrees;
import zombie.iso.fboRenderChunk.ObjectRenderInfo;
import zombie.iso.fboRenderChunk.ObjectRenderLayer;
import zombie.iso.objects.IsoTree;
import zombie.iso.objects.IsoWorldInventoryObject;

/**
 * Random worlds, each drawn twice from the same seed: by the game's own renderOneLevel_Translucent and by
 * DrawPlan. Every draw is logged, and both logs have to be the same line for line.
 */
public final class TilePassCheck {
    static final List<String> log = new ArrayList<>();
    static final Map<Object, Integer> ids = new IdentityHashMap<>();
    static sun.misc.Unsafe unsafe;
    static FBORenderCell cell;
    static boolean quiet;
    static long drawn;

    /** One seed's chunks. */
    static final class World {
        final List<IsoChunk> chunks = new ArrayList<>();
        final List<IsoGridSquare> squares = new ArrayList<>();
    }

    public static void main(String[] args) throws Throwable {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        unsafe = (sun.misc.Unsafe) f.get(null);
        Class.forName("zombie.iso.sprite.IsoSprite", false, TilePassCheck.class.getClassLoader());
        Class.forName("zombie.iso.IsoGridSquare", false, TilePassCheck.class.getClassLoader());
        cell = FBORenderCell.instance;
        if (!TilePassAgent.patched) throw new AssertionError("FBORenderCell was not patched");
        Class.forName("zombie.iso.IsoChunkMap", false, TilePassCheck.class.getClassLoader()).getDeclaredMethods();
        if (!TilePassAgent.handoffPatched) throw new AssertionError("IsoChunkMap handoff was not instrumented");
        set(IsoWorld.instance.metaGrid, "maxX", 80);
        IsoCamera.frameState.offscreenWidth = 3200;
        IsoCamera.frameState.offscreenHeight = 2300;
        IsoCamera.frameState.offX = -6000;
        IsoCamera.frameState.offY = 7100;
        Method stock = FBORenderCell.class.getDeclaredMethod("renderOneLevel_Translucent", int.class, IsoChunk.class, int.class);
        stock.setAccessible(true);

        int frames = Integer.getInteger("pzo.testTileFrames", 900), wrong = 0;
        frame(-1, false, (c, z) -> Hook.level(cell, 0, c, z), false);
        long draws = 0, changed = 0;
        for (int seed = 0; seed < frames; seed++) {
            // Every third world changes between planning and drawing
            boolean change = seed % 3 == 2;
            List<String> a = frame(seed, change, (c, z) -> stock.invoke(cell, 0, c, z), false);
            List<String> b = frame(seed, change, (c, z) -> Hook.level(cell, 0, c, z), true);
            draws += a.size();
            if (change) changed++;
            if (!a.equals(b)) {
                if (wrong++ < 3) {
                    int i = 0;
                    while (i < a.size() && i < b.size() && a.get(i).equals(b.get(i))) i++;
                    System.out.println("seed " + seed + " differs at " + i + ": stock " + (i < a.size() ? a.get(i) : "end")
                        + ", plan " + (i < b.size() ? b.get(i) : "end") + " (" + a.size() + "/" + b.size() + ")");
                }
            }
        }
        System.out.println((wrong == 0 ? "ok   " : "FAIL ") + (frames - wrong) + "/" + frames + " frames drawn as stock, "
            + draws + " log lines, " + changed + " of the worlds changed after planning");
        boolean ok = wrong == 0 && draws > frames * 300L;
        System.out.println(Hook.levelsPlan + " levels consumed their worker plan");
        ok &= Hook.levelsPlan > frames / 2;
        checkHandoffFallback(stock);
        System.out.println(ok ? "PASS" : "FAILED");
        System.exit(ok ? 0 : 1);
    }

    interface Pass {
        void level(IsoChunk chunk, int z) throws Throwable;
    }

    static List<String> frame(int seed, boolean change, Pass pass, boolean plan) throws Throwable {
        return frame(seed, change, pass, plan, false);
    }

    static List<String> frame(int seed, boolean change, Pass pass, boolean plan, boolean handoff) throws Throwable {
        ids.clear();
        log.clear();
        World w = build(new Random(seed), 4 + seed % 13, 3);
        chunkList().clear();
        chunkList().addAll(w.chunks);
        FBORenderTrees.current = FBORenderTrees.alloc();
        FBORenderTrees.current.init();
        if (plan) {
            if (handoff) GameThreadPatches.recordHandoff(2_000_000L, System.nanoTime());
            Hook.fork(cell, 0);
            settle();
        }
        if (change) {
            // Draw order is worked out already, so wait for it or the world would change under the workers
            change(new Random(seed * 31L), w);
        }
        for (int z = -1; z <= 4; z++) {
            for (IsoChunk c : w.chunks) pass.level(c, z);
            log.add("level " + z);
        }
        if (plan) Hook.finish();
        return new ArrayList<>(log);
    }

    static void checkHandoffFallback(Method stock) throws Throwable {
        long now = System.nanoTime();
        GameThreadPatches.recordHandoff(1_999_999L, now);
        if (GameThreadPatches.recentHeavyHandoff(now)) throw new AssertionError("light handoff triggered standdown");
        GameThreadPatches.recordHandoff(2_000_000L, now);
        if (!GameThreadPatches.recentHeavyHandoff(now + 15_999_999L)
                || GameThreadPatches.recentHeavyHandoff(now + 16_000_000L)) {
            throw new AssertionError("chunk handoff standdown did not expire after 16 ms");
        }
        int seed = 17;
        var stockDraw = frame(seed, false, (c, z) -> stock.invoke(cell, 0, c, z), false);
        long skipped = Hook.skipChunkHandoff;
        long forks = Hook.forks;
        var busyDraw = frame(seed, false, (c, z) -> Hook.level(cell, 0, c, z), true, true);
        if (!stockDraw.equals(busyDraw) || Hook.forks != forks || Hook.skipChunkHandoff != skipped + 1) {
            throw new AssertionError("heavy chunk handoff did not take the stock path");
        }
        GameThreadPatches.recordHandoff(2_000_000L, System.nanoTime() - 16_000_000L);
        var recovered = frame(seed, false, (c, z) -> Hook.level(cell, 0, c, z), true);
        if (!stockDraw.equals(recovered) || Hook.forks != forks + 1) {
            throw new AssertionError("DrawPlan did not resume after chunk handoff standdown");
        }
        System.out.println("PASS: heavy chunk handoff uses stock and planning resumes when the guard expires");
    }

    static void settle() throws Exception {
        Field f = Hook.class.getDeclaredField("buildJob");
        f.setAccessible(true);
        FrameWorkers.Job job = (FrameWorkers.Job) f.get(null);
        if (job != null) job.join();
    }

    static World build(Random r, int chunkCount, int levels) throws Exception {
        World w = new World();
        for (int n = 0; n < chunkCount; n++) {
            IsoChunk c = make(IsoChunk.class);
            c.wx = 10 + n % 5;
            c.wy = 20 + n / 5;
            c.minLevel = -r.nextInt(2);
            c.maxLevel = r.nextInt(levels + 1);
            c.squares = new IsoGridSquare[c.maxLevel - c.minLevel + 1][64];
            put(c, IsoChunk.class, "cutawayData", new FBORenderCutaways.ChunkLevelsData(c));
            put(c, IsoChunk.class, "renderLevels", new FBORenderLevels[4]);
            FBORenderLevels render = c.getRenderLevels(0);
            for (Object two : (Object[]) get(render, "fbos")) {
                if (two != null) set(two, "onScreen", r.nextInt(8) != 0);
            }
            for (int z = c.minLevel; z <= c.maxLevel; z++) {
                byte[] flags = c.getCutawayDataForLevel(z).squareFlags[0];
                for (int i = 0; i < 64; i++) {
                    flags[i] = (byte) (r.nextInt(10) == 0 ? 2 : 3);
                    IsoGridSquare s = square(r, c, c.wx * 8 + i % 8, c.wy * 8 + i / 8, z);
                    c.squares[z - c.minLevel][i] = s;
                    w.squares.add(s);
                    list(r, render, s, z);
                }
                // Items on a neighbour's edge square are listed here too
                if (n > 0 && r.nextInt(2) == 0) {
                    IsoChunk other = w.chunks.get(r.nextInt(n));
                    if (z >= other.minLevel && z <= other.maxLevel) {
                        render.getCachedSquares_Items(z).add(other.squares[z - other.minLevel][r.nextInt(64)]);
                    }
                }
            }
            w.chunks.add(c);
        }
        return w;
    }

    static void list(Random r, FBORenderLevels render, IsoGridSquare s, int z) {
        if (r.nextInt(8) == 0) render.getCachedSquares_Items(z).add(s);
        if (r.nextInt(30) == 0) render.getCachedSquares_Items(z).add(s);
        if (r.nextInt(8) == 0) render.getCachedSquares_CutawayWindowFrames(z).add(s);
        if (r.nextInt(2) == 0) render.getCachedSquares_TranslucentNonFloor(z).add(s);
    }

    static IsoGridSquare square(Random r, IsoChunk c, int x, int y, int z) throws Exception {
        IsoGridSquare s = make(IsoGridSquare.class);
        s.x = x;
        s.y = y;
        s.z = z;
        s.chunk = c;
        put(s, IsoGridSquare.class, "objects", new ArrayList<IsoObject>());
        put(s, IsoGridSquare.class, "worldObjects", new ArrayList<IsoWorldInventoryObject>());
        set(s, "cachedScreenValue", 0);
        set(s, "hasTree", r.nextInt(16) == 0);
        ids.put(s, ids.size());
        for (int i = r.nextInt(5); i > 0; i--) add(r, s, true);
        return s;
    }

    static void add(Random r, IsoGridSquare s, boolean baked) throws Exception {
        int kind = r.nextInt(12);
        IsoObject o = kind == 0 ? make(IsoTree.class) : kind == 1 ? make(IsoWorldInventoryObject.class) : make(IsoObject.class);
        ObjectRenderInfo[] infos = new ObjectRenderInfo[4];
        put(o, IsoObject.class, "renderInfo", infos);
        o.square = s;
        ids.put(o, ids.size());
        // No info yet is a real state as well: the object hasn't been baked
        if (baked && r.nextInt(12) != 0) {
            ObjectRenderInfo info = infos[0] = new ObjectRenderInfo(o);
            info.layer = kind == 1 ? ObjectRenderLayer.WorldInventoryObject : switch (r.nextInt(5)) {
                case 0, 1 -> ObjectRenderLayer.Translucent;
                case 2 -> ObjectRenderLayer.TranslucentSE;
                default -> ObjectRenderLayer.None;
            };
            info.cutawayOutline = r.nextInt(9) == 0;
        }
        s.getObjects().add(o);
        if (kind == 1) s.getWorldObjects().add((IsoWorldInventoryObject) o);
    }

    /** What can happen between the bakes and the pass. A new object has no layer until the next bake gives it one. */
    static void change(Random r, World w) throws Exception {
        for (IsoGridSquare s : w.squares) {
            List<IsoObject> objects = s.getObjects();
            // Only squares with something to draw get here in the game: a bake lists new ones
            if (r.nextInt(6) != 0 || objects.isEmpty() || !drawsSomething(s)) continue;
            switch (r.nextInt(3)) {
                case 0 -> add(r, s, false);
                case 1 -> removeObject(s, r.nextInt(objects.size()));
                default -> {
                    removeObject(s, 0);
                    add(r, s, false);
                }
            }
        }
        for (IsoChunk c : w.chunks) {
            if (r.nextInt(5) == 0) list(r, c.getRenderLevels(0), w.squares.get(r.nextInt(w.squares.size())), 0);
        }
    }

    private static void removeObject(IsoGridSquare square, int index) {
        IsoObject removed = square.getObjects().remove(index);
        square.getWorldObjects().remove(removed);
        removed.square = null;
    }

    static boolean drawsSomething(IsoGridSquare s) {
        for (IsoObject o : s.getObjects()) {
            ObjectRenderInfo info = info(o);
            if (info != null && (info.cutawayOutline || info.layer == ObjectRenderLayer.Translucent || info.layer == ObjectRenderLayer.TranslucentSE)) return true;
        }
        return !s.getWorldObjects().isEmpty();
    }

    static ObjectRenderInfo info(IsoObject o) {
        try {
            return ((ObjectRenderInfo[]) field(IsoObject.class, "renderInfo").get(o))[0];
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // What the patched draw methods call instead of drawing

    @SuppressWarnings("unchecked")
    public static void object(IsoObject o) {
        drawn++;
        if (quiet) return;
        int id = ids.get(o);
        log.add((cell.renderWindowFrameOutline ? "outline " : "object ") + id);
        if (o instanceof IsoTree) {
            try {
                ((ArrayList<Object>) get(FBORenderTrees.current, "trees")).add(make(Class.forName("zombie.iso.fboRenderChunk.FBORenderTrees$Tree")));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        } else if (!cell.renderWindowFrameOutline && id % 7 == 0) {
            // A wall drawn with a door or window gets its outline then, and may list the square for it
            info(o).cutawayOutline = true;
            List<IsoGridSquare> outlines = o.square.chunk.getRenderLevels(0).getCachedSquares_CutawayWindowFrames(o.square.z);
            if (!outlines.contains(o.square)) outlines.add(o.square);
        }
    }

    public static void items(IsoGridSquare square, IsoGridSquare renderSquare, boolean chunkTexture) {
        drawn++;
        if (!quiet) log.add("items " + ids.get(square) + " in " + ids.get(renderSquare) + " " + chunkTexture);
    }

    public static TextureDraw flush(TextureDraw.GenericDrawer drawer) {
        if (!quiet) log.add("trees " + ((List<?>) getQuiet(drawer, "trees")).size());
        return null;
    }

    @SuppressWarnings("unchecked")
    static ArrayList<IsoChunk> chunkList() throws Exception {
        return (ArrayList<IsoChunk>) get(((Object[]) get(cell, "perPlayerData"))[0], "chunksWithTranslucentNonFloor");
    }

    @SuppressWarnings("unchecked")
    static <T> T make(Class<T> type) throws Exception {
        return (T) unsafe.allocateInstance(type);
    }

    static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        throw new NoSuchFieldException(type + "." + name);
    }

    static Object get(Object o, String name) throws Exception {
        return field(o.getClass(), name).get(o);
    }

    static Object getQuiet(Object o, String name) {
        try {
            return get(o, name);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    static void set(Object o, String name, Object value) throws Exception {
        field(o.getClass(), name).set(o, value);
    }

    /** For the final ones. */
    static void put(Object o, Class<?> owner, String name, Object value) throws Exception {
        unsafe.putObject(o, unsafe.objectFieldOffset(field(owner, name)), value);
    }
}
