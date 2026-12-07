package com.pzoptimizer;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Random;
import java.util.zip.ZipFile;

// Offline check for MapCellCheck: the game's own WorldMapVisited.hasFlags, unpatched and patched, both linked against
// stand-in IsoWorld/IsoMetaGrid classes, give the same answers (and the same exceptions) on random explored maps.
public class MapCellTest {
    public static void main(String[] a) throws Throwable {
        String jar = a[0];
        File stubs = new File(a[1]);
        byte[] stock;
        try (ZipFile z = new ZipFile(jar); InputStream in = z.getInputStream(z.getEntry(MapCellCheck.OWNER + ".class"))) {
            stock = in.readAllBytes();
        }
        byte[] patched = AsmSupport.transform(stock.clone(), MapCellTest.class.getClassLoader(), "test", MapCellCheck::patch);
        if (patched == null || !MapCellCheck.applied) throw new AssertionError("patch did not apply to " + jar);

        Class<?> stockCls = define(stubs, stock), patchedCls = define(stubs, patched);
        Side s = new Side(stockCls), p = new Side(patchedCls);

        Random r = new Random(11);
        long cases = 0, trues = 0;
        for (int t = 0; t < 300000; t++) {
            int w = 1 + r.nextInt(12), h = 1 + r.nextInt(12);
            int minX = r.nextInt(40) - 5, minY = r.nextInt(40) - 5;
            int span = w * 8 / 4;
            int len = span * h * 8;
            if (r.nextInt(50) == 0) len = Math.max(0, len - 1 - r.nextInt(Math.max(1, len)));
            byte[] visited = new byte[len];
            int fill = r.nextInt(4);
            for (int i = 0; i < len; i++) {
                int v = fill == 0 ? 0 : fill == 1 ? (r.nextInt(64) == 0 ? r.nextInt(256) : 0) : fill == 2 ? r.nextInt(256) : (r.nextInt(8) == 0 ? 0x55 << r.nextInt(2) : 0);
                visited[i] = (byte) v;
            }
            s.set(minX, minY, w, h, visited);
            p.set(minX, minY, w, h, visited);
            for (int q = 0; q < 8; q++) {
                int x1, y1, x2, y2;
                if (r.nextBoolean()) {
                    int cx = minX + r.nextInt(w + 2) - 1, cy = minY + r.nextInt(h + 2) - 1;
                    x1 = cx * 256 - 1; y1 = cy * 256 - 1; x2 = (cx + 1) * 256 + 1; y2 = (cy + 1) * 256 + 1;
                } else {
                    x1 = minX * 256 + r.nextInt(w * 256 + 80) - 40; y1 = minY * 256 + r.nextInt(h * 256 + 80) - 40;
                    x2 = x1 + r.nextInt(600) - (r.nextInt(10) == 0 ? 300 : 0); y2 = y1 + r.nextInt(600) - (r.nextInt(10) == 0 ? 300 : 0);
                    if (r.nextInt(6) == 0) { x2 = (x2 / 32) * 32; y2 = (y2 / 32) * 32; }
                }
                int flags = r.nextInt(10) == 0 ? r.nextInt(16) : 1 + r.nextInt(3);
                boolean any = r.nextInt(5) != 0;
                String e = s.call(x1, y1, x2, y2, flags, any), g = p.call(x1, y1, x2, y2, flags, any);
                if (!e.equals(g)) {
                    throw new AssertionError("differs: map " + w + "x" + h + " at " + minX + "," + minY + " len " + len + " range "
                        + x1 + "," + y1 + " - " + x2 + "," + y2 + " flags " + flags + " any " + any + ": stock " + e + ", patched " + g);
                }
                if ("true".equals(e)) trues++;
                cases++;
            }
        }
        // Switched off, the patched class runs the stock body
        MapCellCheck.active = false;
        byte[] v = new byte[2 * 8 * 2];
        v[5] = 0x10;
        s.set(0, 0, 4, 2, v);
        p.set(0, 0, 4, 2, v);
        for (int x = -300; x < 1200; x += 37) {
            if (!s.call(x, 0, x + 300, 520, 3, true).equals(p.call(x, 0, x + 300, 520, 3, true))) throw new AssertionError("inactive path");
        }
        MapCellCheck.active = true;

        // isCellVisible on a 40x40-cell map, mostly unexplored (the slow case)
        int w = 40, h = 40;
        byte[] big = new byte[w * 8 / 4 * h * 8];
        for (int i = 0; i < big.length; i += 97) big[i] = 1;
        s.set(0, 0, w, h, big);
        p.set(0, 0, w, h, big);
        double ts = 0, tp = 0;
        for (int round = 0; round < 5; round++) {
            ts = time(s, w, h);
            tp = time(p, w, h);
        }
        System.out.printf("mapcell PASS on %s: %d calls identical (%d true), isCellVisible per cell stock %.0f ns, patched %.0f ns (%.1fx)%n",
            jar, cases, trues, ts, tp, ts / tp);
    }

