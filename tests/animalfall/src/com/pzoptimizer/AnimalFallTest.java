package com.pzoptimizer;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

// Runs fallenOnKnees and addHole on an IsoAnimal that was never constructed. Stock code throws on its missing fields,
// the patched code has to return before it reads any of them. An IsoPlayer must still go into the game's own code.
public class AnimalFallTest {
    static final String CHARACTER = "zombie/characters/IsoGameCharacter";

    public static void main(String[] a) {
        try {
            check(a);
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    static void check(String[] a) throws Throwable {
        byte[] stock;
        try (ZipFile z = new ZipFile(a[0]); InputStream in = z.getInputStream(z.getEntry(CHARACTER + ".class"))) {
            stock = in.readAllBytes();
        }
        // the agent's order: the fall guard goes on after every other edit
        ClassLoader l = AnimalFallTest.class.getClassLoader();
        byte[] chain = stock;
        AsmSupport.NodeTransform[] all = {GameThreadPatches::patchStateMachineComponent, ActionParallel::patchCharacter,
            SilentZombieAudio::patchCharacter, HiddenZombiePosesPatch::patchCharacter, ZombieImpostorPatch::patchCharacter,
            HotPathTrims::patchCharacterUpdaters};
        for (AsmSupport.NodeTransform t : all) {
            byte[] next = AsmSupport.transform(chain.clone(), l, "chain", t);
            if (next != null) chain = next;
        }
        byte[] patched = AsmSupport.transform(chain.clone(), l, "fall guard", AnimalFallGuard::patchCharacter);
        if (patched == null) throw new AssertionError("the fall guard did not apply");

        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(a[0]).toURI().toURL());
        expect(urls, stock, "animals.IsoAnimal", true, "stock animal");
        expect(urls, patched, "animals.IsoAnimal", false, "patched animal");
        expect(urls, patched, "IsoPlayer", true, "patched player");
        System.out.println("animalfall OK on " + a[0]);
    }

    static void expect(List<URL> urls, byte[] character, String type, boolean gameCodeRuns, String what) throws Throwable {
        try (Loader loader = new Loader(urls.toArray(new URL[0]), character)) {
            Class<?> chr = Class.forName(CHARACTER.replace('/', '.'), false, loader);
            Class<?> part = Class.forName("zombie.characterTextures.BloodBodyPartType", true, loader);
            java.lang.reflect.Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object who = ((sun.misc.Unsafe) f.get(null)).allocateInstance(Class.forName("zombie.characters." + type, false, loader));
            Method knees = chr.getMethod("fallenOnKnees", boolean.class);
            Method hole = chr.getMethod("addHole", part, boolean.class);
            boolean threw = threw(knees, who, true), holeThrew = threw(hole, who, part.getEnumConstants()[0], false);
            if (threw != gameCodeRuns || holeThrew != gameCodeRuns) {
                throw new AssertionError(what + ": fallenOnKnees threw=" + threw + ", addHole threw=" + holeThrew);
            }
            System.out.println("  " + what + ": " + (gameCodeRuns ? "goes into the game's code" : "returns at once"));
        }
    }

    static boolean threw(Method m, Object who, Object... args) throws Exception {
        try {
            Object r = m.invoke(who, args);
            if (r != null && !Boolean.FALSE.equals(r)) throw new AssertionError(m.getName() + " returned " + r);
            return false;
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof NullPointerException)) throw e;
            return true;
        }
    }

    static final class Loader extends URLClassLoader {
        final byte[] character;

        Loader(URL[] urls, byte[] character) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.character = character;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (name.equals(CHARACTER.replace('/', '.'))) return defineClass(name, character, 0, character.length);
            return super.findClass(name);
        }
    }
}
