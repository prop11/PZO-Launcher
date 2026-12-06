package com.pzoptimizer.pzoe.water;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.pzoe.PuddleSplash;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.util.vector.Matrix4f;
import zombie.characters.CharacterStat;
import zombie.characters.IsoPlayer;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.model.SkinningData;
import zombie.network.GameServer;

public final class WaterAnimation {
    public static final String TARGET = "zombie/core/skinnedmodel/animation/AnimationPlayer";
    private static final String OWNER = "com/pzoptimizer/pzoe/water/WaterAnimation";
    private static final float TAU = (float) (2.0 * Math.PI);
    private static final Map<IsoPlayer, Motion> motions = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Quaternionf IDENTITY = new Quaternionf();

    // Swim styles, blended by weight: treading water, breaststroke, front crawl, gliding, exhausted struggling.
    static final int TREAD = 0, BREAST = 1, CRAWL = 2, GLIDE = 3, STRUGGLE = 4, STYLES = 5;
    // Limb directions per pose, in the body frame after the yaw fix: x back (+) / forward (-), y up, z the limb's
    // own side outward. Right-side limbs get z mirrored when the pose is applied.
    static final int NECK = 0, L_ARM = 1, R_ARM = 2, L_FORE = 3, R_FORE = 4, L_THIGH = 5, R_THIGH = 6,
        L_CALF = 7, R_CALF = 8, L_FOOT = 9, R_FOOT = 10, LIMBS = 11;

    private record Branch(int joint, int end, int[] members) {}

    private static final class Rig {
        final Branch pelvis, neck, leftThigh, rightThigh, leftCalf, rightCalf, leftArm, rightArm, leftForearm, rightForearm;
        final Branch leftFoot, rightFoot;
        final Branch[] limbs;

        Rig(SkinningData skin, AnimationPlayer animator) {
            pelvis = branch(skin, "Pelvis", "Spine");
            neck = branch(skin, "Neck", "Head");
            leftThigh = branch(skin, "L_Thigh", "L_Calf");
            rightThigh = branch(skin, "R_Thigh", "R_Calf");
            leftCalf = branch(skin, "L_Calf", "L_Foot");
            rightCalf = branch(skin, "R_Calf", "R_Foot");
            leftFoot = branch(skin, "L_Foot", "L_Toe0");
            rightFoot = branch(skin, "R_Foot", "R_Toe0");
            leftArm = branch(skin, "L_UpperArm", "L_Forearm");
            rightArm = branch(skin, "R_UpperArm", "R_Forearm");
            leftForearm = branch(skin, "L_Forearm", "L_Hand");
            rightForearm = branch(skin, "R_Forearm", "R_Hand");
            limbs = new Branch[] {neck, leftArm, rightArm, leftForearm, rightForearm, leftThigh, rightThigh,
                leftCalf, rightCalf, leftFoot, rightFoot};
            int count = skin.numBones();
            int[] parents = new int[count];
            for (int i = 0; i < count; i++) parents[i] = skin.getParentBoneIdx(i);
            transforms = new Matrix4f[count];
            for (int i = 0; i < count; i++) transforms[i] = animator.getModelTransformAt(i);
            SwimRig built = null;
            if (skin.boneOffset != null && skin.boneOffset.size() >= count) {
                built = new SwimRig(skin.boneOffset, transforms, parents, skin.boneIndices);
                if (!built.usable()) built = null;
            }
            swim = built;
        }

        final SwimRig swim;
        final Matrix4f[] transforms;

        boolean usable() {
            return pelvis != null && leftThigh != null && rightThigh != null && leftArm != null && rightArm != null;
        }
    }

    // Blended swim pose: limb directions plus body pitch, height, roll and head turn.
    static final class Pose {
        final float[] limb = new float[LIMBS * 3];
        // pitch: forward lean in radians (about 1.4 lies flat); lift: pelvis height change (the rig is about 0.85
        // tall, pelvis at 0.49, and the water surface is y = 0); roll: positive lifts the left shoulder;
        // arch: chest up from the waist; turn: head turn, positive to the left.
        float pitch, lift, roll, arch, turn, surge;

        void clear() {
            Arrays.fill(limb, 0f);
            pitch = lift = roll = arch = turn = surge = 0f;
        }

        void add(int index, float weight, float x, float y, float z) {
            float length = (float) Math.sqrt(x * x + y * y + z * z);
            if (length < 1e-5f || weight <= 0f) return;
            weight /= length;
            limb[index * 3] += x * weight;
            limb[index * 3 + 1] += y * weight;
            limb[index * 3 + 2] += z * weight;
        }

        void add(int index, float weight, float[] v) {
            add(index, weight, v[0], v[1], v[2]);
        }

