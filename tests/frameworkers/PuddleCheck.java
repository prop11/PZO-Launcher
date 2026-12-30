package com.pzoptimizer;

import static com.pzoptimizer.JobsCheck.require;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Random;
import sun.misc.Unsafe;
import zombie.core.properties.PropertyContainer;
import zombie.iso.IsoCamera;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.IsoPuddlesGeometry;
import zombie.iso.LightingJNI;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.sprite.IsoSprite;
import zombie.iso.fboRenderChunk.ObjectRenderInfo;
import zombie.iso.fboRenderChunk.ObjectRenderLayer;

/** The puddle data, built on one thread and on the workers, must match RenderData.addSquare bit for bit. */
public final class PuddleCheck {
    private static Unsafe unsafe;

    public static void main(String[] args) throws Exception {
        unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
        PuddleFrameCache.bind();
        Class<?> type = Class.forName("zombie.iso.IsoPuddles$RenderData");
        Constructor<?> make = type.getDeclaredConstructor();
        make.setAccessible(true);
        Method add = Arrays.stream(type.getDeclaredMethods()).filter(m -> m.getName().equals("addSquare")).findFirst().orElseThrow();
        add.setAccessible(true);
        Field data = field(type, "data"), num = field(type, "numSquares");

        IsoCamera.frameState.offscreenWidth = 6000;
        IsoCamera.frameState.offscreenHeight = 4000;
        Random r = new Random(7);
        int checked = 0, onScreen = 0, squares = 0;
        for (int round = 0; round < 60; round++) {
            var levels = levels(r, 1 + r.nextInt(200), 0.1f);
            for (int step = 0; step < 4; step++) {
                camera(r, step != 1);
                if (step > 0) change(r, levels, step == 3 ? 0.5f : 0.02f);
                Object stock = make.newInstance(), serial = make.newInstance(), parallel = make.newInstance();
                // Squares the stock translucent-floor pass may already have added
                for (int i = 0; i < round % 3; i++) add.invoke(stock, 0, geometry(levels.get(0).squares[0]), null);
                for (Object o : new Object[] {serial, parallel}) {
                    num.setInt(o, num.getInt(stock));
                    if (data.get(stock) != null) data.set(o, ((float[]) data.get(stock)).clone());
                }
                for (var lv : levels) {
                    squares += lv.n;
                    for (int k = 0; k < lv.n; k++) {
                        IsoGridSquare sq = lv.squares[k];
                        IsoObject floor = sq.getFloor();
                        if (!sq.IsOnScreen() || floor == null
                                || floor.getRenderInfo(0).layer == ObjectRenderLayer.TranslucentFloor) continue;
                        onScreen++;
                        IsoPuddlesGeometry pg = geometry(sq);
                        pg.updateLighting(0);
                        add.invoke(stock, 0, pg, null);
                    }
                }
                var view = new PuddleFrameCache.View(0, 0, false, true);
                // Both orders, so each of them gets to see levels nobody has packed yet
                boolean first = (round + step) % 2 == 0;
                PuddleFrameCache.build(levels, first ? parallel : serial, view, first);
                for (var lv : levels) lv.depthValid = false;
                PuddleFrameCache.build(levels, first ? serial : parallel, view, !first);
                int n = num.getInt(stock);
                require(n == num.getInt(serial) && n == num.getInt(parallel), "square count " + n + " " + num.getInt(serial) + " " + num.getInt(parallel));
                for (Object o : new Object[] {serial, parallel}) {
                    int at = n == 0 ? -1 : mismatch((float[]) data.get(stock), (float[]) data.get(o), n * 32);
                    require(at < 0, (o == serial ? "serial" : "parallel") + " differs from stock at float " + at);
                }
                checked += n;
            }
        }
        require(onScreen > 0 && onScreen < squares, "the camera has to cut some squares off: " + onScreen + " of " + squares);
        require(floorChanges > 0 && lightChanges > 0, "nothing changed between frames");
        require(PuddleFrameCache.workerFrames.get() == 240, "worker frames " + PuddleFrameCache.workerFrames);
        System.out.println(checked + " puddle squares match the game's own packing, on one thread and on the workers. "
            + floorChanges + " floor and " + lightChanges + " light changes picked up.");
        if (Boolean.getBoolean("skipTiming")) System.exit(0);
        for (int count : new int[] {8, 16, 32, 64, 128, 256, 512}) timing(levels(r, count, 0), make, num);
        System.exit(0);
    }

    private static void timing(ArrayList<PuddleFrameCache.Level> levels, Constructor<?> make, Field num) throws Exception {
        StringBuilder out = new StringBuilder(String.format("%6d squares ", levels.size() * 64));
        Random r = new Random(3);
        for (boolean moving : new boolean[] {false, true}) {
            double[] us = new double[2];
            for (int mode = 0; mode < 2; mode++) {
                Object target = make.newInstance();
                long[] t = new long[1500];
                for (int i = 0; i < 4500; i++) {
                    if (moving) camera(r, true);
                    num.setInt(target, 0);
                    // Rest like the game does between two passes, so the workers aren't always awake
                    if (i % 4 == 0) java.util.concurrent.locks.LockSupport.parkNanos(200_000);
                    long start = System.nanoTime();
                    PuddleFrameCache.build(levels, target, new PuddleFrameCache.View(0, 0, false, true), mode == 1);
                    if (i >= 3000) t[i - 3000] = System.nanoTime() - start;
                }
                Arrays.sort(t);
                us[mode] = t[750] / 1e3;
            }
            out.append(String.format("| %s: one thread %7.1f us, workers %7.1f us ", moving ? "moving" : "still", us[0], us[1]));
        }
        System.out.println(out);
    }

