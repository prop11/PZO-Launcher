package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.LdcInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Set;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.physics.Transform;
import zombie.iso.IsoCamera;
import zombie.iso.IsoWorld;
import zombie.iso.PlayerCamera;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.vehicles.BaseVehicle;
import zombie.vehicles.BaseVehicle.WheelInfo;

/**
 * Smooths vehicles on high refresh rate screens. Physics runs at 60 Hz, so at 120/144/165 Hz cars visibly judder. Right
 * before rendering I interpolate each vehicle between its last two physics states (slerp for rotation, lerp for
 * position, wheels and passengers), then put the real physics state back straight after.
 *
 * Snapshots are taken from BaseVehicle's Java-side state, not by asking Bullet over JNI, so the native contact manifold
 * and collision flags are left alone and crash damage still works.
 */
public final class VehicleMotionSmoother {

    public static volatile boolean active = true;

    // Physics snapshots per vehicle
    private static final HashMap<Integer, VehicleSnapshot> prevSnapshots = new HashMap<>();
    private static final HashMap<Integer, VehicleSnapshot> currSnapshots = new HashMap<>();
    private static final HashMap<Integer, Long> lastCrashStamp = new HashMap<>();
    private static volatile int lastSubSteps = 0;
    private static long currentStamp = 0;
    private static float currentAlpha = 0.0f;

    // Restore entries, pooled so a frame doesn't allocate
    private static final ArrayList<RenderRestore> activeRestores = new ArrayList<>(16);
    private static final ArrayList<RenderRestore> restorePool = new ArrayList<>(16);

    // Scratch maths objects
    private static final Quaternionf scratchQuatA = new Quaternionf();
    private static final Quaternionf scratchQuatB = new Quaternionf();
    private static final Quaternionf scratchQuatOut = new Quaternionf();
    private static final Quaternionf scratchQuatCapture = new Quaternionf();
    private static final Vector3f scratchSeatPos = new Vector3f();

    // Saved camera state
    private static boolean cameraSaved = false;
    private static float savedCamOffX = 0.0f;
    private static float savedCamOffY = 0.0f;
    private static float savedCamTOffX = 0.0f;
    private static float savedCamTOffY = 0.0f;

    // Handles for private/protected game members
    private static MethodHandle updateTransformHandle = null;
    private static MethodHandle getTOffXHandle = null;
    private static MethodHandle setTOffXHandle = null;
    private static MethodHandle getTOffYHandle = null;
    private static MethodHandle setTOffYHandle = null;
    private static volatile boolean handlesResolved = false;
    private static volatile boolean handlesUnavailable = false;

    private VehicleMotionSmoother() {}

    private static synchronized boolean resolveHandles() {
        if (handlesResolved) return !handlesUnavailable;
        handlesResolved = true;

        try {
            Method m = BaseVehicle.class.getDeclaredMethod("updateTransform");
            m.setAccessible(true);
            updateTransformHandle = MethodHandles.lookup().unreflect(m);

            Field fX = PlayerCamera.class.getDeclaredField("tOffX");
            fX.setAccessible(true);
            getTOffXHandle = MethodHandles.lookup().unreflectGetter(fX);
            setTOffXHandle = MethodHandles.lookup().unreflectSetter(fX);

            Field fY = PlayerCamera.class.getDeclaredField("tOffY");
            fY.setAccessible(true);
            getTOffYHandle = MethodHandles.lookup().unreflectGetter(fY);
            setTOffYHandle = MethodHandles.lookup().unreflectSetter(fY);

            PZOLogger.success("[VehicleMotionSmoother] Engine MethodHandles resolved (Fast-Path Transform Inlined)");
            return true;
        } catch (Throwable t) {
            handlesUnavailable = true;
            PZOLogger.warn("[VehicleMotionSmoother] Reflection resolution notice: " + t);
            return false;
        }
    }

    public static boolean isEnabled() {
        return active && !GameServer.server && !GameClient.client;
    }

