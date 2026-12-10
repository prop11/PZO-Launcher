package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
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
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.network.GameClient;
import zombie.network.GameServer;

/** Experimental single-player fixed-rate simulation with render-only actor and camera interpolation. */
public final class FixedSimulation {
    private static final String SELF = "com/pzoptimizer/FixedSimulation";
    static final long STEP_NS = 1_000_000_000L / 60;
    private static final Clock clock = new Clock();
    private static final IdentityHashMap<IsoMovingObject, Motion> poses = new IdentityHashMap<>();
    private static final ArrayList<IsoMovingObject> rendered = new ArrayList<>();
    private static Object cell;
    private static boolean active, step = true, failed;
    private static int sample;
    private static float cameraDeltaX, cameraDeltaY;
    static volatile boolean worldHookReady;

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
        active = worldHookReady && !failed && !GameServer.server && !GameClient.client && IsoPlayer.numPlayers == 1
            && GameWindow.states.current instanceof IngameState && currentCell != null && player != null
            && !player.isDead() && player.getVehicle() == null && !GameTime.isGamePaused()
            && !ViewpointStanddownGovernor.isOwnViewActive()
            && (PerformanceSettings.instance.isFramerateUncapped() || PerformanceSettings.getLockFPS() > 60);
        if (!active || currentCell != cell) {
            poses.clear();
            sample = 0;
            cell = active ? currentCell : null;
            clock.reset();
        }
        step = !active || clock.advance(System.nanoTime());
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

    public static void renderState(GameStateMachine states) {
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

    static boolean patchWindow(ClassNode node) {
        var frame = AsmSupport.findMethod(node, "frameStep", "()V");
        var logic = AsmSupport.findMethod(node, "logic", "()V");
        var render = AsmSupport.findMethod(node, "renderInternal", "()V");
        if (frame == null || logic == null || render == null) return false;
        int start = 0, wrap = 0, state = 0, lighting = 0, inlineLighting = 0, input = 0;
        for (var n : frame.instructions.toArray()) {
            if (!(n instanceof MethodInsnNode call)) continue;
            if (call.owner.equals(node.name) && call.name.equals("logic") && call.desc.equals("()V")) {
                frame.instructions.insertBefore(call, helper("beginFrame", "()V"));
                start++;
            } else if (call.owner.equals("zombie/iso/LightingThread") && call.name.equals("update") && call.desc.equals("()V")) {
                skip(frame, call, 1);
                lighting++;
            }
        }
        for (var n : render.instructions.toArray()) {
            if (n instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETSTATIC
                    && field.owner.equals("zombie/core/PerformanceSettings") && field.name.equals("lightingThread")) {
                var next = n.getNext();
                while (next != null && next.getOpcode() < 0) next = next.getNext();
                if (!(next instanceof JumpInsnNode skip) || skip.getOpcode() != Opcodes.IFNE) return false;
                var gate = new InsnList();
                gate.add(helper("shouldStep", "()Z"));
                gate.add(new JumpInsnNode(Opcodes.IFEQ, skip.label));
                render.instructions.insertBefore(n, gate);
                inlineLighting++;
            }
            if (!(n instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("zombie/gameStates/GameStateMachine") && call.name.equals("render") && call.desc.equals("()V")) {
                render.instructions.set(call, helper("renderState", "(Lzombie/gameStates/GameStateMachine;)V"));
                wrap++;
            }
        }
        for (var n : logic.instructions.toArray()) {
            if (!(n instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("zombie/gameStates/GameStateMachine") && call.name.equals("update") && call.desc.equals("()V")) {
                logic.instructions.set(call, helper("updateState", "(Lzombie/gameStates/GameStateMachine;)V"));
                state++;
            } else if (call.owner.equals("zombie/input/Mouse") && call.name.equals("update") && call.desc.equals("()V")) {
                logic.instructions.set(call, helper("updateMouse", "()V"));
                input++;
            } else if (call.desc.equals("()V") && (call.owner.equals("zombie/input/GameKeyboard") && call.name.equals("update")
                    || call.owner.endsWith("/SinglePlayerClient") && call.name.equals("update")
                    || call.owner.endsWith("/SinglePlayerServer") && call.name.equals("update"))) {
                skip(logic, call, 0);
                input++;
            } else if (call.owner.equals("zombie/core/input/Input") && call.name.equals("updateGameThread")
                    && call.desc.equals("()V")) {
                skip(logic, call, 1);
                input++;
            } else if (call.owner.equals("zombie/MapCollisionData") && call.name.equals("updateGameState") && call.desc.equals("()V")) {
                skip(logic, call, 1);
            } else if (call.owner.equals("zombie/CombatManager") && call.name.equals("update") && call.desc.equals("(Z)V")) {
                skip(logic, call, 2);
            }
        }
        return start == 1 && wrap == 1 && state == 1 && lighting == 1 && inlineLighting == 1 && input == 5;
    }

    static boolean patchWorld(ClassNode node) {
        int count = 0;
        for (var method : node.methods) {
            if (!method.name.equals("renderInternal")) continue;
            for (var instruction : method.instructions.toArray()) {
                if (instruction instanceof MethodInsnNode call && call.owner.equals(node.name)
                        && call.name.equals("sceneCullZombies") && call.desc.equals("()V")) {
                    method.instructions.set(call, helper("sceneCull", "(Lzombie/iso/IsoWorld;)V"));
                    count++;
                }
            }
        }
        return count == 1;
    }

    private static void skip(MethodNode method, MethodInsnNode call, int words) {
        var invoke = new LabelNode();
        var end = new LabelNode();
        var branch = new InsnList();
        branch.add(helper("shouldStep", "()Z"));
        branch.add(new JumpInsnNode(Opcodes.IFNE, invoke));
        if (words > 0) branch.add(new InsnNode(words == 2 ? Opcodes.POP2 : Opcodes.POP));
        branch.add(new JumpInsnNode(Opcodes.GOTO, end));
        branch.add(invoke);
        method.instructions.insertBefore(call, branch);
        method.instructions.insert(call, end);
    }

    private static MethodInsnNode helper(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, name, desc, false);
    }
}