    private static void camera(Random r, boolean move) {
        if (!move) return;
        var camera = IsoCamera.cameras[0];
        IsoCamera.frameState.camCharacterX = 100 + r.nextFloat() * 8;
        IsoCamera.frameState.camCharacterY = 100 + r.nextFloat() * 8;
        IsoCamera.frameState.offX = -3000 + r.nextInt(200);
        IsoCamera.frameState.offY = 2000 + r.nextInt(200);
        camera.fixJigglyModelsSquareX = r.nextFloat() * 0.02f;
        camera.fixJigglyModelsSquareY = r.nextFloat() * 0.02f;
        camera.fixJigglyModelsX = r.nextFloat();
        camera.fixJigglyModelsY = r.nextFloat();
        camera.zoom = 1 + r.nextFloat();
    }

    private static ArrayList<PuddleFrameCache.Level> levels(Random r, int count, float translucent) throws Exception {
        var out = new ArrayList<PuddleFrameCache.Level>();
        int side = (int) Math.ceil(Math.sqrt(count));
        for (int i = 0; i < count; i++) {
            var lv = new PuddleFrameCache.Level();
            lv.n = 64;
            lv.squares = new IsoGridSquare[64];
            lv.floors = new IsoObject[64];
            lv.pgs = new IsoPuddlesGeometry[64];
            lv.shown = new boolean[64];
            lv.onScreen = new boolean[64];
            lv.visible = new int[64];
            lv.packed = new float[64 * 32];
            lv.light = new float[256];
            lv.depth = new float[256];
            for (int k = 0; k < 64; k++) {
                var sq = (IsoGridSquare) unsafe.allocateInstance(IsoGridSquare.class);
                sq.x = 100 + (i % side - side / 2) * 8 + k % 8;
                sq.y = 100 + (i / side - side / 2) * 8 + k / 8;
                var pg = new IsoPuddlesGeometry();
                field(IsoGridSquare.class, "puddles").set(sq, pg);
                field(IsoPuddlesGeometry.class, "square").set(pg, sq);
                field(IsoPuddlesGeometry.class, "recalc").setBoolean(pg, false);
                for (String name : new String[] {"x", "y", "pdne", "pdnw", "pda", "pnon"}) {
                    float[] f = (float[]) field(IsoPuddlesGeometry.class, name).get(pg);
                    for (int c = 0; c < 4; c++) f[c] = r.nextFloat() + 0.1f;
                }
                var objects = new ArrayList<IsoObject>();
                field(IsoGridSquare.class, "objects").set(sq, objects);
                IsoObject floor = object(r, translucent, true);
                if (translucent == 0f || k % 17 != 0) objects.add(floor);
                var lighting = new IsoGridSquare.ILighting[4];
                lighting[0] = new LightingJNI.JNILighting(0, sq);
                field(IsoGridSquare.class, "lighting").set(sq, lighting);
                light(r, sq);
                lv.squares[k] = sq;
                lv.floors[k] = sq.getFloor();
            }
            out.add(lv);
        }
        return out;
    }

    private static int floorChanges, lightChanges;

    // What a player or a mod can do to a square between two frames without a bake
    private static void change(Random r, ArrayList<PuddleFrameCache.Level> levels, float share) throws Exception {
        for (var lv : levels) {
            for (int k = 0; k < lv.n; k++) {
                IsoGridSquare sq = lv.squares[k];
                if (r.nextFloat() < share) {
                    light(r, sq);
                    lightChanges++;
                }
                if (r.nextFloat() >= share) continue;
                var objects = sq.getObjects();
                floorChanges++;
                switch (r.nextInt(5)) {
                    case 0 -> objects.clear();
                    case 1 -> objects.add(0, object(r, 0, false));
                    case 2 -> {
                        if (objects.isEmpty()) objects.add(object(r, 0.3f, true));
                        else objects.set(0, object(r, 0.3f, true));
                    }
                    case 3 -> objects.add(0, object(r, 0.3f, true));
                    default -> {
                        // Same object, but its sprite stops being a floor
                        if (!objects.isEmpty()) sprite(objects.get(0), false);
                    }
                }
            }
        }
    }

    private static void light(Random r, IsoGridSquare sq) throws Exception {
        int[] verts = (int[]) field(LightingJNI.JNILighting.class, "cacheVertLight").get(sq.lighting[0]);
        for (int c = 0; c < 8; c++) verts[c] = r.nextInt(0x1000000) | 0xFF000000;
    }

    private static IsoObject object(Random r, float translucent, boolean floor) throws Exception {
        var object = (IsoObject) unsafe.allocateInstance(IsoObject.class);
        var info = new ObjectRenderInfo(object);
        info.layer = r.nextFloat() < translucent ? ObjectRenderLayer.TranslucentFloor : ObjectRenderLayer.Floor;
        var array = new ObjectRenderInfo[4];
        array[0] = info;
        field(IsoObject.class, "renderInfo").set(object, array);
        sprite(object, floor);
        return object;
    }

    private static void sprite(IsoObject object, boolean floor) throws Exception {
        var sprite = (IsoSprite) unsafe.allocateInstance(IsoSprite.class);
        var properties = new PropertyContainer();
        if (floor) properties.set(IsoFlagType.solidfloor);
        field(IsoSprite.class, "properties").set(sprite, properties);
        object.sprite = sprite;
    }

    private static IsoPuddlesGeometry geometry(IsoGridSquare sq) throws Exception {
        return (IsoPuddlesGeometry) field(IsoGridSquare.class, "puddles").get(sq);
    }

    private static int mismatch(float[] a, float[] b, int n) {
        for (int i = 0; i < n; i++) {
            if (Float.floatToRawIntBits(a[i]) != Float.floatToRawIntBits(b[i])) return i;
        }
        return -1;
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
}