    /**
     * Hooked in WorldSimulation.updatePhysic() after all the substeps. Notes how many substeps ran and works out the
     * fractional alpha without asking Bullet, so its contact state is untouched for updateInternal().
     */
    public static void afterPhysicsSteps(int totalSubSteps, float localTime, float fixedTimeStep) {
        if (!isEnabled()) return;

        lastSubSteps = totalSubSteps;

        if (fixedTimeStep > 0.0001f) {
            currentAlpha = Math.max(0.0f, Math.min(1.0f, localTime / fixedTimeStep));
        } else {
            currentAlpha = 1.0f;
        }
    }

    /**
     * Hooked in WorldSimulation.update() right after updateInternal(). Takes the vehicle snapshots from BaseVehicle's
     * Java state, again without extra Bullet calls, so collisions and crash damage register normally.
     */
    public static void afterPhysicsUpdate() {
        if (!isEnabled() || lastSubSteps == 0) return;
        lastSubSteps = 0;

        IsoWorld world = IsoWorld.instance;
        if (world == null || world.currentCell == null) return;

        Set<BaseVehicle> vehicles = world.currentCell.getVehicles();
        if (vehicles == null || vehicles.isEmpty()) return;

        currentStamp++;

        for (BaseVehicle v : vehicles) {
            if (v == null) continue;
            int id = (int) v.vehicleId;

            // If the vehicle hit something during this physics step, note it so the interpolation doesn't smear it into
            // the obstacle
            if (v.jniIsCollide) {
                lastCrashStamp.put(id, currentStamp);
            }

            VehicleSnapshot curr = currSnapshots.get(id);
            VehicleSnapshot prev = prevSnapshots.get(id);
            if (curr == null) {
                curr = new VehicleSnapshot();
                currSnapshots.put(id, curr);
            }
            if (prev == null) {
                prev = new VehicleSnapshot();
                prevSnapshots.put(id, prev);
            }

            if (curr.stamp == 0) {
                // First time I see this vehicle, so both snapshots start the same
                curr.captureFrom(v, currentStamp, scratchQuatCapture);
                prev.copyFrom(curr);
                prev.stamp = currentStamp - 1;
            } else {
                prev.copyFrom(curr);
                curr.captureFrom(v, currentStamp, scratchQuatCapture);
            }
        }

        if (currSnapshots.size() > 64) {
            long threshold = currentStamp - 100;
            currSnapshots.entrySet().removeIf(e -> e.getValue().stamp < threshold);
            prevSnapshots.entrySet().removeIf(e -> e.getValue().stamp < threshold);
            lastCrashStamp.entrySet().removeIf(e -> e.getValue() < threshold);
        }
    }

