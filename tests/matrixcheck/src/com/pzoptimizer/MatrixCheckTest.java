package com.pzoptimizer;

import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Random;
import java.util.zip.ZipFile;
import org.joml.Matrix4f;

// Offline check for ModelViewCheckPatch / MatrixCheck: the patch applies to the game jar given and the patched class
// verifies and initialises; MatrixCheck.same never says "same" where joml's equals says different, and agrees with
// it on every matrix without NaNs.
public class MatrixCheckTest {
    public static void main(String[] a) throws Exception {
        String jar = a[0];
        byte[] stock;
        try (ZipFile z = new ZipFile(jar); InputStream in = z.getInputStream(z.getEntry(ModelViewCheckPatch.OWNER + ".class"))) {
            stock = in.readAllBytes();
        }
        byte[] patched = AsmSupport.transform(stock, MatrixCheckTest.class.getClassLoader(), "test", ModelViewCheckPatch::patch);
        if (patched == null || !ModelViewCheckPatch.applied) throw new AssertionError("patch did not apply to " + jar);
        String name = ModelViewCheckPatch.OWNER.replace('/', '.');
        ClassLoader parent = MatrixCheckTest.class.getClassLoader();
        ClassLoader child = new URLClassLoader(new URL[0], parent) {
            @Override protected Class<?> loadClass(String n, boolean r) throws ClassNotFoundException {
                if (n.equals(name)) {
                    synchronized (getClassLoadingLock(n)) {
                        Class<?> c = findLoadedClass(n);
                        if (c == null) c = defineClass(n, patched, 0, patched.length);
                        return c;
                    }
                }
                return super.loadClass(n, r);
            }
        };
        Class.forName(name, true, child);
        Random r = new Random(3);
        long same = 0, cases = 0;
        for (int t = 0; t < 400000; t++) {
            Matrix4f x = rnd(r), y = new Matrix4f(x);
            int mode = r.nextInt(4);
            if (mode == 1) set(y, r.nextInt(16), Float.intBitsToFloat(Float.floatToRawIntBits(get(y, 0)) ^ 1));
            if (mode == 2) set(y, r.nextInt(16), -get(y, r.nextInt(16)));
            if (mode == 3) y = rnd(r);
            boolean e = x.equals(y), s = MatrixCheck.same(x, y);
            boolean nan = hasNaN(x) || hasNaN(y);
            if (s && !e) throw new AssertionError("same but joml says different: " + x + " / " + y);
            if (!nan && s != e) throw new AssertionError("differs from joml without NaN: " + x + " / " + y);
            if (s) same++;
            cases++;
        }
        if (MatrixCheck.same(new Matrix4f(), "not a matrix")) throw new AssertionError("non-matrix");
        if (MatrixCheck.same(new Matrix4f(), null)) throw new AssertionError("null");
        MatrixCheck.active = false;
        Matrix4f q = rnd(r);
        if (!MatrixCheck.same(q, new Matrix4f(q))) throw new AssertionError("inactive path");
        System.out.println("matrixcheck PASS: patch applies and verifies on " + jar + "; " + cases + " compares (" + same + " same) consistent with joml");
    }

    static Matrix4f rnd(Random r) {
        Matrix4f m = new Matrix4f();
        for (int i = 0; i < 16; i++) {
            float f = switch (r.nextInt(30)) { case 0 -> Float.NaN; case 1 -> -0.0f; case 2 -> 0.0f; case 3 -> Float.intBitsToFloat(0x7fc00001); default -> r.nextFloat() * 200 - 100; };
            set(m, i, f);
        }
        return m;
    }

    static boolean hasNaN(Matrix4f m) {
        for (int i = 0; i < 16; i++) if (Float.isNaN(get(m, i))) return true;
        return false;
    }

    static float get(Matrix4f m, int i) { return m.get(i / 4, i % 4); }

    static void set(Matrix4f m, int i, float v) { m.set(i / 4, i % 4, v); }
}
