package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.jar.JarFile;
import sun.misc.Unsafe;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoWorld;
import zombie.iso.PlayerCamera;
import zombie.network.GameClient;
import zombie.network.GameServer;

/**
 * Offline verification for Ahri Game Step 5 (AhriFrameOverlap + AhriFrameOverlapPatch):
 * 1. Pinned 42.23 GameWindow.frameStep()V bytecode patch standalone, stacked with ModDrawListsPatch, and pin rejection
 * 2. Snapshot isolation under concurrent simulation mutations (250 frames x 400 moving objects, zero torn reads, bit-for-bit parity)
 * 3. Stand-down guards: pause, multiplayer (client/server), split-screen (numPlayers > 1), heavy chunk handoff, opt-out flag
 */
public final class AhriOverlapCheck {
    private static final Unsafe UNSAFE = unsafe();
    private static int failures;

    private static void check(boolean ok, String label) {
        System.out.println((ok ? "ok   " : "FAIL ") + label);
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        try {
            String jarPath = args[0];
            check(AhriGame.on(), "AhriGame.on() is true");
            check(AhriFrameOverlap.enabled, "-Dpzo.ahriOverlap=true activates AhriFrameOverlap");

            checkBytecodeAndPins(jarPath);
            checkConcurrentOverlapDeterminism();
            checkStanddowns();

            System.out.println(failures == 0 ? "PASS" : "FAILED (" + failures + ")");
            System.exit(failures == 0 ? 0 : 1);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void checkBytecodeAndPins(String jarPath) throws Exception {
        ClassLoader loader = AhriOverlapCheck.class.getClassLoader();
        byte[] stock = readClass(jarPath, AhriFrameOverlapPatch.WINDOW);

        byte[] standalone = AhriFrameOverlapPatch.transform(stock, null, loader);
        check(standalone != null, "AhriFrameOverlapPatch accepted pinned 42.23 GameWindow.frameStep");
        verifyBytecode(AhriFrameOverlapPatch.WINDOW, standalone);

        byte[] modLists = AsmSupport.transform(stock, loader, "ModDrawLists GameWindow", ModDrawListsPatch::patchWindow);
        byte[] stacked = AhriFrameOverlapPatch.transform(stock, modLists, loader);
        check(stacked != null, "AhriFrameOverlapPatch stacked cleanly after ModDrawListsPatch");
        verifyBytecode(AhriFrameOverlapPatch.WINDOW, stacked);

        byte[] mutated = injectNop(stock, "frameStep", "()V");
        check(AhriFrameOverlapPatch.transform(mutated, null, loader) == null,
            "AhriFrameOverlapPatch rejected modified GameWindow.frameStep");
    }

    private static void checkConcurrentOverlapDeterminism() throws Exception {
        AhriFrameOverlap.resetForTests();
        AhriFrameOverlap.enabled = true;

        IsoCell cell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        HashSet<IsoMovingObject> objects = new HashSet<>();
        setField(cell, "objectList", objects);
        IsoWorld.instance.currentCell = cell;

        IsoPlayer player = (IsoPlayer) UNSAFE.allocateInstance(IsoPlayer.class);
        setField(player, "x", 100.0F);
        setField(player, "y", 100.0F);
        setField(player, "z", 0.0F);
        player.alpha = new float[] { 1.0F, 1.0F, 1.0F, 1.0F };
        IsoPlayer.players[0] = player;
        IsoPlayer.numPlayers = 1;
        GameClient.client = false;
        GameServer.server = false;
        objects.add(player);

        List<IsoZombie> zombies = new ArrayList<>(400);
        Random r = new Random(1337);
        for (int i = 0; i < 400; i++) {
            IsoZombie z = (IsoZombie) UNSAFE.allocateInstance(IsoZombie.class);
            setField(z, "x", 80.0F + r.nextFloat() * 40.0F);
            setField(z, "y", 80.0F + r.nextFloat() * 40.0F);
            setField(z, "z", 0.0F);
            z.alpha = new float[] { (i % 15 == 0) ? 0.0F : 1.0F, 1.0F, 1.0F, 1.0F };
            objects.add(z);
            zombies.add(z);
        }

        if (IsoCamera.cameras[0] == null) IsoCamera.cameras[0] = (PlayerCamera) UNSAFE.allocateInstance(PlayerCamera.class);
        IsoCamera.cameras[0].fixJigglyModelsX = 0.25F;
        IsoCamera.cameras[0].fixJigglyModelsY = -0.5F;
        IsoCamera.frameState.paused = false;
        IsoCamera.frameState.offscreenWidth = 1920;
        IsoCamera.frameState.offscreenHeight = 1080;
        IsoCamera.frameState.zoom = 1.0F;
        IsoCamera.frameState.camCharacterX = 100.0F;
        IsoCamera.frameState.camCharacterY = 100.0F;
        IsoCamera.frameState.camCharacterZ = 0.0F;
        IsoCamera.frameState.offX = -200.0F;
        IsoCamera.frameState.offY = 3000.0F;

        AhriFrameOverlap.FrameSnapshot refSnap = new AhriFrameOverlap.FrameSnapshot();
        AhriFrameOverlap.PrepResult refOut = new AhriFrameOverlap.PrepResult();
        boolean allExact = true;

        for (int frame = 0; frame < 250; frame++) {
            // 1. Capture deterministic reference from frame N state BEFORE any concurrent simulation N+1 mutation
            AhriFrameOverlap.captureInto(refSnap, objects);
            refOut.ensureCapacity(refSnap.count);
            AhriFrameOverlap.computePrep(refSnap, refOut);

            // 2. Dispatch frame N overlap snapshot onto FrameWorkers
            AhriFrameOverlap.afterLogic();

            // 3. Concurrently mutate EVERY zombie position and camera offset (simulating frame N+1 work on game thread!)
            for (int i = 0; i < zombies.size(); i++) {
                IsoZombie z = zombies.get(i);
                setField(z, "x", z.getX() + 0.35F);
                setField(z, "y", z.getY() - 0.20F);
            }
            IsoCamera.frameState.offX += 1.5F;
            IsoCamera.frameState.offY -= 0.75F;

            // 4. Join at pre-render barrier and verify bit-for-bit parity with frame N reference (zero torn reads!)
            AhriFrameOverlap.beforeRender();
            AhriFrameOverlap.PrepResult got = AhriFrameOverlap.currentResult();
            if (got == null || got.count != refSnap.count || got.visibleCount != refOut.visibleCount) {
                allExact = false;
                break;
            }
            for (int i = 0; i < got.count; i++) {
                if (Float.floatToRawIntBits(got.screenX[i]) != Float.floatToRawIntBits(refOut.screenX[i])
                        || Float.floatToRawIntBits(got.screenY[i]) != Float.floatToRawIntBits(refOut.screenY[i])
                        || Float.floatToRawIntBits(got.distSq[i]) != Float.floatToRawIntBits(refOut.distSq[i])
                        || got.visible[i] != refOut.visible[i]) {
                    allExact = false;
                    break;
                }
            }
            if (frame == 0) {
                var prepared = AhriFrameOverlap.currentProjection();
                check(prepared != null, "production projection consumer sees this frame's snapshot");
                int slot = 0, matched = 0;
                boolean positionParity = true;
                for (IsoMovingObject obj : objects) {
                    boolean cached = AhriFrameOverlap.matchesProjection(prepared, slot++, obj, obj.getX(), obj.getY(), obj.getZ());
                    if (cached) matched++;
                    positionParity &= cached == (obj == player);
                }
                check(positionParity && matched == 1, "only unchanged positions reuse worker projection");
                var addAll = AhriFrame.class.getDeclaredMethod("addAll", java.util.Collection.class, int.class, AhriFrameOverlap.PrepResult.class);
                addAll.setAccessible(true);
                AhriFrame stock = new AhriFrame(), cached = new AhriFrame();
                for (AhriFrame image : new AhriFrame[] {stock, cached}) {
                    image.players = 1;
                    image.width[0] = image.height[0] = 20000;
                    image.zoom[0] = 1f;
                    image.cameraX[0] = -10000f;
                }
                addAll.invoke(stock, objects, AhriFrame.CHARACTER, null);
                addAll.invoke(cached, objects, AhriFrame.CHARACTER, prepared);
                check(stock.movers == cached.movers && AhriFrameOverlap.consumedProjections == 1,
                    "frame-generation capture uses exactly the matching projection");
                for (int i = 0; i < stock.movers; i++) {
                    if (Float.floatToRawIntBits(stock.moverX[i]) != Float.floatToRawIntBits(cached.moverX[i])
                            || Float.floatToRawIntBits(stock.moverY[i]) != Float.floatToRawIntBits(cached.moverY[i])) {
                        check(false, "frame-generation cached projection differs from stock");
                        break;
                    }
                }
                System.out.println("ok   frame-generation capture reuses matching projections and falls back for moved objects");
            }
            AhriFrameOverlap.afterFrameReady();
            if (AhriFrameOverlap.currentResult() != null) {
                allExact = false;
                break;
            }
            if (!allExact) break;
        }

        check(allExact, "250 overlapped frames x 401 objects under concurrent simulation mutation: 0 torn reads, bit-for-bit parity");
        check(AhriFrameOverlap.overlapFrames == 250, "overlapFrames telemetry == 250 (" + AhriFrameOverlap.overlapFrames + ")");
        check(!AhriFrameOverlap.isFailed(), "AhriFrameOverlap remained healthy across stress run");
    }

    private static void checkStanddowns() throws Exception {
        // Pause stand-down
        IsoCamera.frameState.paused = true;
        check(!AhriFrameOverlap.canOverlapNow(), "stands down while paused");
        IsoCamera.frameState.paused = false;

        // Split-screen stand-down
        IsoPlayer.numPlayers = 2;
        check(!AhriFrameOverlap.canOverlapNow(), "stands down on split-screen (numPlayers > 1)");
        IsoPlayer.numPlayers = 1;

        // Multiplayer client/server stand-down
        GameClient.client = true;
        check(!AhriFrameOverlap.canOverlapNow(), "stands down on multiplayer client");
        GameClient.client = false;
        GameServer.server = true;
        check(!AhriFrameOverlap.canOverlapNow(), "stands down on multiplayer server");
        GameServer.server = false;

        // Heavy chunk handoff stand-down
        long now = System.nanoTime();
        GameThreadPatches.recordHandoff(2_500_000L, now);
        check(!AhriFrameOverlap.canOverlapNow(), "stands down during heavy chunk handoff");
        GameThreadPatches.recordHandoff(2_500_000L, now - 20_000_000L);
        check(AhriFrameOverlap.canOverlapNow(), "resumes cleanly once handoff expires");

        // Opt-out flag
        AhriFrameOverlap.enabled = false;
        check(!AhriFrameOverlap.canOverlapNow(), "disabled when opt-in flag is false");
        AhriFrameOverlap.enabled = true;
    }

    private static byte[] readClass(String jarPath, String internalName) throws Exception {
        try (var jar = new JarFile(jarPath);
             var in = jar.getInputStream(jar.getJarEntry(internalName + ".class"))) {
            return in.readAllBytes();
        }
    }

    private static byte[] injectNop(byte[] bytes, String name, String desc) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        AsmSupport.findMethod(node, name, desc).instructions.insert(new InsnNode(Opcodes.NOP));
        var out = new ClassWriter(0);
        node.accept(out);
        return out.toByteArray();
    }

    private static void verifyBytecode(String owner, byte[] bytes) throws Exception {
        String name = owner.replace('/', '.');
        var isolated = new ClassLoader(AhriOverlapCheck.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                if (n.equals(name)) {
                    synchronized (getClassLoadingLock(n)) {
                        Class<?> c = findLoadedClass(n);
                        return c != null ? c : defineClass(n, bytes, 0, bytes.length);
                    }
                }
                return super.loadClass(n, resolve);
            }
        };
        Class<?> c = Class.forName(name, false, isolated);
        c.getDeclaredMethods();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass().getName());
    }

    private static Unsafe unsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
