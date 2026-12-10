package com.pzoptimizer;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

// Offline check for ZombieOutfitsAhead: the sceneCullZombies patch applies once on top of the other two cull patches
// (same order as PZOptimAgent) and the result passes the verifier inside a loader that holds the whole game; every
// outfit table in DEFS has a boolean dirty and a checkDirty() with the static-ness bindDefs expects.
public class OutfitsAheadTest {
    static final String OWNER = "zombie/iso/IsoWorld";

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
        ClassLoader cl = OutfitsAheadTest.class.getClassLoader();
        byte[] b = stock;
        byte[] cm = AsmSupport.transform(b.clone(), cl, "test", CullScoreMemo::patchSceneCull);
        if (cm != null) b = cm;
        byte[] ax = AsmSupport.transform(b.clone(), cl, "test", AnimSkipExempt::patch);
        if (ax != null) b = ax;
        byte[] patched = AsmSupport.transform(b.clone(), cl, "test", ZombieOutfitsAhead::patch);
        if (patched == null) throw new AssertionError("patch did not apply to " + jar);
        if (AsmSupport.transform(patched.clone(), cl, "test", ZombieOutfitsAhead::patch) != null) {
            throw new AssertionError("patch applied twice");
        }
        System.out.println("cull memo " + (cm != null) + ", anim skip " + (ax != null) + ", outfits ahead true");

        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(jar).toURI().toURL());
        try (Loader loader = new Loader(urls.toArray(new URL[0]), patched)) {
            try {
                Class.forName(OWNER.replace('/', '.'), true, loader);
            } catch (SecurityException | LinkageError e) {
                if (!(e instanceof NoClassDefFoundError) && !(e instanceof ExceptionInInitializerError)) {
                    throw new AssertionError("patched IsoWorld did not link", e);
                }
            } catch (Throwable expected) {
                // Static init needs a running game; verification happens before it
            }
            if (!loader.definedPatched) throw new AssertionError("patched class never defined");
            Class.forName("com.pzoptimizer.ZombieOutfitsAhead", false, loader);
            for (String[] d : ZombieOutfitsAhead.DEFS) {
                Class<?> c = Class.forName(d[0], false, loader);
                if (c.getDeclaredField("dirty").getType() != boolean.class) throw new AssertionError(d[0] + ".dirty isn't a boolean");
                var m = c.getDeclaredMethod("checkDirty");
                if (Modifier.isStatic(m.getModifiers()) != (d[1] == null)) throw new AssertionError(d[0] + ".checkDirty static-ness");
                if (d[1] != null && c.getField(d[1]).getType() != c) throw new AssertionError(d[0] + "." + d[1]);
            }
        }
        System.out.println("outfits ahead patch OK on " + jar);
    }

    static final class Loader extends URLClassLoader {
        final byte[] patched;
        boolean definedPatched;

        Loader(URL[] urls, byte[] patched) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.patched = patched;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.equals(OWNER.replace('/', '.'))) {
                definedPatched = true;
                return defineClass(name, patched, 0, patched.length);
            }
            return super.findClass(name);
        }
    }
}