        // Two styles mid-blend can point a limb opposite ways (crawl arm back, breaststroke arm forward) and the
        // sum shrinks to nothing and spins. Topping it up with a side-out direction (up for the head) keeps it
        // turning smoothly through the gap instead; no stroke ever points a limb that way's opposite.
        void finish() {
            for (int i = 0; i < LIMBS; i++) {
                int o = i * 3;
                float length = (float) Math.sqrt(limb[o] * limb[o] + limb[o + 1] * limb[o + 1] + limb[o + 2] * limb[o + 2]);
                if (length >= 1f) continue;
                limb[o + (i == NECK ? 1 : 2)] += 1f - length;
            }
        }
    }

    private static final class Motion {
        SkinningData skin;
        Rig rig;
        float wade, swim, cycle, speed;
        final float[] weight = new float[STYLES], goal = new float[STYLES];
        float lastX = Float.NaN, lastY;
        float surface;
        volatile float surge = 1f;
        boolean swimming;
        float lastAngle = Float.NaN, turnRate;
        final Pose pose = new Pose();
        final float[] key = new float[3];
        final Quaternionf rotation = new Quaternionf();
        final Vector3f direction = new Vector3f(), target = new Vector3f(), vector = new Vector3f();
    }

    private WaterAnimation() {}

    public static void pose(AnimationPlayer animator, float dt) {
        if (GameServer.server || !(animator.getIsoGameCharacter() instanceof IsoPlayer player)
            || animator.parentPlayer != null) return;
        if (player.isDead() || player.isOnFloor() || player.isClimbing() || player.isFalling()
            || player.isAttacking() || player.getVehicle() != null || animator.isRagdolling()
            || !locomotion(player.getActionStateName())) {
            if (!motions.isEmpty()) motions.remove(player);
            return;
        }
        var movement = player.getMovementLastFrame();
        boolean moving = player.isPlayerMoving() || travelled(movement.getX(), movement.getY());
        boolean swimming = WaterSwimming.isSwimming(player);
        float wading = !swimming && moving ? WaterWading.depth(player) : 0f;
        Motion motion = motions.get(player);
        if (motion == null) {
            if (!swimming && wading <= 0f) return;
            motion = new Motion();
            // Only a swimmer arriving on the move splashes, not one whose record was dropped by an attack or a fall.
            motion.swimming = swimming && !moving;
            motions.put(player, motion);
        }
        SkinningData skin = animator.getSkinningData();
        if (skin == null || animator.getModelTransformsCount() < skin.numBones()) return;
        if (motion.skin != skin) {
            motion.skin = skin;
            motion.rig = new Rig(skin, animator);
        }
        if (!motion.rig.usable()) return;

        dt = Math.max(0f, Math.min(0.1f, dt));
        float speed = measure(player, motion, dt);
        if (swimming != motion.swimming) {
            // Jumping or walking in throws up a splash; climbing out a smaller one.
            splash(player, 0f, 0f, swimming ? 0.5f + 0.4f * Math.min(1f, speed / 2.5f) : 0.4f);
            motion.swimming = swimming;
        }
        motion.wade = approach(motion.wade, wading > 0f ? Math.min(1f, 0.55f + wading * 0.45f) : 0f, dt * 5.5f);
        motion.swim = ease(motion.swim, swimming ? 1f : 0f, dt, 0.28f);
        if (motion.wade <= 0f && motion.swim < 0.002f) {
            motions.remove(player);
            return;
        }
        motion.surface = 0f;
        float stroking = motion.swim > 0f ? styles(player, motion, swimming, speed, dt) : 0f;
        float previous = motion.cycle;
        motion.cycle = frac(motion.cycle + dt * (motion.swim > 0.05f ? rate(player, motion, speed) : 0.94f));
        if (motion.wade > 0f) {
            wade(animator, motion, (float) Math.sin(motion.cycle * TAU), (float) Math.cos(motion.cycle * TAU));
        }
        if (motion.swim > 0f) {
            strokeSplashes(player, motion, previous, motion.cycle);
            turnRate(animator, motion, dt);
            Pose pose = motion.pose;
            build(pose, motion.weight, motion.cycle, motion.key, WaterSwimming.submersion(player));
            // Lean into turns while travelling: turning right (angle rising) drops the right shoulder.
            float travel = motion.weight[BREAST] + motion.weight[CRAWL] + motion.weight[GLIDE];
            pose.roll += clamp(motion.turnRate * 0.3f, -0.35f, 0.35f) * travel;
            motion.surge = swimming ? mix(1f, pose.surge, motion.swim) : 1f;
            apply(animator, motion, pose, smooth(motion.swim));
        } else {
            motion.surge = 1f;
        }
    }

