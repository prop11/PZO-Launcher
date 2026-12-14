package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.ClassReader;
import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

// Offline check for the HotPathTrims sleep check and inventory draw loops: both patches apply once, the patched
// classes pass the verifier inside a loader that holds the whole game, both loops get their guard, and the item check
// passes every IUpdater class of the jar but catches one a mod could add.
public class HotPathTrimsTest {
    static final String PLAYER = "zombie/characters/IsoPlayer";
    static final String CHARACTER = "zombie/characters/IsoGameCharacter";

    public static void main(String[] a) {
        try {
            check(a);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    static byte[] read(ZipFile z, String name) throws Exception {
        try (InputStream in = z.getInputStream(z.getEntry(name + ".class"))) {
            return in.readAllBytes();
        }
    }

    static byte[] once(byte[] stock, AsmSupport.NodeTransform t, String what) {
        ClassLoader l = HotPathTrimsTest.class.getClassLoader();
        byte[] p = AsmSupport.transform(stock.clone(), l, "test", t);
        if (p == null) throw new AssertionError(what + " did not apply");
        if (AsmSupport.transform(p.clone(), l, "test", t) != null) throw new AssertionError(what + " applied twice");
        return p;
    }

    static int guards(byte[] cls, String method) {
        ClassNode n = new ClassNode();
        new ClassReader(cls).accept(n, 0);
        int c = 0;
        for (MethodNode m : n.methods) {
            if (!m.name.equals(method)) continue;
            for (AbstractInsnNode i = m.instructions.getFirst(); i != null; i = i.getNext()) {
                if (i instanceof MethodInsnNode mi && mi.owner.equals("com/pzoptimizer/HotPathTrims")
                        && (mi.name.equals("skipItemUpdaters") || mi.name.equals("nobodyAsleep"))) c++;
            }
        }
        return c;
    }

    static void check(String[] a) throws Throwable {
        String jar = a[0];
        Map<String, byte[]> patched = new HashMap<>();
        int implementors = 0;
        try (ZipFile z = new ZipFile(jar)) {
            patched.put(PLAYER, once(read(z, PLAYER), HotPathTrims::patchPlayer, "IsoPlayer sleep check"));
            patched.put(CHARACTER, once(read(z, CHARACTER), HotPathTrims::patchCharacterUpdaters, "IsoGameCharacter draw loops"));
            if (guards(patched.get(PLAYER), "allPlayersAsleep") != 1) throw new AssertionError("allPlayersAsleep guard count");
            if (guards(patched.get(CHARACTER), "render") != 1) throw new AssertionError("render loop guard count");
            if (guards(patched.get(CHARACTER), "renderlast") != 1) throw new AssertionError("renderlast loop guard count");

            // the agent's order: every other IsoGameCharacter edit first, the draw loops last
            byte[] chain = read(z, CHARACTER);
            ClassLoader l = HotPathTrimsTest.class.getClassLoader();
            AsmSupport.NodeTransform[] before = {GameThreadPatches::patchStateMachineComponent, ActionParallel::patchCharacter,
                SilentZombieAudio::patchCharacter, HiddenZombiePosesPatch::patchCharacter, ZombieImpostorPatch::patchCharacter};
            for (AsmSupport.NodeTransform t : before) {
                byte[] next = AsmSupport.transform(chain.clone(), l, "chain", t);
                if (next != null) chain = next;
            }
            byte[] chained = once(chain, HotPathTrims::patchCharacterUpdaters, "draw loops after the other edits");
            if (guards(chained, "render") != 1 || guards(chained, "renderlast") != 1) throw new AssertionError("chained guard count");
            patched.put(CHARACTER, chained);

            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                ZipEntry ze = e.nextElement();
                if (!ze.getName().endsWith(".class")) continue;
                byte[] b;
                try (InputStream in = z.getInputStream(ze)) {
                    b = in.readAllBytes();
                }
                String name = ze.getName().substring(0, ze.getName().length() - 6);
                ClassReader r = new ClassReader(b);
                for (String i : r.getInterfaces()) if (i.equals("zombie/interfaces/IUpdater")) implementors++;
                HotPathTrims.noteClass(name, b);
                if (HotPathTrims.updaterDraws) throw new AssertionError("stock class failed the item check: " + name);
            }
        }
        if (implementors < 4) throw new AssertionError("expected the 4 stock IUpdater items, saw " + implementors);

        // a mod's item that can be extended
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "mod/ModItem", null, "zombie/inventory/InventoryItem",
            new String[] {"zombie/interfaces/IUpdater"});
        cw.visitEnd();
        HotPathTrims.noteClass("mod/ModItem", cw.toByteArray());
        if (!HotPathTrims.updaterDraws) throw new AssertionError("extendable mod item not caught");

        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(jar).toURI().toURL());
        for (String owner : new String[] {PLAYER, CHARACTER}) {
            try (Loader loader = new Loader(urls.toArray(new URL[0]), patched)) {
                try {
                    Class.forName(owner.replace('/', '.'), true, loader);
                } catch (SecurityException | LinkageError e) {
                    if (e instanceof VerifyError || e instanceof ClassFormatError) throw new AssertionError(owner + " did not verify", e);
                } catch (Throwable expected) {
                    // static init needs a running game; verification happens before it
                }
                if (!loader.defined.contains(owner)) throw new AssertionError(owner + " patched class never defined");
            }
        }
        System.out.println("hotpathtrims OK on " + jar + " (" + implementors + " IUpdater items)");
    }

    static final class Loader extends URLClassLoader {
        final Map<String, byte[]> patched;
        final java.util.Set<String> defined = new java.util.HashSet<>();

        Loader(URL[] urls, Map<String, byte[]> patched) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.patched = patched;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] b = patched.get(name.replace('.', '/'));
            if (b != null) {
                defined.add(name.replace('.', '/'));
                return defineClass(name, b, 0, b.length);
            }
            return super.findClass(name);
        }
    }
}
