package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;
import sun.misc.Unsafe;
import zombie.characters.IsoPlayer;
import zombie.core.SpriteRenderer;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoChunkMap;
import zombie.iso.IsoDirections;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.fboRenderChunk.FBORenderShadows;

/**
 * Offline parity check for AhriShadowPrep (Ahri Game Step 3.4):
 * verifies ASM patching standalone and stacked with AhriShadowBatchPatch, rejects modified bytecode,
 * and compares stock FBORenderShadows.addShadow/renderMain against AhriShadowPrep bit-for-bit for
 * flat and N/S/W/E sloped squares across multiple Z levels (both sequential and FrameWorkers parallel).
 */
public final class ShadowPrepCheck {
    private static final Unsafe UNSAFE = unsafe();

    private record ShadowSpec(
        float ox, float oy, float oz,
        float x0, float y0, float x1, float y1,
        float x2, float y2, float x3, float y3,
        float r, float g, float b, float a, boolean vehicle
    ) {}

    private record Snapshot(
        float ox, float oy, float oz,
        float slopeX, float slopeY,
        float d0, float d1, float d2, float d3,
        float r, float g, float b, float a, boolean vehicle
    ) {}

    public static void main(String[] args) throws Exception {
        try {
            String jarPath = args[0];
            checkHooks(jarPath);
            checkParity();
            System.out.println("PASS: AhriShadowPrep hooks, stacking, pin rejection, O(N) compaction, and parallel slope/depth parity match stock bit-for-bit");
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void checkHooks(String jarPath) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(jarPath);
             var in = jar.getInputStream(jar.getJarEntry(AhriShadowPrepPatch.SHADOWS + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader loader = ShadowPrepCheck.class.getClassLoader();

        byte[] standalone = AhriShadowPrepPatch.transform(stock, null, loader);
        require(standalone != null, "AhriShadowPrepPatch refused supported FBORenderShadows");
        verifyBytecode(AhriShadowPrepPatch.SHADOWS, standalone);

        byte[] batched = AhriShadowBatchPatch.transform(stock, loader);
        require(batched != null, "AhriShadowBatchPatch refused supported FBORenderShadows");
        byte[] stacked = AhriShadowPrepPatch.transform(stock, batched, loader);
        require(stacked != null, "AhriShadowPrepPatch refused stacked FBORenderShadows");
        verifyBytecode(AhriShadowPrepPatch.SHADOWS, stacked);

        // Pin rejection on modified addShadow
        var modAdd = new ClassNode();
        new ClassReader(stock).accept(modAdd, 0);
        AsmSupport.findMethod(modAdd, "addShadow", "(FFFFFFFFFFFFFFFLzombie/core/textures/Texture;Z)V")
            .instructions.insert(new InsnNode(Opcodes.NOP));
        var w1 = new ClassWriter(0);
        modAdd.accept(w1);
        require(AhriShadowPrepPatch.transform(w1.toByteArray(), null, loader) == null,
            "modified addShadow was accepted");

        // Pin rejection on modified renderMain
        var modMain = new ClassNode();
        new ClassReader(stock).accept(modMain, 0);
        AsmSupport.findMethod(modMain, "renderMain", "(I)V")
            .instructions.insert(new InsnNode(Opcodes.NOP));
        var w2 = new ClassWriter(0);
        modMain.accept(w2);
        require(AhriShadowPrepPatch.transform(w2.toByteArray(), null, loader) == null,
            "modified renderMain was accepted");
    }

    private static void checkParity() throws Exception {
        require(AhriGame.on(), "AhriGame.on() must be true under -Dpzo.ahriGame=true");
        IsoCamera.frameState.camCharacterX = 104.35f;
        IsoCamera.frameState.camCharacterY = 208.75f;
        IsoPlayer.numPlayers = 1;

        // Build a real IsoCell + IsoChunkMap + 2x2 IsoChunks covering tiles [96..111] x [200..215], levels [-1..2]
        IsoCell cell = buildTestCell();
        IsoWorld.instance.currentCell = cell;

        // Verify cell.getGridSquare works for both flat and sloped squares
        IsoGridSquare probe = cell.getGridSquare(97.2, 201.4, 0.0);
        require(probe != null && probe.x == 97 && probe.y == 201 && probe.z == 0,
            "test IsoCell grid lookup failed");

        // SpriteRenderer.instance.states is ready without a GL context; clear any prior sprites
        clearPopulatingDrawers();

        // 1. Sequential small batch (< 24 shadows per level) across levels -1, 0, 1, 2
        List<ShadowSpec> small = buildSpecs(48, 17);
        runAndCompare(small);

        // 2. Large batch (>= 24 shadows per level, 400 total) to exercise FrameWorkers.run
        long beforeParallel = AhriShadowPrep.parallelBatches;
        long beforePrepared = AhriShadowPrep.shadowsPrepared;
        List<ShadowSpec> large = buildSpecs(400, 99);
        runAndCompare(large);
        require(AhriShadowPrep.parallelBatches > beforeParallel,
            "expected FrameWorkers parallel batches for 400 shadows, got " + (AhriShadowPrep.parallelBatches - beforeParallel));
        require(AhriShadowPrep.shadowsPrepared > beforePrepared, "shadowsPrepared did not increment");

        runAndCompare(large, true, false);
        System.out.println("PASS: worker stand-down preserves already queued shadows on later floors");
        runAndCompare(large, false, true);
        System.out.println("PASS: permanent stand-down restores pending shadows for stock preparation");
    }

    private static void runAndCompare(List<ShadowSpec> specs) throws Exception {
        runAndCompare(specs, false, false);
    }

    private static void runAndCompare(List<ShadowSpec> specs, boolean disableWorkers, boolean disablePrep) throws Exception {
        Constructor<FBORenderShadows> ctor = FBORenderShadows.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        FBORenderShadows stockInst = ctor.newInstance();
        FBORenderShadows ahriInst = ctor.newInstance();
        Texture tex = (Texture) UNSAFE.allocateInstance(Texture.class);

        // Stock run
        for (ShadowSpec s : specs) {
            stockInst.addShadow(s.ox, s.oy, s.oz, s.x0, s.y0, s.x1, s.y1, s.x2, s.y2, s.x3, s.y3,
                s.r, s.g, s.b, s.a, tex, s.vehicle);
        }
        Map<Integer, List<Snapshot>> stockByLevel = new HashMap<>();
        for (int z = -1; z <= 2; z++) {
            clearPopulatingDrawers();
            stockInst.renderMain(z);
            stockByLevel.put(z, snapshotPopulatingDrawers());
        }

        // Ahri run
        for (ShadowSpec s : specs) {
            boolean handled = AhriShadowPrep.addShadow(ahriInst, s.ox, s.oy, s.oz,
                s.x0, s.y0, s.x1, s.y1, s.x2, s.y2, s.x3, s.y3,
                s.r, s.g, s.b, s.a, tex, s.vehicle);
            require(handled, "AhriShadowPrep.addShadow fell back unexpectedly");
        }
        for (int z = -1; z <= 2; z++) {
            if (disableWorkers && z == 0) {
                var disable = AhriShadowPrep.class.getDeclaredMethod("disableParallel", Throwable.class);
                disable.setAccessible(true);
                disable.invoke(null, new IllegalStateException("injected worker failure"));
            }
            if (disablePrep && z == 0) {
                var fail = AhriShadowPrep.class.getDeclaredMethod("fail", Throwable.class);
                fail.setAccessible(true);
                fail.invoke(null, new IllegalStateException("injected permanent stand-down"));
                var restore = AhriShadowPrep.class.getDeclaredMethod("restoreStockShadows", FBORenderShadows.class);
                restore.setAccessible(true);
                restore.invoke(null, ahriInst);
            }
            clearPopulatingDrawers();
            boolean handled = AhriShadowPrep.renderMain(ahriInst, z);
            if (disablePrep && z >= 0) {
                require(!handled, "disabled AhriShadowPrep still handled level " + z);
                ahriInst.renderMain(z);
            } else {
                require(handled, "AhriShadowPrep.renderMain fell back unexpectedly");
            }
            List<Snapshot> ahriSnaps = snapshotPopulatingDrawers();
            List<Snapshot> stockSnaps = stockByLevel.get(z);
            require(ahriSnaps.size() == stockSnaps.size(),
                "level " + z + " shadow count mismatch: ahri=" + ahriSnaps.size() + " stock=" + stockSnaps.size());
            for (int i = 0; i < stockSnaps.size(); i++) {
                Snapshot a = ahriSnaps.get(i);
                Snapshot b = stockSnaps.get(i);
                require(sameFloat(a.ox, b.ox) && sameFloat(a.oy, b.oy) && sameFloat(a.oz, b.oz),
                    "origin mismatch at z=" + z + " i=" + i);
                require(sameFloat(a.slopeX, b.slopeX) && sameFloat(a.slopeY, b.slopeY),
                    "slope mismatch at z=" + z + " i=" + i + " ahri=(" + a.slopeX + "," + a.slopeY
                        + ") stock=(" + b.slopeX + "," + b.slopeY + ")");
                require(sameFloat(a.d0, b.d0) && sameFloat(a.d1, b.d1) && sameFloat(a.d2, b.d2) && sameFloat(a.d3, b.d3),
                    "depth mismatch at z=" + z + " i=" + i + " ahri=(" + a.d0 + "," + a.d1 + "," + a.d2 + "," + a.d3
                        + ") stock=(" + b.d0 + "," + b.d1 + "," + b.d2 + "," + b.d3 + ")");
                require(sameFloat(a.r, b.r) && sameFloat(a.g, b.g) && sameFloat(a.b, b.b) && sameFloat(a.a, b.a)
                        && a.vehicle == b.vehicle,
                    "color/vehicle mismatch at z=" + z + " i=" + i);
            }
        }
        // Remaining shadows (unrendered level 5) must also match stock count
        Field shadowsField = FBORenderShadows.class.getDeclaredField("shadows");
        shadowsField.setAccessible(true);
        int stockRem = ((ArrayList<?>) shadowsField.get(stockInst)).size();
        int ahriRem = ((ArrayList<?>) shadowsField.get(ahriInst)).size();
        require(stockRem == ahriRem, "remaining shadows mismatch: stock=" + stockRem + " ahri=" + ahriRem);
    }

    private static void clearPopulatingDrawers() throws Exception {
        var state = SpriteRenderer.instance.states.getPopulatingActiveState();
        state.numSprites = 0;
    }

    @SuppressWarnings("unchecked")
    private static List<Snapshot> snapshotPopulatingDrawers() throws Exception {
        List<Snapshot> out = new ArrayList<>();
        var state = SpriteRenderer.instance.states.getPopulatingActiveState();
        if (state.numSprites == 0) return out;
        Class<?> drawerClass = Class.forName("zombie.iso.fboRenderChunk.FBORenderShadows$Drawer");
        Field drawerShadows = drawerClass.getDeclaredField("shadows");
        drawerShadows.setAccessible(true);
        Class<?> shadowClass = Class.forName("zombie.iso.fboRenderChunk.FBORenderShadows$Shadow");
        Field ox = f(shadowClass, "ox"), oy = f(shadowClass, "oy"), oz = f(shadowClass, "oz");
        Field sx = f(shadowClass, "slopeAngleX"), sy = f(shadowClass, "slopeAngleY");
        Field d0 = f(shadowClass, "depth0"), d1 = f(shadowClass, "depth1"),
              d2 = f(shadowClass, "depth2"), d3 = f(shadowClass, "depth3");
        Field r = f(shadowClass, "r"), g = f(shadowClass, "g"), b = f(shadowClass, "b"),
              a = f(shadowClass, "a"), veh = f(shadowClass, "vehicle");
        for (int sIdx = 0; sIdx < state.numSprites; sIdx++) {
            TextureDraw td = state.sprite[sIdx];
            if (td != null && drawerClass.isInstance(td.drawer)) {
                for (Object s : (ArrayList<Object>) drawerShadows.get(td.drawer)) {
                    out.add(new Snapshot(
                        ox.getFloat(s), oy.getFloat(s), oz.getFloat(s),
                        sx.getFloat(s), sy.getFloat(s),
                        d0.getFloat(s), d1.getFloat(s), d2.getFloat(s), d3.getFloat(s),
                        r.getFloat(s), g.getFloat(s), b.getFloat(s), a.getFloat(s), veh.getBoolean(s)
                    ));
                }
            }
        }
        return out;
    }

    private static List<ShadowSpec> buildSpecs(int count, int seed) {
        List<ShadowSpec> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int h = (i * 0x9e3779b9 + seed * 97) & 0x7fffffff;
            float ox = 96.15f + (h % 1500) / 100.0f;
            float oy = 200.15f + ((h / 17) % 1500) / 100.0f;
            int level = (i % 19 == 0) ? 5 : ((i % 4) - 1);
            float oz = level + ((i % 5) * 0.15f);
            float hw = 0.35f + (i % 4) * 0.15f;
            float hh = 0.40f + (i % 3) * 0.12f;
            float alpha = (i % 23 == 0) ? 0f : (i % 29 == 0 ? -0.1f : 0.3f + (i % 5) * 0.1f);
            list.add(new ShadowSpec(
                ox, oy, oz,
                ox - hw, oy - hh, ox + hw, oy - hh,
                ox + hw, oy + hh, ox - hw, oy + hh,
                0.2f + (i % 4) * 0.2f, 0.3f, 0.4f, alpha, (i % 7) == 0
            ));
        }
        return list;
    }

    private static IsoCell buildTestCell() throws Exception {
        IsoCell cell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        IsoChunkMap cm = (IsoChunkMap) UNSAFE.allocateInstance(IsoChunkMap.class);
        int width = IsoChunkMap.chunkGridWidth; // default 13
        IsoChunk[] chunks = new IsoChunk[width * width];
        setField(cm, "cell", cell);
        setField(cm, "worldX", 12 + width / 2); // worldXMin = 12 (tile 96)
        setField(cm, "worldY", 25 + width / 2); // worldYMin = 25 (tile 200)
        setField(cm, "xMinTiles", -1);
        setField(cm, "yMinTiles", -1);
        setField(cm, "xMaxTiles", -1);
        setField(cm, "yMaxTiles", -1);
        setField(cm, "chunksSwapB", chunks);
        setField(cm, "chunksSwapA", chunks);
        setField(cm, "ignore", false);

        IsoDirections[] dirs = {null, IsoDirections.N, IsoDirections.S, IsoDirections.W, IsoDirections.E};
        for (int cy = 0; cy < 2; cy++) {
            for (int cx = 0; cx < 2; cx++) {
                IsoChunk chunk = (IsoChunk) UNSAFE.allocateInstance(IsoChunk.class);
                int wx = 12 + cx;
                int wy = 25 + cy;
                chunk.wx = wx;
                chunk.wy = wy;
                chunk.loaded = true;
                chunk.minLevel = -1;
                chunk.maxLevel = 2;
                chunk.squares = new IsoGridSquare[4][64];
                for (int z = -1; z <= 2; z++) {
                    int zz = chunk.squaresIndexOfLevel(z);
                    for (int ly = 0; ly < 8; ly++) {
                        for (int lx = 0; lx < 8; lx++) {
                            int gx = wx * 8 + lx;
                            int gy = wy * 8 + ly;
                            IsoDirections dir = dirs[(gx * 3 + gy * 5 + (z + 2)) % dirs.length];
                            byte minH = dir == null ? 0 : (byte) (5 + ((gx + gy) % 3) * 10);
                            byte maxH = dir == null ? 0 : (byte) (minH + 25 + (gx % 2) * 15);
                            IsoGridSquare sq = (IsoGridSquare) UNSAFE.allocateInstance(IsoGridSquare.class);
                            sq.x = gx;
                            sq.y = gy;
                            sq.z = z;
                            sq.chunk = chunk;
                            var props = new zombie.core.properties.PropertyContainer();
                            setField(props, "surfaceFlags", (byte) 1);
                            if (dir != null) {
                                setField(props, "slopedSurfaceDirection", dir);
                                setField(props, "slopedSurfaceHeightMin", minH);
                                setField(props, "slopedSurfaceHeightMax", maxH);
                            }
                            setField(sq, "properties", props);
                            chunk.squares[zz][ly * 8 + lx] = sq;
                        }
                    }
                }
                chunks[cy * width + cx] = chunk;
            }
        }

        IsoChunkMap[] maps = new IsoChunkMap[4];
        maps[0] = cm;
        setField(cell, "chunkMap", maps);
        return cell;
    }

    private static Field f(Class<?> c, String name) throws Exception {
        Field field = c.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static boolean sameFloat(float a, float b) {
        return Float.floatToRawIntBits(a) == Float.floatToRawIntBits(b);
    }

    private static void verifyBytecode(String owner, byte[] bytes) throws Exception {
        String name = owner.replace('/', '.');
        var isolated = new ClassLoader(ShadowPrepCheck.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                if (n.equals(name)) {
                    synchronized (getClassLoadingLock(n)) {
                        Class<?> c = findLoadedClass(n);
                        return c != null ? c : defineClass(n, bytes, 0, bytes.length);
                    }
                }
                return super.loadClass(n, resolve);
            }
        };
        Class<?> c = Class.forName(name, false, isolated);
        require(c.getClassLoader() == isolated, "patched class not loaded from isolated bytes");
        c.getDeclaredMethods();
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static Unsafe unsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