    static boolean locomotion(String state) {
        if (state == null) return false;
        return switch (state) {
            case "idle", "slowidleblend", "movement", "walk", "run", "sprint", "strafe", "strafing", "aim", "aim-sneak",
                "aim-strafe", "turning", "turning180", "turningAim180", "turningIdle180", "turningMovement180" -> true;
            default -> false;
        };
    }

    // Movement multiplier from the stroke rhythm: a breaststroke surges on the kick and slows in the glide.
    public static float surge(IsoPlayer player) {
        Motion motion = motions.get(player);
        return motion == null ? 1f : motion.surge;
    }

    private static float measure(IsoPlayer player, Motion motion, float dt) {
        float x = player.getX(), y = player.getY();
        if (Float.isNaN(motion.lastX) || dt <= 0f) {
            motion.lastX = x;
            motion.lastY = y;
            return motion.speed;
        }
        float dx = x - motion.lastX, dy = y - motion.lastY;
        motion.lastX = x;
        motion.lastY = y;
        if (dx * dx + dy * dy > 4f) return motion.speed;
        // Speed through the water, not over the ground, so drifting downstream doesn't look like swimming.
        float vx = dx / dt - WaterSwimming.flowX(player), vy = dy / dt - WaterSwimming.flowY(player);
        motion.speed = ease(motion.speed, (float) Math.sqrt(vx * vx + vy * vy), dt, 0.35f);
        return motion.speed;
    }

    private static float styles(IsoPlayer player, Motion motion, boolean swimming, float speed, float dt) {
        boolean local = player.isLocalPlayer();
        boolean stroking = swimming && (local ? player.isPlayerMoving() : speed > 0.35f);
        boolean fast = stroking && (player.isSprinting() || player.isRunning());
        boolean exhausted = swimming && player.getStats().get(CharacterStat.ENDURANCE) < 0.04f;
        float[] target = motion.goal;
        Arrays.fill(target, 0f);
        if (exhausted) {
            target[STRUGGLE] = 1f;
        } else if (stroking) {
            target[fast ? CRAWL : BREAST] = 1f;
        } else {
            float glide = Math.max(0f, Math.min(1f, (speed - 0.15f) / 0.6f));
            target[GLIDE] = glide;
            target[TREAD] = 1f - glide;
        }
        float total = 0f;
        for (int i = 0; i < STYLES; i++) {
            motion.weight[i] = ease(motion.weight[i], target[i], dt, i == GLIDE ? 0.2f : 0.32f);
            total += motion.weight[i];
        }
        if (total > 1e-4f) for (int i = 0; i < STYLES; i++) motion.weight[i] /= total;
        else motion.weight[TREAD] = 1f;
        return motion.weight[BREAST] + motion.weight[CRAWL];
    }

    // Strokes per second follow the actual speed, so a slow or loaded swimmer strokes slowly instead of sliding.
    private static float rate(IsoPlayer player, Motion motion, float speed) {
        float endurance = Math.max(0f, Math.min(1f, player.getStats().get(CharacterStat.ENDURANCE)));
        float tired = 0.75f + 0.25f * endurance;
        float[] w = motion.weight;
        return (w[TREAD] * 0.72f
            + w[BREAST] * clamp(speed / 1.15f, 0.42f, 0.95f)
            + w[CRAWL] * clamp(speed / 1.5f, 0.5f, 1.05f)
            + w[GLIDE] * 0.3f) * tired
            + w[STRUGGLE] * 1.5f;
    }

    private static void strokeSplashes(IsoPlayer player, Motion motion, float previous, float cycle) {
        if (motion.swim < 0.5f) return;
        float[] w = motion.weight;
        float advance = frac(cycle - previous);
        boolean sprint = player.isSprinting();
        if (w[CRAWL] > 0.3f) {
            // Each hand going in, ahead of the head and a little to its side.
            float loud = sprint ? 0.8f : 0.6f;
            if (crossed(previous, advance, 0f)) stroke(player, 0.5f, 0.15f, 0.35f * w[CRAWL], loud);
            if (crossed(previous, advance, 0.5f)) stroke(player, 0.5f, -0.15f, 0.35f * w[CRAWL], loud);
        }
        if (w[BREAST] > 0.3f) {
            // Hands breaking the surface on the way forward, then the kick behind.
            if (crossed(previous, advance, 0.4f)) stroke(player, 0.35f, 0f, 0.2f * w[BREAST], 0.3f);
            if (crossed(previous, advance, 0.5f)) stroke(player, -0.35f, 0f, 0.28f * w[BREAST], 0.4f);
        }
        if (w[TREAD] > 0.6f && crossed(previous, advance, 0f)) sound(player, 0.12f);
        if (w[STRUGGLE] > 0.3f && (crossed(previous, advance, 0.2f) || crossed(previous, advance, 0.57f))) {
            stroke(player, 0.25f, 0f, 0.45f * w[STRUGGLE], 0.9f);
        }
    }

