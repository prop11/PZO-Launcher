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
        try (Loader loader = new Loader(urls.toArray(new URL[0]), java.util.Map.of(OWNER, patched))) {
            try {
                Class.forName(OWNER.replace('/', '.'), true, loader);
            } catch (VerifyError | ClassFormatError e) {
                throw new AssertionError("patched GameWindow did not verify", e);
            } catch (Throwable expected) {
                // static init needs a running game; verification happens before it
            }
            if (!loader.definedPatched) throw new AssertionError("patched class never defined");
        }
        presses(jar, urls);
        rooms(jar, urls);
        System.out.println("fixedsimulation patch OK on " + jar);
    }

    static final String BUTTONS = "zombie/characters/component/CharacterInputComponent", KEYS = "zombie/input/GameKeyboard";

    // A release and a key press count on the frame that ran the step, not on the ones drawn until the next
    static void presses(String jar, List<URL> urls) throws Throwable {
        byte[] buttons = patch(jar, BUTTONS, FixedSimulationPatch::patchBuildButton), keys = patch(jar, KEYS, FixedSimulationPatch::patchKeyboard);
        try (Loader loader = new Loader(urls.toArray(new URL[0]), java.util.Map.of(BUTTONS, buttons, KEYS, keys))) {
            var unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            unsafe.setAccessible(true);
            var memory = (sun.misc.Unsafe) unsafe.get(null);
            Class<?> type = Class.forName(BUTTONS.replace('/', '.'), false, loader), handler = Class.forName("zombie.characters.TimedInputHandler", false, loader);
            Object who = memory.allocateInstance(type), build = memory.allocateInstance(handler);
            field(handler, "keyReleased").set(build, true);
            memory.putObject(who, memory.objectFieldOffset(type.getDeclaredField("build")), build);
            var step = field(Class.forName("com.pzoptimizer.FixedSimulation", true, loader), "step");
            var released = type.getMethod("isBuildButtonReleased");

            Class<?> keyboard = Class.forName(KEYS.replace('/', '.'), true, loader);
            boolean[] down = new boolean[256];
            down[19] = true;
            field(keyboard, "down").set(null, down);
            field(keyboard, "lastDown").set(null, new boolean[256]);
            var pressed = keyboard.getMethod("isKeyPressed", int.class);
            for (boolean stepped : new boolean[] {true, false}) {
                step.set(null, stepped);
                if (!released.invoke(who).equals(stepped)) throw new AssertionError("build button released, step " + stepped);
                if (!pressed.invoke(null, 19).equals(stepped)) throw new AssertionError("key pressed, step " + stepped);
                if (!keyboard.getMethod("isKeyDown", int.class).invoke(null, 19).equals(true)) throw new AssertionError("held key lost");
            }
        }
        System.out.println("  build button and key presses count once a step");
    }

    static void rooms(String jar, List<URL> urls) throws Throwable {
        String chunk = "zombie/iso/IsoChunk";
        byte[] recalc = AsmSupport.transform(read(jar, chunk), FixedSimulationTest.class.getClassLoader(), "test", ChunkRecalcPoolPatch::patchChunk);
        if (recalc == null) throw new AssertionError("chunk recalc patch did not apply");
        byte[] patched = AsmSupport.transform(recalc, FixedSimulationTest.class.getClassLoader(), "test", RoomBuildingGuard::patchChunk);
        if (patched == null) throw new AssertionError("room guard did not apply");
        try (Loader loader = new Loader(urls.toArray(new URL[0]), java.util.Map.of(chunk, patched))) {
            try {
                Class.forName(chunk.replace('/', '.'), true, loader);
            } catch (VerifyError | ClassFormatError e) {
                throw new AssertionError("patched IsoChunk did not verify", e);
            } catch (Throwable expected) {
                // static init needs a running game
            }
        }
        var list = new ArrayList<Object>();
        if (RoomBuildingGuard.add(list, null) || !list.isEmpty()) throw new AssertionError("null building kept");
        if (!RoomBuildingGuard.add(list, "building") || list.size() != 1) throw new AssertionError("building lost");
        System.out.println("  rooms without a building are skipped");
    }

    static java.lang.reflect.Field field(Class<?> type, String name) throws Exception {
        var f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static byte[] read(String jar, String name) throws Exception {
        try (ZipFile z = new ZipFile(jar); InputStream in = z.getInputStream(z.getEntry(name + ".class"))) {
            return in.readAllBytes();
        }
    }

    static byte[] patch(String jar, String name, AsmSupport.NodeTransform patch) throws Exception {
        byte[] out = AsmSupport.transform(read(jar, name), FixedSimulationTest.class.getClassLoader(), "test", patch);
        if (out == null) throw new AssertionError(name + " patch did not apply");
        return out;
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
        final java.util.Map<String, byte[]> patched;
        boolean definedPatched;

        Loader(URL[] urls, java.util.Map<String, byte[]> patched) {
            super(urls, ClassLoader.getPlatformClassLoader());
            this.patched = patched;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] own = patched.get(name.replace('.', '/'));
            if (own != null) {
                definedPatched = true;
                return defineClass(name, own, 0, own.length);
            }
            return super.findClass(name);
        }
    }
}
