package com.pzoptimizer;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.zip.ZipFile;

// Offline check for SpriteQuadWriter and AhriSpritePacker: each RingBuffer.add runs in its own loader with the
// whole game, fed the same random sprites (missing textures, flips, single colour, matching and different corner
// colours, style changes) into native-order direct buffers: the vertex bytes, index bytes, cursors and runs must match.
public class SpriteQuadTest {
    static final String OWNER = "zombie/core/SpriteRenderer$RingBuffer";

    public static void main(String[] a) {
        try {
            check(a);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    static void check(String[] a) throws Throwable {
        String jar = a[0];
        byte[] stock;
        try (ZipFile z = new ZipFile(jar); InputStream in = z.getInputStream(z.getEntry(OWNER + ".class"))) {
            stock = in.readAllBytes();
        }
        byte[] patched = AsmSupport.transform(stock.clone(), SpriteQuadTest.class.getClassLoader(), "test", SpriteQuadWriterPatch::patch);
        if (patched == null) throw new AssertionError("patch did not apply to " + jar);
        byte[] ahri = Boolean.getBoolean("pzo.test.ahriSpritePacker") ? patchAhri(stock, jar) : null;
        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(jar).toURI().toURL());
        URL[] u = urls.toArray(new URL[0]);
        try (Loader ls = new Loader(u, stock); Loader lp = new Loader(u, patched);
                Loader la = ahri == null ? null : new Loader(u, ahri)) {
            Side s = new Side(ls), p = new Side(lp), nativePacker = la == null ? null : new Side(la);
            Random r = new Random(5);
            long sprites = 0;
            for (int round = 0; round < 400; round++) {
                ByteOrder order = round % 10 == 1 ? otherOrder() : ByteOrder.nativeOrder();
                int offset = switch (round % 10) {
                    case 2 -> 1;
                    case 4 -> 2;
                    default -> 0;
                };
                boolean direct = round % 10 != 3;
                s.reset(order, offset, direct);
                p.reset(order, offset, direct);
                long seed = r.nextLong();
                int n = 1 + r.nextInt(1500);
                s.feed(new Random(seed), n);
                p.feed(new Random(seed), n);
                String why = s.diff(p);
                if (why != null) throw new AssertionError("SpriteQuadWriter round " + round + ": " + why);
                if (nativePacker != null) {
                    nativePacker.reset(order, offset, direct);
                    nativePacker.feed(new Random(seed), n);
                    why = s.diff(nativePacker);
                    if (why != null) throw new AssertionError("Ahri round " + round + ": " + why);
                    nativePacker.verifyBuiltRanges();
                }
                sprites += n;
            }
            System.out.println("spritequad OK: " + sprites + " sprites per writer, same bytes, cursors and runs"
                + (nativePacker == null ? "" : " including Ahri") + " on " + jar);
        }
    }

    private static byte[] patchAhri(byte[] stock, String jar) {
        ClassLoader loader = SpriteQuadTest.class.getClassLoader();
        byte[] backend = SpriteOpenGLBackendPatch.transform(stock, loader);
        if (backend == null) throw new AssertionError("Ahri sprite backend did not apply to " + jar);
        byte[] packed = SpriteQuadWriterPatch.transformAhri(backend, loader);
        if (packed == null) throw new AssertionError("Ahri sprite packer did not apply to " + jar);
        System.setProperty("pzo.ahriSpriteBuildRanges", "true");
        byte[] ranges = AhriSpriteShaderPatch.transform(stock, packed, loader);
        if (ranges == null) throw new AssertionError("Ahri sprite shader did not apply to " + jar);
        return ranges;
    }

    private static ByteOrder otherOrder() {
        return ByteOrder.nativeOrder() == ByteOrder.BIG_ENDIAN ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN;
    }

    static final class Side {
        final Object ring;
        final Class<?> ringCls, drawCls, styleIface, texCls;
        final Method add;
        final Field vertices, indices, vertexCursor, indexCursor, numRuns, stateRun, bufVerts, bufIdx, currentRun;
        final Field[] drawFields;
        final Object[] styles;
        final Object[] textures;
        final Constructor<?> drawCtor;
        ByteBuffer vb, ib;

        Side(ClassLoader l) throws Throwable {
            ringCls = Class.forName(OWNER.replace('/', '.'), false, l);
            drawCls = Class.forName("zombie.core.textures.TextureDraw", true, l);
            styleIface = Class.forName("zombie.core.Styles.Style", false, l);
            texCls = Class.forName("zombie.core.textures.Texture", false, l);
            Constructor<?> rc = ringCls.getDeclaredConstructor();
            rc.setAccessible(true);
            ring = rc.newInstance();
            add = ringCls.getDeclaredMethod("add", drawCls, drawCls, styleIface);
            add.setAccessible(true);
            vertices = f(ringCls, "currentVertices");
            indices = f(ringCls, "currentIndices");
            vertexCursor = f(ringCls, "vertexCursor");
            indexCursor = f(ringCls, "indexCursor");
            numRuns = f(ringCls, "numRuns");
            stateRun = f(ringCls, "stateRun");
            bufVerts = f(ringCls, "bufferSizeInVertices");
            bufIdx = f(ringCls, "indexBufferSize");
            currentRun = f(ringCls, "currentRun");
            String[] names = {"x0", "y0", "x1", "y1", "x2", "y2", "x3", "y3", "u0", "v0", "u1", "v1", "u2", "v2", "u3", "v3",
                "tex1U0", "tex1V0", "tex1U1", "tex1V1", "tex1U2", "tex1V2", "tex1U3", "tex1V3",
                "tex2U0", "tex2V0", "tex2U1", "tex2V1", "tex2U2", "tex2V2", "tex2U3", "tex2V3"};
            drawFields = new Field[names.length];
            for (int i = 0; i < names.length; i++) drawFields[i] = f(drawCls, names[i]);
            drawCtor = drawCls.getDeclaredConstructor();
            drawCtor.setAccessible(true);
            styles = new Object[] {
                Class.forName("zombie.core.Styles.TransparentStyle", true, l).getField("instance").get(null),
                Class.forName("zombie.core.Styles.AdditiveStyle", true, l).getField("instance").get(null),
            };
            // Textures are only compared by identity here
            Field uf = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            Object unsafe = uf.get(null);
            Method alloc = unsafe.getClass().getMethod("allocateInstance", Class.class);
            textures = new Object[] {alloc.invoke(unsafe, texCls), alloc.invoke(unsafe, texCls), alloc.invoke(unsafe, texCls)};
        }

        static Field f(Class<?> c, String n) throws NoSuchFieldException {
            Field x = c.getDeclaredField(n);
            x.setAccessible(true);
            return x;
        }

        void reset(ByteOrder order, int offset, boolean direct) throws Throwable {
            vb = allocate(1 << 20, order, offset == 2 ? 0 : offset, direct);
            ib = allocate(1 << 19, order, offset, direct);
            vertices.set(ring, vb.asFloatBuffer());
            indices.set(ring, ib.asShortBuffer());
            vertexCursor.setInt(ring, 0);
            indexCursor.setInt(ring, 0);
            numRuns.setInt(ring, 0);
            currentRun.set(ring, null);
            bufVerts.setLong(ring, (1 << 20) / 36);
            bufIdx.setLong(ring, (1 << 20) / 36 * 3);
            Class<?> runCls = stateRun.getType().getComponentType();
            Constructor<?> c = runCls.getDeclaredConstructor(ringCls);
            c.setAccessible(true);
            Object[] runs = (Object[]) java.lang.reflect.Array.newInstance(runCls, 5000);
            for (int i = 0; i < runs.length; i++) runs[i] = c.newInstance(ring);
            stateRun.set(ring, runs);
        }

        private static ByteBuffer allocate(int size, ByteOrder order, int offset, boolean direct) {
            ByteBuffer bytes = direct ? ByteBuffer.allocateDirect(size + offset) : ByteBuffer.allocate(size + offset);
            return bytes.position(offset).slice().order(order);
        }

        void feed(Random r, int n) throws Throwable {
            Object prev = null;
            for (int k = 0; k < n; k++) {
                Object d = drawCtor.newInstance();
                for (Field x : drawFields) x.setFloat(d, r.nextInt(10) == 0 ? -0.0f : (r.nextFloat() - 0.5f) * 4000f);
                drawCls.getField("tex").set(d, r.nextInt(12) == 0 ? null : textures[r.nextInt(3)]);
                drawCls.getField("tex1").set(d, r.nextInt(3) == 0 ? textures[r.nextInt(3)] : null);
                drawCls.getField("tex2").set(d, r.nextInt(5) == 0 ? textures[r.nextInt(3)] : null);
                drawCls.getField("flipped").setBoolean(d, r.nextInt(6) == 0);
                drawCls.getField("singleCol").setBoolean(d, r.nextInt(4) == 0);
                int c0 = r.nextInt();
                drawCls.getField("col0").setInt(d, c0);
                drawCls.getField("col1").setInt(d, r.nextInt());
                drawCls.getField("col2").setInt(d, r.nextBoolean() ? c0 : r.nextInt());
                drawCls.getField("col3").setInt(d, r.nextInt());
                drawCls.getField("z").setFloat(d, Float.intBitsToFloat(c0));
                drawCls.getField("chunkDepth").setFloat(d, Float.intBitsToFloat(~c0));
                drawCls.getField("useAttribArray").setByte(d, (byte) c0);
                Object style = r.nextInt(8) == 0 ? null : styles[r.nextInt(styles.length)];
                add.invoke(ring, d, prev, style);
                prev = d;
            }
        }

        void verifyBuiltRanges() throws Throwable {
            Class<?> headers = Class.forName("com.pzoptimizer.AhriSpriteShader$BuiltRanges", true, ringCls.getClassLoader());
            Method covers = headers.getDeclaredMethod("covers", ringCls, int.class);
            covers.setAccessible(true);
            int runs = numRuns.getInt(ring);
            boolean complete = (boolean) covers.invoke(null, ring, runs);
            Object[] recorded = (Object[]) f(headers, "identities").get(null);
            if (complete != (runs <= recorded.length)) throw new AssertionError("wrong sprite range coverage");
            if (!complete) return;
            byte[] attributes = (byte[]) f(headers, "attributes").get(null);
            int[] starts = (int[]) f(headers, "starts").get(null);
            float[] depths = (float[]) f(headers, "depths").get(null);
            float[] chunkDepths = (float[]) f(headers, "chunkDepths").get(null);
            Object[] actual = (Object[]) stateRun.get(ring);
            Class<?> type = stateRun.getType().getComponentType();
            Field style = f(type, "style"), tex1 = f(type, "texture1"), tex2 = f(type, "texture2");
            Field attrib = f(type, "useAttribArray"), start = f(type, "startIndex");
            Field depth = f(type, "z"), chunkDepth = f(type, "chunkDepth");
            for (int i = 0; i < runs; i++) {
                Object run = actual[i];
                boolean eligible = style.get(run) == styles[0] && tex1.get(run) == null && tex2.get(run) == null;
                if (recorded[i] != (eligible ? run : null)) throw new AssertionError("wrong sprite range identity at " + i);
                if (!eligible) continue;
                if (attributes[i] != attrib.getByte(run) || starts[i] != start.getInt(run)
                        || Float.floatToRawIntBits(depths[i]) != Float.floatToRawIntBits(depth.getFloat(run))
                        || Float.floatToRawIntBits(chunkDepths[i]) != Float.floatToRawIntBits(chunkDepth.getFloat(run))) {
                    throw new AssertionError("sprite range header differs from the ring at " + i);
                }
            }
            Class<?> shader = headers.getDeclaringClass();
            shader.getMethod("resetBuiltRanges", ringCls).invoke(null, ring);
            if ((boolean) covers.invoke(null, ring, runs)) throw new AssertionError("reset retained sprite ranges");
        }

        String diff(Side o) throws Throwable {
            FloatBuffer fa = (FloatBuffer) vertices.get(ring), fb = (FloatBuffer) o.vertices.get(o.ring);
            ShortBuffer sa = (ShortBuffer) indices.get(ring), sb = (ShortBuffer) o.indices.get(o.ring);
            if (fa.position() != fb.position()) return "vertex position " + fa.position() + " vs " + fb.position();
            if (sa.position() != sb.position()) return "index position " + sa.position() + " vs " + sb.position();
            byte[] x = new byte[fa.position() * 4], y = new byte[fb.position() * 4];
            vb.get(0, x);
            o.vb.get(0, y);
            if (!Arrays.equals(x, y)) return "vertex bytes differ at " + Arrays.mismatch(x, y);
            byte[] i = new byte[sa.position() * 2], j = new byte[sb.position() * 2];
            ib.get(0, i);
            o.ib.get(0, j);
            if (!Arrays.equals(i, j)) return "index bytes differ at " + Arrays.mismatch(i, j);
            Field[] mine = {vertexCursor, indexCursor, numRuns}, theirs = {o.vertexCursor, o.indexCursor, o.numRuns};
            for (int k = 0; k < mine.length; k++) {
                if (mine[k].getInt(ring) != theirs[k].getInt(o.ring)) return mine[k].getName() + " " + mine[k].getInt(ring) + " vs " + theirs[k].getInt(o.ring);
            }
            Object[] ra = (Object[]) stateRun.get(ring), rb = (Object[]) o.stateRun.get(o.ring);
            int runs = numRuns.getInt(ring);
            for (int k = 0; k < runs; k++) {
                for (String n : new String[] {"start", "length", "startIndex", "endIndex"}) {
                    Field fa2 = f(ra[k].getClass(), n), fb2 = f(rb[k].getClass(), n);
                    if (fa2.getInt(ra[k]) != fb2.getInt(rb[k])) return "run " + k + " " + n;
                }
            }
            if (fa.position() == 0) return "nothing written";
            return null;
        }
    }

    static final class Loader extends URLClassLoader {
        final byte[] ring;

        Loader(URL[] urls, byte[] ring) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.ring = ring;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.equals(OWNER.replace('/', '.'))) return defineClass(name, ring, 0, ring.length);
            return super.findClass(name);
        }
    }
}