    private static void stroke(IsoPlayer player, float ahead, float side, float strength, float volume) {
        splash(player, ahead, side, strength);
        sound(player, volume);
    }

    // The stock footstep event with the surface and puddle materials forced to water (see WaterSwimming.footstep
    // hooks) is a splash; land footsteps are muted while swimming.
    private static void sound(IsoPlayer player, float volume) {
        var emitter = player.getEmitter();
        if (emitter != null) emitter.playFootsteps("HumanFootstepsCombined", volume);
    }

    private static boolean crossed(float previous, float advance, float mark) {
        return advance > 0f && frac(mark - previous) < advance;
    }

    private static void splash(IsoPlayer player, float ahead, float side, float strength) {
        var square = player.getCurrentSquare();
        if (square == null || strength <= 0.05f) return;
        float fx = player.getForwardDirectionX(), fy = player.getForwardDirectionY();
        PuddleSplash.waterImpact(square, player.getX() + fx * ahead - fy * side, player.getY() + fy * ahead + fx * side, strength);
    }

    static void build(Pose pose, float[] weight, float cycle, float[] key, float submersion) {
        pose.clear();
        if (weight[TREAD] > 0f) tread(pose, weight[TREAD], cycle);
        if (weight[BREAST] > 0f) breast(pose, weight[BREAST], cycle, key);
        if (weight[CRAWL] > 0f) crawl(pose, weight[CRAWL], cycle);
        if (weight[GLIDE] > 0f) glide(pose, weight[GLIDE], cycle);
        if (weight[STRUGGLE] > 0f) struggle(pose, weight[STRUGGLE], cycle, submersion);
        pose.finish();
    }

    // Speed over a breaststroke: builds through the kick, then bleeds off in the glide. Averages 1 over a cycle.
    static float breastSurge(float cycle) {
        return 1f + 0.62f * (kickPulse(cycle) - KICK_MEAN);
    }

    private static float kickPulse(float cycle) {
        float g = frac(cycle - 0.45f);
        return smoothstep(0f, 0.12f, g) * (float) Math.exp(-Math.max(0f, g - 0.12f) * 3.2f) * smoothstep(1f, 0.8f, g);
    }

    private static final float KICK_MEAN;

    static {
        float sum = 0f;
        for (int i = 0; i < 1000; i++) sum += kickPulse(i / 1000f);
        KICK_MEAN = sum / 1000f;
    }

    // Upright, shoulders at the surface: sculling hands and an eggbeater kick, each leg circling half a turn apart.
    private static void tread(Pose p, float w, float cycle) {
        float a = cycle * TAU, sweep = (float) Math.sin(a), scull = (float) Math.cos(a);
        p.pitch += w * 0.18f;
        p.lift += w * (-0.72f + 0.015f * (float) Math.sin(a * 2f));
        p.arch += w * 0.05f;
        p.surge += w;
        p.add(NECK, w, -0.15f, 1f, 0f);
        for (int side = 0; side < 2; side++) {
            p.add(L_ARM + side, w, -0.35f + 0.3f * sweep, -0.3f, 0.88f);
            p.add(L_FORE + side, w, -0.75f + 0.15f * sweep, -0.3f, 0.35f + 0.45f * scull);
            float leg = a + side * (float) Math.PI;
            p.add(L_THIGH + side, w, -0.5f, -0.72f, 0.32f);
            p.add(L_CALF + side, w, 0.15f + 0.45f * (float) Math.cos(leg), -0.85f, 0.35f + 0.35f * (float) Math.sin(leg));
            p.add(L_FOOT + side, w, -0.6f, -0.5f, 0.4f);
        }
    }

