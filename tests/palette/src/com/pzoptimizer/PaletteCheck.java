package com.pzoptimizer;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.Random;
import org.lwjgl.util.vector.Matrix4f;
import zombie.core.rendering.ShaderPropertyBlock;
import zombie.core.skinnedmodel.advancedanimation.AnimatedModel;

/**
 * PalettePatch replaces both loops, and the replacements leave buffers, positions and matrices exactly as the stock
 * loops do: random palettes, the patched init() itself, null slots, a Matrix4f subclass, too little room, a count
 * past the array, and switched off. Also checks recovery from a reused undersized shader palette.
 */
public final class PaletteCheck {

    static int bad;

    static void report(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) bad++;
    }

    static FloatBuffer buffer(int floats) {
        return ByteBuffer.allocateDirect(floats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    static Matrix4f random(Random r) {
        Matrix4f m = new Matrix4f();
        FloatBuffer f = buffer(16);
        for (int i = 0; i < 16; i++) f.put(r.nextFloat() * 200f - 100f);
        f.flip();
        m.load(f);
        return m;
    }

    static float[] contents(FloatBuffer b) {
        float[] f = new float[b.capacity()];
        for (int i = 0; i < f.length; i++) f[i] = b.get(i);
        return f;
    }

    static String fields(Matrix4f[] m, int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append(m[i] == null ? "null" : m[i].toString()).append('|');
        return s.toString();
    }

    static final class Sub extends Matrix4f {}

    static Matrix4f[] fresh(int n) {
        Matrix4f[] m = new Matrix4f[n];
        for (int i = 0; i < n; i++) m[i] = new Matrix4f();
        return m;
    }

    static String outcome(Runnable r) {
        try {
            r.run();
            return "ok";
        } catch (Throwable t) {
            return t.getClass().getSimpleName();
        }
    }

    public static void main(String[] args) throws Exception {
        boolean ok = PaletteAgent.failure == null && PaletteAgent.patched != null && PaletteAgent.which == 3;
        report(ok, "both palette loops patched and verified (which=" + PaletteAgent.which
            + (PaletteAgent.failure == null ? "" : ", " + PaletteAgent.failure) + ")");
        if (PaletteAgent.patched != null) {
            String text = new String(PaletteAgent.patched, java.nio.charset.StandardCharsets.ISO_8859_1);
            report(text.contains("storeAll") && text.contains("loadShaderPalette"), "patched class calls storeAll and loadShaderPalette");
        }

        Random r = new Random(7);
        long cases = 0, wrong = 0;
        for (int step = 0; step < 4000; step++) {
            int n = r.nextInt(70);
            Matrix4f[] src = new Matrix4f[n];
            for (int i = 0; i < n; i++) src[i] = random(r);
            int kind = r.nextInt(12);
            if (kind == 0 && n > 0) src[r.nextInt(n)] = null;
            if (kind == 1 && n > 0) {
                Sub s = new Sub();
                s.load(random(r));
                src[r.nextInt(n)] = s;
            }
            int cap = kind == 2 ? Math.max(0, n * 16 - 1 - r.nextInt(20)) : n * 16 + r.nextInt(40);
            PaletteBuffers.active = r.nextInt(10) != 0;
            // store
            FloatBuffer a = buffer(cap), b = buffer(cap);
            int pos = kind == 3 ? Math.min(cap, r.nextInt(8)) : 0;
            a.position(pos);
            b.position(pos);
            String ea = outcome(() -> { for (int i = 0; i < src.length; i++) src[i].store(a); });
            String eb = outcome(() -> PaletteBuffers.storeAll(src, b));
            cases++;
            boolean same = ea.equals(eb) && a.position() == b.position()
                && (!ea.equals("ok") || Arrays.equals(contents(a), contents(b)));
            if (!same) {
                wrong++;
                if (wrong <= 3) System.out.println("  store step " + step + ": " + ea + "/" + eb + " pos " + a.position() + "/" + b.position());
            }
            // load
            int count = kind == 4 ? n + 1 + r.nextInt(3) : (n == 0 ? 0 : r.nextInt(n + 1));
            FloatBuffer data = buffer(Math.max(cap, 1));
            for (int i = 0; i < data.capacity(); i++) data.put(i, r.nextFloat());
            Matrix4f[] x = new Matrix4f[n], y = new Matrix4f[n];
            for (int i = 0; i < n; i++) {
                boolean sub = src[i] instanceof Sub;
                x[i] = src[i] == null ? null : sub ? new Sub() : new Matrix4f();
                y[i] = src[i] == null ? null : sub ? new Sub() : new Matrix4f();
            }
            FloatBuffer da = data.duplicate(), db = data.duplicate();
            da.limit(Math.min(cap, da.capacity()));
            db.limit(Math.min(cap, db.capacity()));
            final int c = count;
            String la = outcome(() -> { for (int i = 0; i < c; i++) x[i].load(da); });
            String lb = outcome(() -> PaletteBuffers.loadAll(y, db, c));
            cases++;
            same = la.equals(lb) && da.position() == db.position() && (!la.equals("ok") || fields(x, n).equals(fields(y, n)));
            if (!same) {
                wrong++;
                if (wrong <= 3) System.out.println("  load step " + step + ": " + la + "/" + lb + " pos " + da.position() + "/" + db.position());
            }
        }
        PaletteBuffers.active = true;
        report(wrong == 0, cases + " store/load cases, " + wrong + " different from the stock loops (same floats, positions, exceptions)");

        // The patched init() itself: it loads the palette into the MatrixPalette array before touching modelInstance
        AnimatedModel.AnimatedModelInstanceRenderData d = new AnimatedModel.AnimatedModelInstanceRenderData();
        Field valid = d.getClass().getDeclaredField("matrixPaletteValid");
        valid.setAccessible(true);
        long initWrong = 0;
        for (int t = 0; t < 200; t++) {
            int n = 1 + r.nextInt(60);
            Matrix4f[] want = new Matrix4f[n];
            FloatBuffer pal = buffer(960);
            for (int i = 0; i < n; i++) (want[i] = random(r)).store(pal);
            pal.flip();
            Matrix4f[] bones = new Matrix4f[60];
            for (int i = 0; i < 60; i++) bones[i] = new Matrix4f();
            ShaderPropertyBlock props = d.properties;
            props.SetMatrix4Array("MatrixPalette", bones);
            Matrix4f[] live = props.GetParameter("MatrixPalette").GetMatrix4Array();
            d.matrixPalette = pal;
            valid.setBoolean(d, true);
            try {
                d.init();
            } catch (NullPointerException expected) {
                // modelInstance is null; the palette part ran first
            }
            // Stock reads limit() / 64 bones: limit counts floats, so only a quarter of the palette. Kept as is.
            int loaded = pal.limit() / 64;
            if (!fields(live, loaded).equals(fields(want, loaded)) || !fields(live, 60).substring(fields(live, loaded).length()).equals(fields(fresh(60 - loaded), 60 - loaded))
                    || pal.position() != 0) {
                if (initWrong++ == 0) System.out.println("  init: pos " + pal.position() + " same array " + (live == bones)
                    + " got " + fields(live, 1) + " want " + fields(want, 1));
            }
        }
        report(initWrong == 0, "patched init() filled the shader's bone array exactly as stock for 200 palettes (" + initWrong + " wrong)");

        // Instanced drawing can leave a shorter palette on a pooled render-data object.
        for (boolean active : new boolean[] {true, false}) {
            PaletteBuffers.active = active;
            FloatBuffer oldPalette = buffer(35 * 16);
            d.properties.SetMatrix4Array("MatrixPalette", oldPalette);
            Matrix4f[] previous = d.properties.GetParameter("MatrixPalette").GetMatrix4Array();
            FloatBuffer pal = buffer(36 * 64);
            Matrix4f[] want = new Matrix4f[36];
            for (int i = 0; i < pal.capacity() / 16; i++) {
                Matrix4f bone = random(r);
                bone.store(pal);
                if (i < want.length) want[i] = bone;
            }
            pal.flip();
            d.matrixPalette = pal;
            String result = outcome(d::init);
            Matrix4f[] live = d.properties.GetParameter("MatrixPalette").GetMatrix4Array();
            report(previous.length == 35 && result.equals("NullPointerException") && pal.position() == 0
                    && live.length >= want.length && fields(live, want.length).equals(fields(want, want.length)),
                "patched init() replaces the 35-slot palette and loads all 36 requested matrices (bulk=" + active + ", " + result + ")");
        }
        PaletteBuffers.active = true;

        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        System.exit(bad == 0 ? 0 : 1);
    }
}