    /**
     * Hooked at the very start of GameWindow.renderInternal(): moves vehicles, wheels and the camera to the in-between
     * pose.
     */
    public static void beforeRender() {
        restoreRenderState();
        if (!isEnabled() || !resolveHandles()) return;
        // A 3D camera mod's view builds its camera from the car and seat pose during render and smooths between its own
        // 30 Hz ticks. My in-between pose under its fixed tick lags by a random amount each tick, so the view bobs.
        if (ViewpointStanddownGovernor.isStanddownActive() && ViewpointStanddownGovernor.isOwnViewActive()) return;

        IsoWorld world = IsoWorld.instance;
        if (world == null || world.currentCell == null) return;

        Set<BaseVehicle> vehicles = world.currentCell.getVehicles();
        if (vehicles == null || vehicles.isEmpty()) return;

        float t = currentAlpha;
        boolean vehicleMoved = false;

        try {
            for (BaseVehicle v : vehicles) {
                if (v == null) continue;
                int id = (int) v.vehicleId;
                VehicleSnapshot a = prevSnapshots.get(id);
                VehicleSnapshot b = currSnapshots.get(id);
                if (a == null || b == null || b.stamp != currentStamp || a.stamp != currentStamp - 1) {
                    continue;
                }

                // Collided this physics tick: don't interpolate, so the crash and crumple show straight away
                Long crashStamp = lastCrashStamp.get(id);
                if (crashStamp != null && crashStamp.longValue() == currentStamp) {
                    continue;
                }
                if (v.jniIsCollide) {
                    continue;
                }

                Transform jni = v.jniTransform;
                if (jni == null) continue;

                // Real position drifted a long way from the snapshot, so don't interpolate
                if (Math.abs(jni.origin.x - b.posX) > 0.05f || Math.abs(jni.origin.z - b.posZ) > 0.05f) {
                    continue;
                }

                float dx = b.posX - a.posX;
                float dz = b.posZ - a.posZ;
                if (dx * dx + dz * dz > 1.0f) {
                    // Collision or teleport jump, don't smear it
                    continue;
                }
                if (dx == 0.0f && dz == 0.0f && a.rotEquals(b)) {
                    // Parked, nothing to do
                    continue;
                }

                RenderRestore restore = restorePool.isEmpty() ? new RenderRestore() : restorePool.remove(restorePool.size() - 1);
                restore.capture(v);
                activeRestores.add(restore);

                // Position
                jni.origin.x = a.posX + (b.posX - a.posX) * t;
                jni.origin.y = a.posY + (b.posY - a.posY) * t;
                jni.origin.z = a.posZ + (b.posZ - a.posZ) * t;

                // Rotation
                scratchQuatA.set(a.rotX, a.rotY, a.rotZ, a.rotW);
                scratchQuatB.set(b.rotX, b.rotY, b.rotZ, b.rotW);
                scratchQuatA.slerp(scratchQuatB, t, scratchQuatOut);
                jni.setRotation(scratchQuatOut.normalize());

                // Wheels
                int wheels = Math.min(b.wheelCount, v.wheelInfo != null ? v.wheelInfo.length : 0);
                for (int w = 0; w < wheels; w++) {
                    WheelInfo wi = v.wheelInfo[w];
                    if (wi != null) {
                        wi.steering = a.wheelSteer[w] + (b.wheelSteer[w] - a.wheelSteer[w]) * t;
                        wi.rotation = lerpAngle(a.wheelRotation[w], b.wheelRotation[w], t);
                        wi.suspensionLength = a.wheelSuspension[w] + (b.wheelSuspension[w] - a.wheelSuspension[w]) * t;
                    }
                }

                // World coordinates the renderer reads
                float worldDx = jni.origin.x - restore.origJniX;
                float worldDy = jni.origin.z - restore.origJniZ;
                v.setX(restore.origWorldX + worldDx);
                v.setY(restore.origWorldY + worldDy);

                // Chassis and model matrices
                updateTransformHandle.invokeExact(v);

                // Shadow poly is only rebuilt when polyDirty is set, so without this it stays on the physics pose and
                // trails the car (issue #54)
                v.polyDirty = true;
                v.getPoly();

                // Passengers in seats
                int seats = v.getMaxPassengers();
                for (int p = 0; p < seats; p++) {
                    IsoGameCharacter chr = v.getCharacter(p);
                    if (chr != null) {
                        restore.addCharacter(chr);
                        Vector3f seatPos = v.getPassengerWorldPos(p, scratchSeatPos);
                        if (seatPos != null) {
                            chr.setX(seatPos.x);
                            chr.setY(seatPos.y);
                            chr.setZ(seatPos.z);
                        }
                    }
                }

                vehicleMoved = true;
            }

            // Keep the camera centred on the car the player is driving
            if (vehicleMoved) {
                smoothCamera();
            }
        } catch (Throwable ex) {
            PZOLogger.warn("[VehicleMotionSmoother] Render interpolation error: " + ex);
            restoreRenderState();
        }
    }

    private static void smoothCamera() throws Throwable {
        // A 3D camera mod drives the view itself, recentring PlayerCamera here would fight it
        if (IsoPlayer.numPlayers > 1
            || (ViewpointStanddownGovernor.isStanddownActive() && ViewpointStanddownGovernor.isOwnViewActive())) return;
        IsoPlayer player = IsoPlayer.players[0];
        if (player == null || player.getVehicle() == null) return;

        PlayerCamera cam = IsoCamera.cameras[0];
        if (cam == null) return;

        savedCamOffX = cam.offX;
        savedCamOffY = cam.offY;
        savedCamTOffX = (float) getTOffXHandle.invokeExact(cam);
        savedCamTOffY = (float) getTOffYHandle.invokeExact(cam);
        cameraSaved = true;

        IsoGameCharacter prevChr = IsoCamera.getCameraCharacter();
        IsoCamera.setCameraCharacter(player);
        cam.center();
        IsoCamera.setCameraCharacter(prevChr);
    }