    private static final float[] ARM_TIMES = {0f, 0.12f, 0.32f, 0.45f};
    private static final float[] BREAST_ARM = {-1f, -0.05f, 0.08f, -0.75f, -0.1f, 0.65f, 0.05f, -0.55f, 0.85f, -1f, -0.05f, 0.08f};
    private static final float[] BREAST_FORE = {-1f, -0.05f, 0.02f, -0.7f, -0.2f, 0.7f, -0.55f, -0.7f, -0.35f, -1f, 0f, 0.02f};
    private static final float[] LEG_TIMES = {0f, 0.30f, 0.43f, 0.56f, 0.72f};
    private static final float[] BREAST_THIGH = {0.98f, -0.1f, 0.06f, 0.98f, -0.1f, 0.06f, 0.62f, -0.68f, 0.38f,
        0.95f, -0.2f, 0.3f, 0.98f, -0.1f, 0.06f};
    private static final float[] BREAST_CALF = {0.98f, -0.05f, 0.03f, 0.98f, -0.05f, 0.03f, -0.15f, 0.75f, 0.45f,
        0.85f, -0.1f, 0.5f, 0.98f, -0.05f, 0.03f};
    private static final float[] BREAST_FOOT = {1f, -0.1f, 0f, 1f, -0.1f, 0f, 0.2f, -0.95f, 0.4f, 0.6f, -0.5f, 0.3f, 1f, -0.1f, 0f};
    private static final float[] HEAD_TIMES = {0f, 0.14f, 0.26f, 0.4f, 0.5f};
    private static final float[] BREAST_NECK = {-1f, 0.15f, 0f, -0.7f, 0.6f, 0f, -0.3f, 1f, 0f, -0.6f, 0.7f, 0f, -1f, 0.15f, 0f};
    private static final float[] PITCH_TIMES = {0f, 0.12f, 0.28f, 0.42f, 0.56f};
    private static final float[] BREAST_PITCH = {1.40f, 1.30f, 1.10f, 1.24f, 1.42f};
    private static final float[] LIFT_TIMES = {0f, 0.25f, 0.45f, 0.6f};
    private static final float[] BREAST_LIFT = {-0.52f, -0.49f, -0.51f, -0.53f};
    private static final float[] BREAST_ARCH = {0f, 0.12f, 0.24f, 0.1f, 0f};

    // Out-sweep, in-sweep under the chest with the head up to breathe, hands shoot forward, frog kick, long glide.
    private static void breast(Pose p, float w, float cycle, float[] k) {
        p.pitch += w * keyed(cycle, PITCH_TIMES, BREAST_PITCH);
        p.lift += w * keyed(cycle, LIFT_TIMES, BREAST_LIFT);
        p.arch += w * keyed(cycle, HEAD_TIMES, BREAST_ARCH);
        p.surge += w * breastSurge(cycle);
        p.add(NECK, w, keyed(cycle, HEAD_TIMES, BREAST_NECK, k));
        for (int side = 0; side < 2; side++) {
            p.add(L_ARM + side, w, keyed(cycle, ARM_TIMES, BREAST_ARM, k));
            p.add(L_FORE + side, w, keyed(cycle, ARM_TIMES, BREAST_FORE, k));
            p.add(L_THIGH + side, w, keyed(cycle, LEG_TIMES, BREAST_THIGH, k));
            p.add(L_CALF + side, w, keyed(cycle, LEG_TIMES, BREAST_CALF, k));
            p.add(L_FOOT + side, w, keyed(cycle, LEG_TIMES, BREAST_FOOT, k));
        }
    }

    // Alternating arms half a cycle apart with high-elbow recovery, body roll toward the recovering arm,
    // a breath to the right on every cycle and a six-beat flutter kick.
    private static void crawl(Pose p, float w, float cycle) {
        float a = cycle * TAU;
        p.pitch += w * 1.42f;
        p.lift += w * (-0.51f + 0.008f * (float) Math.sin(a * 2f));
        p.roll += w * -0.55f * (float) Math.sin(a);
        p.surge += w * (1f + 0.06f * (float) Math.sin(a * 2f));
        float breath = bump(cycle, 0.05f, 0.4f);
        p.turn += w * -1.1f * breath;
        p.add(NECK, w, -1f, 0.12f + 0.2f * breath, 0f);
        for (int side = 0; side < 2; side++) {
            float q = frac(cycle + side * 0.5f);
            if (q < 0.5f) {
                // Pull: hand from the catch ahead, down under the body, out past the hip, forearm leading.
                float u = q / 0.5f, arm = (float) Math.PI * u, fore = (float) Math.PI * smoothstep(0f, 0.8f, u);
                p.add(L_ARM + side, w, -(float) Math.cos(arm), -0.9f * (float) Math.sin(arm) - 0.1f, 0.12f);
                p.add(L_FORE + side, w, -(float) Math.cos(fore), -(float) Math.sin(fore) - 0.08f, -0.05f);
            } else {
                // Recovery over the water: elbow high and out, forearm hanging, then reaching for the entry.
                float u = (q - 0.5f) / 0.5f, arc = (float) Math.sin(Math.PI * u);
                p.add(L_ARM + side, w, (float) Math.cos(Math.PI * u), -0.1f + 0.7f * arc, 0.12f + 0.55f * arc);
                if (u < 0.5f) {
                    float s = smoothstep(0f, 1f, u / 0.5f);
                    p.add(L_FORE + side, w, mix(1f, 0.1f, s), mix(-0.08f, -0.95f, s), mix(-0.05f, -0.1f, s));
                } else {
                    float s = smoothstep(0f, 1f, (u - 0.5f) / 0.5f);
                    p.add(L_FORE + side, w, mix(0.1f, -1f, s), mix(-0.95f, -0.08f, s), mix(-0.1f, -0.05f, s));
                }
            }
            float sign = side == 0 ? 1f : -1f, kick = a * 3f;
            p.add(L_THIGH + side, w, 0.98f, -0.06f + 0.14f * sign * (float) Math.sin(kick), 0.06f);
            p.add(L_CALF + side, w, 0.97f, -0.04f + 0.22f * sign * (float) Math.sin(kick - 0.9f), 0.03f);
            p.add(L_FOOT + side, w, 1f, -0.08f + 0.1f * sign * (float) Math.sin(kick - 1.4f), 0f);
        }
    }

