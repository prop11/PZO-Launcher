package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import zombie.GameTime;
import zombie.GameWindow;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.PerformanceSettings;
import zombie.gameStates.GameStateMachine;
import zombie.gameStates.IngameState;
import zombie.input.Mouse;
import zombie.iso.IsoCamera;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.network.GameClient;
import zombie.network.GameServer;

/** Single-player fixed-rate simulation with render-only actor and camera interpolation. */
public final class FixedSimulation {
    static final long STEP_NS = 1_000_000_000L / 60;
    private static final Clock clock = new Clock();
    private static final IdentityHashMap<IsoMovingObject, Motion> poses = new IdentityHashMap<>();
    private static final ArrayList<IsoMovingObject> rendered = new ArrayList<>();
    // Outlines and highlights the game drew once and cleared, so frames between steps can draw them again
    private static ArrayList<Once> cleared = new ArrayList<>(), showing = new ArrayList<>();
    private static Object cell;
    private static boolean active, step = true, failed;
    private static int sample;
    private static float cameraDeltaX, cameraDeltaY;

    private FixedSimulation() {}

    static final class Clock {
        long previousFrame, previousStep, phase, stepNanos = STEP_NS;

        boolean advance(long now) {
            if (previousFrame == 0 || now <= previousFrame || now - previousFrame > STEP_NS * 5L) {
                previousFrame = previousStep = now;
                phase = 0;
                stepNanos = STEP_NS;
                return true;
            }
            phase += now - previousFrame;
            previousFrame = now;
            if (phase < STEP_NS) return false;
            phase %= STEP_NS;
            long elapsed = now - previousStep;
            previousStep = now;
            stepNanos = Math.abs(elapsed - STEP_NS) <= STEP_NS / 4 ? STEP_NS : elapsed;
            return true;
        }

        void reset() {
            previousFrame = previousStep = phase = 0;
            stepNanos = STEP_NS;
        }

        float blend() {
            return phase / (float) STEP_NS;
        }
    }

    private static final class Access {
        static final VarHandle X, Y;
        static {
            VarHandle x, y;
            try {
                var lookup = MethodHandles.lookup();
                var motion = MethodHandles.privateLookupIn(IsoMovingObject.class, lookup);
                x = motion.findVarHandle(IsoMovingObject.class, "x", float.class);
                y = motion.findVarHandle(IsoMovingObject.class, "y", float.class);
            } catch (ReflectiveOperationException unavailable) {
                throw new IllegalStateException("Fixed simulation hooks unavailable", unavailable);
            }
            X = x;
            Y = y;
        }
    }

    public static void beginFrame() {
        IsoPlayer player = IsoPlayer.players[0];
        Object currentCell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        active = FixedSimulationPatch.worldHookReady && !failed && !GameServer.server && !GameClient.client && IsoPlayer.numPlayers == 1
            && GameWindow.states.current instanceof IngameState && currentCell != null && player != null
            && !player.isDead() && player.getVehicle() == null && !GameTime.isGamePaused()
            && !ViewpointStanddownGovernor.ownViewNow()
            && (PerformanceSettings.instance.isFramerateUncapped() || PerformanceSettings.getLockFPS() > 60);
        if (!active || currentCell != cell) {
            poses.clear();
            sample = 0;
            cell = active ? currentCell : null;
            clock.reset();
        }
        step = !active || clock.advance(System.nanoTime());
        // The step sets them again if they're still wanted
        if (step) cleared.clear();
    }

    public static boolean shouldStep() {
        return step;
    }

    /** The stock right-button hold timer reads the frame multiplier while input is polled. */
    public static void updateMouse() {
        if (!step) return;
        if (!active) {
            Mouse.update();
            return;
        }
        GameTime time = GameTime.getInstance();
        float original = time.fpsMultiplier;
        try {
            time.fpsMultiplier = clock.stepNanos / (float) STEP_NS;
            Mouse.update();
        } finally {
            time.fpsMultiplier = original;
        }
    }

    public static void updateState(GameStateMachine states) {
        if (!step) return;
        if (!active) {
            states.update();
            return;
        }
        GameTime time = GameTime.getInstance();
        float oldMultiplier = time.fpsMultiplier, oldFps = GameWindow.averageFPS;
        int oldLimit = PerformanceSettings.getLockFPS();
        try {
            time.fpsMultiplier = clock.stepNanos / (float) STEP_NS;
            GameWindow.averageFPS = 1_000_000_000f / clock.stepNanos;
            PerformanceSettings.setLockFPS(60);
            states.update();
        } finally {
            time.fpsMultiplier = oldMultiplier;
            GameWindow.averageFPS = oldFps;
            PerformanceSettings.setLockFPS(oldLimit);
        }
        try {
            capture();
        } catch (RuntimeException changedWorld) {
            poses.clear();
            failed = true;
            PZOLogger.warn("[Fixed simulation] Actor snapshot failed: " + changedWorld);
        }
    }