    /**
     * Hooked before every return in GameWindow.renderInternal(): puts vehicles, wheels and the camera back to real
     * physics.
     */
    public static void afterRender() {
        restoreRenderState();
    }

    private static void restoreRenderState() {
        if (activeRestores.isEmpty() && !cameraSaved) return;

        for (int i = activeRestores.size() - 1; i >= 0; i--) {
            RenderRestore restore = activeRestores.get(i);
            restore.restore(updateTransformHandle);
            restorePool.add(restore);
        }
        activeRestores.clear();

        if (cameraSaved) {
            PlayerCamera cam = IsoCamera.cameras[0];
            if (cam != null && setTOffXHandle != null && setTOffYHandle != null) {
                cam.offX = savedCamOffX;
                cam.offY = savedCamOffY;
                try {
                    setTOffXHandle.invokeExact(cam, savedCamTOffX);
                    setTOffYHandle.invokeExact(cam, savedCamTOffY);
                } catch (Throwable ignored) {}
            }
            cameraSaved = false;
        }
    }

    public static float lerpAngle(float a, float b, float t) {
        float diff = b - a;
        float twoPi = (float) (Math.PI * 2.0);
        diff -= twoPi * (float) Math.floor((diff + Math.PI) / twoPi);
        return a + diff * t;
    }

    /**
     * Transformer for WorldSimulation: afterPhysicsSteps after the substeps in updatePhysic(), afterPhysicsUpdate
     * before update() returns.
     */
    public static boolean patchWorldSimulation(ClassNode node) {
        MethodNode mPhysic = AsmSupport.findMethod(node, "updatePhysic", "()V");
        if (mPhysic == null) return false;

        // numSimulationSubSteps = (int)(localTime / 0.01F). Its local slot changes between builds (2 on 42.22, 3 on
        // 42.21), and loading the wrong one fails verification and the world won't load.
        int stepsSlot = -1;
        for (AbstractInsnNode insn = mPhysic.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.F2I) {
                AbstractInsnNode next = insn.getNext();
                while (next != null && next.getOpcode() < 0) next = next.getNext();
                if (next instanceof VarInsnNode vi && vi.getOpcode() == Opcodes.ISTORE) stepsSlot = vi.var;
                break;
            }
        }
        if (stepsSlot < 0) return false;

        int startSlot = mPhysic.maxLocals;
        String profile = "com/pzoptimizer/VehiclePhysicsProfile";
        boolean patchedAfterSteps = false;

        for (AbstractInsnNode insn = mPhysic.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (!patchedAfterSteps && insn instanceof FieldInsnNode fi && fi.getOpcode() == Opcodes.GETFIELD
                    && "zombie/core/physics/WorldSimulation".equals(fi.owner) && "time".equals(fi.name) && "J".equals(fi.desc)) {
                // At the substep loop exit (the iflt target), insert afterPhysicsSteps(numSimulationSubSteps,
                // this.localTime, fixedTimeStep)
                AbstractInsnNode prev = fi.getPrevious(); // aload_0
                if (prev != null && prev.getOpcode() == Opcodes.ALOAD) {
                    InsnList post = new InsnList();
                    post.add(new VarInsnNode(Opcodes.LLOAD, startSlot));
                    post.add(new VarInsnNode(Opcodes.ILOAD, stepsSlot));
                    post.add(new MethodInsnNode(Opcodes.INVOKESTATIC, profile, "end", "(JI)V", false));
                    post.add(new VarInsnNode(Opcodes.ILOAD, stepsSlot));
                    post.add(new VarInsnNode(Opcodes.ALOAD, 0)); // this
                    post.add(new FieldInsnNode(Opcodes.GETFIELD, "zombie/core/physics/WorldSimulation", "localTime", "F"));
                    post.add(new LdcInsnNode(0.01F)); // fixedTimeStep, a constant in every build
                    post.add(new MethodInsnNode(
                        Opcodes.INVOKESTATIC,
                        "com/pzoptimizer/VehicleMotionSmoother",
                        "afterPhysicsSteps",
                        "(IFF)V",
                        false
                    ));
                    mPhysic.instructions.insertBefore(prev, post);
                    patchedAfterSteps = true;
                }
            }
        }

        MethodNode mUpdate = AsmSupport.findMethod(node, "update", "()V");
        if (mUpdate == null) return false;