    // Streamlined: arms together overhead, legs trailing, carried by the last stroke.
    private static void glide(Pose p, float w, float cycle) {
        float drift = 0.02f * (float) Math.sin(cycle * TAU);
        p.pitch += w * 1.45f;
        p.lift += w * (-0.53f + drift * 0.5f);
        p.surge += w;
        p.add(NECK, w, -1f, 0.1f, 0f);
        for (int side = 0; side < 2; side++) {
            p.add(L_ARM + side, w, -1f, 0.02f + drift, 0.1f);
            p.add(L_FORE + side, w, -1f, 0.02f, 0.03f);
            p.add(L_THIGH + side, w, 0.98f, -0.05f - drift, 0.05f);
            p.add(L_CALF + side, w, 0.98f, -0.04f, 0.03f);
            p.add(L_FOOT + side, w, 1f, -0.05f, 0f);
        }
    }

    // Out of breath: upright, head back for air, arms slapping down out of step, legs kicking hard, sinking lower.
    private static void struggle(Pose p, float w, float cycle, float submersion) {
        float a = cycle * TAU;
        p.pitch += w * (-0.05f + 0.08f * (float) Math.sin(a));
        p.lift += w * (-0.76f + 0.04f * (float) Math.sin(a) - 0.25f * submersion);
        p.surge += w;
        p.add(NECK, w, 0.25f, 1f, 0f);
        for (int side = 0; side < 2; side++) {
            float q = (cycle + side * 0.37f) * TAU;
            p.add(L_ARM + side, w, -0.55f + 0.25f * (float) Math.cos(q), 0.25f - 0.75f * Math.max(0f, (float) Math.sin(q)), 0.6f);
            p.add(L_FORE + side, w, -0.6f, 0.4f - 0.9f * Math.max(0f, (float) Math.sin(q + 0.6f)), 0.25f);
            // Two harmonics make the kick ragged while still looping cleanly.
            float leg = q + 0.9f;
            float kick = (float) Math.sin(leg) + 0.4f * (float) Math.sin(leg * 2f + 1.3f);
            p.add(L_THIGH + side, w, -0.3f + 0.25f * kick, -0.9f, 0.2f);
            p.add(L_CALF + side, w, 0.18f * kick, -1f, 0.15f);
            p.add(L_FOOT + side, w, -0.5f, -0.6f, 0f);
        }
    }

    private static void apply(AnimationPlayer animator, Motion m, Pose pose, float weight) {
        Rig rig = m.rig;
        SwimRig swim = rig.swim;
        if (swim == null) return;
        swim.solve(pose, 0f);
        Matrix4f[] model = rig.transforms;
        for (int i = 0; i < model.length; i++) model[i] = animator.getModelTransformAt(i);
        swim.apply(model, weight);
        // The swimmer now sits in the water plane, so the line is the surface itself.
        m.surface = SURFACE;
    }

    private static final float SURFACE = 0.006f;

    private static float approach(float value, float target, float limit) {
        return value + Math.max(-limit, Math.min(limit, target - value));
    }

    // Frame-rate independent exponential follow with time constant tau seconds.
    private static float ease(float value, float target, float dt, float tau) {
        return value + (target - value) * (1f - (float) Math.exp(-dt / tau));
    }