    private static void capture() {
        IsoPlayer player = IsoPlayer.players[0];
        var current = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (current == null || current != cell || player == null || player.getVehicle() != null || player.isDead()) {
            poses.clear();
            return;
        }
        sample++;
        savePose(player);
        for (IsoMovingObject object : current.getObjectList()) {
            if (!(object instanceof IsoZombie zombie) || zombie.isSceneCulled() || !zombie.getDoRender()
                    || zombie.isDead() || zombie.isRagdoll()) continue;
            float dx = zombie.getX() - player.getX(), dy = zombie.getY() - player.getY();
            if (dx * dx + dy * dy <= 48 * 48) savePose(zombie);
        }
        poses.values().removeIf(pose -> pose.sample != sample);
    }

    private static void savePose(IsoMovingObject object) {
        Motion pose = poses.computeIfAbsent(object, ignored -> new Motion());
        float x = object.getX(), y = object.getY(), z = object.getZ();
        float dx = x - pose.x, dy = y - pose.y;
        pose.smooth = pose.sample == sample - 1 && pose.sample != 0 && z == pose.z && dx * dx + dy * dy < 1f;
        pose.oldX = pose.x;
        pose.oldY = pose.y;
        pose.x = x;
        pose.y = y;
        pose.z = z;
        pose.sample = sample;
    }

    /** In place of IsoMovingObject.renderlast's clear: game code sets a character's outline again every step. */
    public static void clearOutline(IsoMovingObject object, int player, boolean outline) {
        if (active) cleared.add(new Once(object, player, true));
        object.setOutlineHighlight(player, outline);
    }

    /** In place of FBORenderObjectHighlight.clearHighlightOnceFlag's clear. */
    public static void clearHighlight(IsoObject object, boolean highlight, boolean once) {
        if (active && object.isHighlighted(0)) cleared.add(new Once(object, 0, false));
        object.setHighlighted(highlight, once);
    }

    private static void showClearedAgain() {
        if (cleared.isEmpty()) return;
        // Drawing them clears them again, which fills the other list
        var again = cleared;
        cleared = showing;
        showing = again;
        for (int i = 0; i < again.size(); i++) {
            Once once = again.get(i);
            if (once.outline) {
                if (!once.object.isOutlineHighlight(once.player)) once.object.setOutlineHighlight(once.player, true);
            } else if (!once.object.isHighlighted(once.player)) {
                once.object.setHighlighted(once.player, true, true);
            }
        }
        again.clear();
    }

    private record Once(IsoObject object, int player, boolean outline) {}

    public static void renderState(GameStateMachine states) {
        if (active && !step) showClearedAgain();
        if (!active || poses.isEmpty()) {
            states.render();
            return;
        }
        var camera = IsoCamera.cameras[0];
        float oldOffX = camera.offX, oldOffY = camera.offY;
        try {
            try {
                float alpha = clock.blend();
                for (var entry : poses.entrySet()) {
                    var actor = entry.getKey();
                    var pose = entry.getValue();
                    if (!pose.smooth || actor.getX() != pose.x || actor.getY() != pose.y || actor.getZ() != pose.z) continue;
                    pose.drawX = pose.oldX + (pose.x - pose.oldX) * alpha;
                    pose.drawY = pose.oldY + (pose.y - pose.oldY) * alpha;
                    rendered.add(actor);
                    Access.X.set(actor, pose.drawX);
                    Access.Y.set(actor, pose.drawY);
                    if (actor == IsoPlayer.players[0]) {
                        cameraDeltaX = IsoUtils.XToScreen(pose.drawX, pose.drawY, pose.z, 0) - IsoUtils.XToScreen(pose.x, pose.y, pose.z, 0);
                        cameraDeltaY = IsoUtils.YToScreen(pose.drawX, pose.drawY, pose.z, 0) - IsoUtils.YToScreen(pose.x, pose.y, pose.z, 0);
                        camera.offX += cameraDeltaX;
                        camera.offY += cameraDeltaY;
                    }
                }
            } catch (RuntimeException badPose) {
                restore(camera, oldOffX, oldOffY);
                failed = true;
                PZOLogger.warn("[Fixed simulation] Interpolation disabled: " + badPose);
            }
            states.render();
        } finally {
            restore(camera, oldOffX, oldOffY);
        }
    }

    public static void sceneCull(IsoWorld world) {
        if (!step) return;
        if (rendered.isEmpty()) {
            world.sceneCullZombies();
            return;
        }
        var camera = IsoCamera.cameras[0];
        camera.offX -= cameraDeltaX;
        camera.offY -= cameraDeltaY;
        try {
            positions(false);
            world.sceneCullZombies();
        } finally {
            positions(true);
            camera.offX += cameraDeltaX;
            camera.offY += cameraDeltaY;
        }
    }

    private static void positions(boolean interpolate) {
        for (var actor : rendered) {
            var pose = poses.get(actor);
            Access.X.set(actor, interpolate ? pose.drawX : pose.x);
            Access.Y.set(actor, interpolate ? pose.drawY : pose.y);
        }
    }

    private static void restore(zombie.iso.PlayerCamera camera, float x, float y) {
        positions(false);
        rendered.clear();
        camera.offX = x;
        camera.offY = y;
        cameraDeltaX = cameraDeltaY = 0f;
    }

    private static final class Motion {
        float oldX, oldY, x, y, z, drawX, drawY;
        int sample;
        boolean smooth;
    }
}