        boolean patchedUpdate = false;
        for (AbstractInsnNode insn = mUpdate.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                InsnList post = new InsnList();
                post.add(new MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    "com/pzoptimizer/VehicleMotionSmoother",
                    "afterPhysicsUpdate",
                    "()V",
                    false
                ));
                mUpdate.instructions.insertBefore(insn, post);
                patchedUpdate = true;
            }
        }

        if (!patchedAfterSteps || !patchedUpdate) return false;

        mPhysic.maxLocals += 2;
        InsnList begin = new InsnList();
        begin.add(new MethodInsnNode(Opcodes.INVOKESTATIC, profile, "begin", "()J", false));
        begin.add(new VarInsnNode(Opcodes.LSTORE, startSlot));
        mPhysic.instructions.insert(begin);
        return true;
    }

    /**
     * Transformer for GameWindow: beforeRender() at the start of renderInternal() and afterRender() at every return.
     */
    public static boolean patchGameWindow(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "renderInternal", "()V");
        if (m == null) return false;

        InsnList head = new InsnList();
        head.add(new MethodInsnNode(
            Opcodes.INVOKESTATIC,
            "com/pzoptimizer/VehicleMotionSmoother",
            "beforeRender",
            "()V",
            false
        ));
        m.instructions.insert(head);

        // Before each return
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() == Opcodes.RETURN) {
                InsnList tail = new InsnList();
                tail.add(new MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    "com/pzoptimizer/VehicleMotionSmoother",
                    "afterRender",
                    "()V",
                    false
                ));
                m.instructions.insertBefore(insn, tail);
            }
        }

        return true;
    }

    // Snapshot and restore pools

    private static final class VehicleSnapshot {
        int id;
        long stamp;
        float posX, posY, posZ;
        float rotX, rotY, rotZ, rotW;
        int wheelCount;
        final float[] wheelSteer = new float[4];
        final float[] wheelRotation = new float[4];
        final float[] wheelSkid = new float[4];
        final float[] wheelSuspension = new float[4];

        void copyFrom(VehicleSnapshot other) {
            if (other == null) return;
            this.id = other.id;
            this.stamp = other.stamp;
            this.posX = other.posX;
            this.posY = other.posY;
            this.posZ = other.posZ;
            this.rotX = other.rotX;
            this.rotY = other.rotY;
            this.rotZ = other.rotZ;
            this.rotW = other.rotW;
            this.wheelCount = other.wheelCount;
            System.arraycopy(other.wheelSteer, 0, this.wheelSteer, 0, this.wheelCount);
            System.arraycopy(other.wheelRotation, 0, this.wheelRotation, 0, this.wheelCount);
            System.arraycopy(other.wheelSkid, 0, this.wheelSkid, 0, this.wheelCount);
            System.arraycopy(other.wheelSuspension, 0, this.wheelSuspension, 0, this.wheelCount);
        }

        void captureFrom(BaseVehicle v, long stamp, Quaternionf quat) {
            this.id = (int) v.vehicleId;
            this.stamp = stamp;
            Transform jni = v.jniTransform;
            if (jni != null) {
                this.posX = jni.origin.x;
                this.posY = jni.origin.y;
                this.posZ = jni.origin.z;
                if (quat != null) {
                    jni.getRotation(quat);
                    this.rotX = quat.x;
                    this.rotY = quat.y;
                    this.rotZ = quat.z;
                    this.rotW = quat.w;
                }
            }
            int wheels = v.wheelInfo != null ? Math.min(4, v.wheelInfo.length) : 0;
            this.wheelCount = wheels;
            for (int w = 0; w < wheels; w++) {
                WheelInfo wi = v.wheelInfo[w];
                if (wi != null) {
                    this.wheelSteer[w] = wi.steering;
                    this.wheelRotation[w] = wi.rotation;
                    this.wheelSkid[w] = wi.skidInfo;
                    this.wheelSuspension[w] = wi.suspensionLength;
                }
            }
        }

        boolean rotEquals(VehicleSnapshot other) {
            return Math.abs(this.rotX - other.rotX) < 1e-4f &&
                   Math.abs(this.rotY - other.rotY) < 1e-4f &&
                   Math.abs(this.rotZ - other.rotZ) < 1e-4f &&
                   Math.abs(this.rotW - other.rotW) < 1e-4f;
        }
    }

    private static final class RenderRestore {
        BaseVehicle vehicle;
        float origJniX, origJniY, origJniZ;
        float origRotX, origRotY, origRotZ, origRotW;
        float origWorldX, origWorldNextX;
        float origWorldY, origWorldNextY;
        float origWorldZ, origWorldLastZ;
        int wheelCount;
        final float[] origWheelSteer = new float[4];
        final float[] origWheelRotation = new float[4];
        final float[] origWheelSkid = new float[4];
        final float[] origWheelSuspension = new float[4];

        final ArrayList<IsoGameCharacter> characters = new ArrayList<>(4);
        final float[][] charCoords = new float[4][6];
        private static final Quaternionf tempRot = new Quaternionf();

        void capture(BaseVehicle v) {
            this.vehicle = v;
            Transform jni = v.jniTransform;
            this.origJniX = jni.origin.x;
            this.origJniY = jni.origin.y;
            this.origJniZ = jni.origin.z;

            jni.getRotation(tempRot);
            this.origRotX = tempRot.x;
            this.origRotY = tempRot.y;
            this.origRotZ = tempRot.z;
            this.origRotW = tempRot.w;

            this.origWorldX = v.getX();
            this.origWorldNextX = v.getNextX();
            this.origWorldY = v.getY();
            this.origWorldNextY = v.getNextY();
            this.origWorldZ = v.getZ();
            this.origWorldLastZ = v.getLastZ();

            int wheels = v.wheelInfo != null ? Math.min(4, v.wheelInfo.length) : 0;
            this.wheelCount = wheels;
            for (int w = 0; w < wheels; w++) {
                WheelInfo wi = v.wheelInfo[w];
                if (wi != null) {
                    this.origWheelSteer[w] = wi.steering;
                    this.origWheelRotation[w] = wi.rotation;
                    this.origWheelSkid[w] = wi.skidInfo;
                    this.origWheelSuspension[w] = wi.suspensionLength;
                }
            }
            this.characters.clear();
        }

        void addCharacter(IsoGameCharacter c) {
            if (c == null) return;
            int idx = this.characters.size();
            if (idx < 4) {
                this.characters.add(c);
                float[] q = this.charCoords[idx];
                q[0] = c.getX();
                q[1] = c.getNextX();
                q[2] = c.getY();
                q[3] = c.getNextY();
                q[4] = c.getZ();
                q[5] = c.getLastZ();
            }
        }

        void restore(MethodHandle updateHandle) {
            if (this.vehicle == null) return;
            BaseVehicle v = this.vehicle;

            v.jniTransform.origin.set(this.origJniX, this.origJniY, this.origJniZ);
            tempRot.set(this.origRotX, this.origRotY, this.origRotZ, this.origRotW);
            v.jniTransform.setRotation(tempRot);

            v.setX(this.origWorldX);
            v.setNextX(this.origWorldNextX);
            v.setY(this.origWorldY);
            v.setNextY(this.origWorldNextY);
            v.setZ(this.origWorldZ);
            v.setLastZ(this.origWorldLastZ);

            for (int w = 0; w < this.wheelCount; w++) {
                WheelInfo wi = v.wheelInfo[w];
                if (wi != null) {
                    wi.steering = this.origWheelSteer[w];
                    wi.rotation = this.origWheelRotation[w];
                    wi.skidInfo = this.origWheelSkid[w];
                    wi.suspensionLength = this.origWheelSuspension[w];
                }
            }

            for (int i = 0; i < this.characters.size(); i++) {
                IsoGameCharacter c = this.characters.get(i);
                float[] q = this.charCoords[i];
                c.setX(q[0]);
                c.setNextX(q[1]);
                c.setY(q[2]);
                c.setNextY(q[3]);
                c.setZ(q[4]);
                c.setLastZ(q[5]);
            }
            this.characters.clear();

            // Collision and shadow polys get rebuilt from the real pose next time the game asks for them
            v.polyDirty = true;

            if (updateHandle != null) {
                try {
                    updateHandle.invokeExact(v);
                } catch (Throwable ignored) {}
            }

            this.vehicle = null;
        }
    }
}