    private static float smooth(float t) {
        t = clamp(t, 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    static float smoothstep(float edge0, float edge1, float x) {
        return smooth((x - edge0) / (edge1 - edge0));
    }

    // 0 outside [start, end], rising to 1 in the middle.
    private static float bump(float x, float start, float end) {
        if (x <= start || x >= end) return 0f;
        return (float) Math.sin(Math.PI * (x - start) / (end - start));
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static float frac(float v) {
        return v - (float) Math.floor(v);
    }

    // Cyclic keyframes: times ascending in [0, 1), the last key eases back into the first at 1.
    static float[] keyed(float cycle, float[] times, float[] values, float[] out) {
        int n = times.length, i = n - 1;
        for (int j = 0; j < n - 1; j++) {
            if (cycle < times[j + 1]) {
                i = j;
                break;
            }
        }
        int next = (i + 1) % n;
        float end = next == 0 ? 1f : times[next];
        float t = smooth((cycle - times[i]) / Math.max(1e-4f, end - times[i]));
        for (int c = 0; c < 3; c++) out[c] = mix(values[i * 3 + c], values[next * 3 + c], t);
        return out;
    }

    static float keyed(float cycle, float[] times, float[] values) {
        int n = times.length, i = n - 1;
        for (int j = 0; j < n - 1; j++) {
            if (cycle < times[j + 1]) {
                i = j;
                break;
            }
        }
        int next = (i + 1) % n;
        float end = next == 0 ? 1f : times[next];
        return mix(values[i], values[next], smooth((cycle - times[i]) / Math.max(1e-4f, end - times[i])));
    }

    private static void turnRate(AnimationPlayer animator, Motion motion, float dt) {
        float angle = animator.getAngle();
        if (!Float.isNaN(motion.lastAngle) && dt > 0f) {
            float rate = clamp(travelYaw(motion.lastAngle, angle) / dt, -6f, 6f);
            motion.turnRate = ease(motion.turnRate, rate, dt, 0.15f);
        }
        motion.lastAngle = angle;
    }

    // Turn speed caps in radians per second: the faster the stroke the wider the circle. At crawl speed
    // (about 1.3 squares a second) this is a turning radius of a square or so.
    private static float maxTurn(IsoPlayer player) {
        float rate;
        if (!player.isPlayerMoving()) rate = 2.3f;
        else if (player.isSprinting()) rate = 0.9f;
        else if (player.isRunning()) rate = 1.15f;
        else rate = 1.45f;
        if (player.getStats().get(CharacterStat.ENDURANCE) < 0.1f) rate *= 0.7f;
        return rate;
    }

    /**
     * AnimationPlayer.doAnglesInternal: the facing (and with it the direction of travel, since Build 42 moves along
     * the root motion) swings toward the input at a capped rate while swimming, easing in and out near the target,
     * instead of snapping round. Only the local player: remote facings come from the network.
     */
    public static float turnStep(AnimationPlayer animator, float stock, float angle, float target, float deltaT) {
        if (!(animator.getIsoGameCharacter() instanceof IsoPlayer player) || !player.isLocalPlayer()
                || !WaterSwimming.isSwimming(player) || deltaT <= 0f) return stock;
        float base = 0.15f * zombie.GameTime.instance.getMultiplierFromTimeDelta(deltaT);
        if (base <= 1e-6f) return stock;
        float diff = Math.abs(travelYaw(angle, target));
        float rate = Math.min(maxTurn(player), 2.5f * diff + 0.12f);
        return rate * deltaT / base;
    }

    // The stock turn animations rotate the body through their root motion; swimmers steer with turnStep instead.
    public static float turnDeferred(AnimationPlayer animator, float stock) {
        return animator.getIsoGameCharacter() instanceof IsoPlayer player && player.isLocalPlayer()
            && WaterSwimming.isSwimming(player) ? 0f : stock;
    }

    static boolean travelled(float dx, float dy) {
        float distance = dx * dx + dy * dy;
        return distance > 1e-8f && distance < 0.25f;
    }

    static float travelYaw(float facing, float travel) {
        return (float) Math.IEEEremainder(travel - facing, TAU);
    }

    private static void wade(AnimationPlayer animator, Motion m, float stride, float phase) {
        Rig rig = m.rig;
        bend(animator, m, rig.pelvis, 0.11f * m.wade, -0.04f * m.wade);
        step(animator, m, rig.leftThigh, rig.leftCalf, stride, phase, m.wade);
        step(animator, m, rig.rightThigh, rig.rightCalf, -stride, -phase, m.wade);
    }

    private static void step(AnimationPlayer animator, Motion m, Branch thigh, Branch calf, float stride, float phase, float weight) {
        float lift = Math.max(0f, phase);
        aim(animator, m, thigh, -stride * 0.46f - lift * 0.19f, -0.96f + 0.39f * lift, 0f, weight);
        aim(animator, m, calf, 0.67f * lift + stride * 0.10f, -0.94f + 0.26f * lift, 0f, weight);
    }

    public static float waterline(IsoPlayer player, float standing) {
        Motion motion = motions.get(player);
        if (motion == null || motion.surface <= 0f) return standing;
        return mix(standing, Math.min(standing, motion.surface), motion.swim);
    }

    private static float mix(float a, float b, float weight) {
        return a + (b - a) * weight;
    }

    private static Branch branch(SkinningData skin, String joint, String end) {
        Integer root = skin.boneIndices.get("Bip01_" + joint), tip = skin.boneIndices.get("Bip01_" + end);
        int count = skin.numBones();
        if (root == null || tip == null || root < 0 || tip < 0 || root >= count || tip >= count) return null;
        int[] members = new int[count];
        int used = 0;
        for (int i = 0; i < count; i++) {
            int parent = i;
            for (int steps = 0; steps < count && parent >= 0 && parent < count; steps++) {
                if (parent == root) {
                    members[used++] = i;
                    break;
                }
                parent = skin.getParentBoneIdx(parent);
            }
        }
        return new Branch(root, tip, Arrays.copyOf(members, used));
    }

    private static void aim(AnimationPlayer animator, Motion m, Branch branch, float x, float y, float z, float weight) {
        if (branch == null) return;
        Matrix4f joint = animator.getModelTransformAt(branch.joint()), tip = animator.getModelTransformAt(branch.end());
        Vector3f from = m.direction.set(tip.m03 - joint.m03, tip.m13 - joint.m13, tip.m23 - joint.m23);
        if (from.lengthSquared() < 0.000001f) return;
        // The human rig faces -Z, with its left shoulder along +X.
        m.target.set(z, y, x).normalize();
        from.normalize();
        m.rotation.rotationTo(from, m.target).slerp(IDENTITY, 1f - weight);
        rotate(animator, m, branch, joint, 0f);
    }

    private static void bend(AnimationPlayer animator, Motion m, Branch branch, float angle, float yOffset) {
        m.rotation.rotationX(-angle);
        rotate(animator, m, branch, animator.getModelTransformAt(branch.joint()), yOffset);
    }

    private static void rotate(AnimationPlayer animator, Motion motion, Branch branch, Matrix4f joint, float yOffset) {
        float x = joint.m03, y = joint.m13, z = joint.m23;
        for (int member : branch.members()) rotateAt(animator.getModelTransformAt(member), motion.rotation, motion.vector, x, y, z, yOffset);
    }

    // Edit model-space bones after stock root motion and reparenting have been resolved.
    static void rotateAt(Matrix4f matrix, Quaternionf rotation, Vector3f vector, float x, float y, float z, float yOffset) {
        rotation.transform(vector.set(matrix.m00, matrix.m10, matrix.m20));
        matrix.m00 = vector.x; matrix.m10 = vector.y; matrix.m20 = vector.z;
        rotation.transform(vector.set(matrix.m01, matrix.m11, matrix.m21));
        matrix.m01 = vector.x; matrix.m11 = vector.y; matrix.m21 = vector.z;
        rotation.transform(vector.set(matrix.m02, matrix.m12, matrix.m22));
        matrix.m02 = vector.x; matrix.m12 = vector.y; matrix.m22 = vector.z;
        rotation.transform(vector.set(matrix.m03 - x, matrix.m13 - y, matrix.m23 - z));
        matrix.m03 = x + vector.x;
        matrix.m13 = y + vector.y + yOffset;
        matrix.m23 = z + vector.z;
    }

    public static boolean patch(ClassNode node) {
        var method = AsmSupport.findMethod(node, "updateAnimation_StandardAnimation", "(F)V");
        var angles = AsmSupport.findMethod(node, "doAnglesInternal", "(F)V");
        if (method == null || angles == null) return false;
        InsnList turn = new InsnList();
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, "angleStepDelta", "F"));
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, "angle", "F"));
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, "targetAngle", "F"));
        turn.add(new VarInsnNode(Opcodes.FLOAD, 1));
        turn.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "turnStep", "(L" + TARGET + ";FFFF)F", false));
        turn.add(new FieldInsnNode(Opcodes.PUTFIELD, TARGET, "angleStepDelta", "F"));
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new VarInsnNode(Opcodes.ALOAD, 0));
        turn.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET, "deferredRotationWeight", "F"));
        turn.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "turnDeferred", "(L" + TARGET + ";F)F", false));
        turn.add(new FieldInsnNode(Opcodes.PUTFIELD, TARGET, "deferredRotationWeight", "F"));
        angles.instructions.insert(turn);
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call) || !TARGET.equals(call.owner)
                || !"UpdateSkinTransforms".equals(call.name) || !"()V".equals(call.desc)) continue;
            InsnList animate = new InsnList();
            animate.add(new VarInsnNode(Opcodes.ALOAD, 0));
            animate.add(new VarInsnNode(Opcodes.FLOAD, 1));
            animate.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "pose", "(L" + TARGET + ";F)V", false));
            method.instructions.insertBefore(call, animate);
            return true;
        }
        return false;
    }
}
