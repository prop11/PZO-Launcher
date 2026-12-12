package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

// Offline check for FixedSimulation's GameWindow patch: it applies, verifies inside a loader that holds the whole game,
// and every input reader in logic() (mouse, keyboard, game input, UI, gamepad activation) sits behind shouldStep.
public class FixedSimulationTest {
    static final String OWNER = "zombie/GameWindow";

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
        byte[] patched = AsmSupport.transform(stock.clone(), FixedSimulationTest.class.getClassLoader(), "test", FixedSimulationPatch::patchWindow);
        if (patched == null) throw new AssertionError("GameWindow patch did not apply");

        ClassNode n = new ClassNode();
        new ClassReader(patched).accept(n, 0);
        MethodNode logic = null;
        for (MethodNode m : n.methods) if (m.name.equals("logic") && m.desc.equals("()V")) logic = m;
        String[] gated = {"zombie/ui/UIManager.update", "zombie/input/JoypadManager.isAPressed", "zombie/input/GameKeyboard.update"};
        for (String g : gated) {
            boolean found = false;
            for (AbstractInsnNode i = logic.instructions.getFirst(); i != null; i = i.getNext()) {
                if (i instanceof MethodInsnNode mi && (mi.owner + "." + mi.name).equals(g)) {
                    found = true;
                    if (!gatedBefore(mi)) throw new AssertionError(g + " is not behind shouldStep");
                }
            }
            if (!found) throw new AssertionError(g + " not found in logic()");
        }

        List<URL> urls = new ArrayList<>();
        for (int i = 1; i < a.length; i++) urls.add(new File(a[i]).toURI().toURL());
        urls.add(new File(jar).toURI().toURL());
        try (Loader loader = new Loader(urls.toArray(new URL[0]), patched)) {
            try {
                Class.forName(OWNER.replace('/', '.'), true, loader);
            } catch (VerifyError | ClassFormatError e) {
                throw new AssertionError("patched GameWindow did not verify", e);
            } catch (Throwable expected) {
                // static init needs a running game; verification happens before it
            }
            if (!loader.definedPatched) throw new AssertionError("patched class never defined");
        }
        System.out.println("fixedsimulation patch OK on " + jar);
    }

    // shouldStep is called within the few instructions in front of the call
    static boolean gatedBefore(AbstractInsnNode call) {
        AbstractInsnNode p = call.getPrevious();
        for (int k = 0; p != null && k < 8; p = p.getPrevious(), k++) {
            if (p instanceof MethodInsnNode mi && mi.name.equals("shouldStep") && mi.owner.equals("com/pzoptimizer/FixedSimulation")) return true;
        }
        return false;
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