    static double time(Side side, int w, int h) throws Throwable {
        long t0 = System.nanoTime();
        int hits = 0, n = 0;
        for (int rep = 0; rep < 40; rep++) {
            for (int cy = 0; cy < h; cy++) {
                for (int cx = 0; cx < w; cx++) {
                    if (side.fast(cx * 256 - 1, cy * 256 - 1, (cx + 1) * 256 + 1, (cy + 1) * 256 + 1)) hits++;
                    n++;
                }
            }
        }
        if (hits < 0) System.out.println();
        return (System.nanoTime() - t0) / (double) n;
    }

    static Class<?> define(File stubs, byte[] bytes) throws Exception {
        String name = MapCellCheck.OWNER.replace('/', '.');
        ClassLoader parent = MapCellTest.class.getClassLoader();
        URLClassLoader child = new URLClassLoader(new URL[] {stubs.toURI().toURL()}, parent) {
            @Override protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(n)) {
                    Class<?> c = findLoadedClass(n);
                    if (c == null && n.equals(name)) c = defineClass(n, bytes, 0, bytes.length);
                    if (c == null && n.startsWith("zombie.iso.Iso") && (n.equals("zombie.iso.IsoWorld") || n.equals("zombie.iso.IsoMetaGrid"))) c = findClass(n);
                    if (c == null) return super.loadClass(n, resolve);
                    return c;
                }
            }
        };
        return Class.forName(name, true, child);
    }

    static final class Side {
        final Object visitedMap;
        final Method hasFlags;
        final Field visited, minX, minY, gridMinX, gridMinY, gridMaxX, gridMaxY;
        final Object grid;
        final java.lang.invoke.MethodHandle fastHandle;

        Side(Class<?> cls) throws Exception {
            Field uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            sun.misc.Unsafe u = (sun.misc.Unsafe) uf.get(null);
            visitedMap = u.allocateInstance(cls);
            hasFlags = cls.getDeclaredMethod("hasFlags", int.class, int.class, int.class, int.class, int.class, boolean.class);
            hasFlags.setAccessible(true);
            fastHandle = java.lang.invoke.MethodHandles.lookup().unreflect(hasFlags)
                .asType(java.lang.invoke.MethodType.methodType(boolean.class, Object.class, int.class, int.class, int.class, int.class, int.class, boolean.class));
            visited = cls.getDeclaredField("visited");
            minX = cls.getDeclaredField("minX");
            minY = cls.getDeclaredField("minY");
            for (Field f : new Field[] {visited, minX, minY}) f.setAccessible(true);
            ClassLoader l = cls.getClassLoader();
            Class<?> world = Class.forName("zombie.iso.IsoWorld", true, l), gridCls = Class.forName("zombie.iso.IsoMetaGrid", true, l);
            Object wobj = world.getConstructor().newInstance();
            grid = gridCls.getConstructor().newInstance();
            world.getField("metaGrid").set(wobj, grid);
            world.getField("instance").set(null, wobj);
            gridMinX = gridCls.getField("minX");
            gridMinY = gridCls.getField("minY");
            gridMaxX = gridCls.getField("maxX");
            gridMaxY = gridCls.getField("maxY");
        }

        void set(int mx, int my, int w, int h, byte[] v) throws Exception {
            visited.set(visitedMap, v);
            minX.setInt(visitedMap, mx);
            minY.setInt(visitedMap, my);
            gridMinX.setInt(grid, 1000);
            gridMinY.setInt(grid, -7);
            gridMaxX.setInt(grid, 1000 + w - 1);
            gridMaxY.setInt(grid, -7 + h - 1);
        }

        String call(int x1, int y1, int x2, int y2, int flags, boolean any) {
            try {
                return String.valueOf(hasFlags.invoke(visitedMap, x1, y1, x2, y2, flags, any));
            } catch (java.lang.reflect.InvocationTargetException e) {
                return e.getCause().getClass().getName();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        boolean fast(int x1, int y1, int x2, int y2) throws Throwable {
            return (boolean) fastHandle.invokeExact(visitedMap, x1, y1, x2, y2, 3, true);
        }
    }
}
