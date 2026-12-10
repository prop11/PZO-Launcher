package com.pzoptimizer;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

// Offline check for ZombieImpostor: the IsoGameCharacter.render patch applies once and the patched class passes the
// verifier inside a loader that holds the whole game; ZombieImpostor's private field and class names all resolve.
public class ImpostorTest {
    static final String OWNER = "zombie/characters/IsoGameCharacter";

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
        byte[] patched = AsmSupport.transform(stock.clone(), ImpostorTest.class.getClassLoader(), "test", ZombieImpostorPatch::patchCharacter);
        if (patched == null) throw new AssertionError("patch did not apply to " + jar);
        if (AsmSupport.transform(patched.clone(), ImpostorTest.class.getClassLoader(), "test", ZombieImpostorPatch::patchCharacter) != null) {
            throw new AssertionError("patch applied twice");
        }

        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(jar).toURI().toURL());
        try (Loader loader = new Loader(urls.toArray(new URL[0]), patched)) {
            try {
                Class.forName(OWNER.replace('/', '.'), true, loader);
            } catch (SecurityException | LinkageError e) {
                if (!(e instanceof NoClassDefFoundError) && !(e instanceof ExceptionInInitializerError)) {
                    throw new AssertionError("patched IsoGameCharacter did not link", e);
                }
            } catch (Throwable expected) {
                // Static init needs a running game; verification happens before it
            }
            if (!loader.definedPatched) throw new AssertionError("patched class never defined");
            Class.forName("com.pzoptimizer.ZombieImpostor$Fields", true, loader);
        }
        System.out.println("impostor patch OK on " + jar);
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
