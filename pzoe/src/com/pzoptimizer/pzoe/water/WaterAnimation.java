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

/**
 * Swimming plays PZOE's own clips (media/anims_X/Bob/Bob_PzoeSwim*.x, from CMU mocap and hand keys) through swim
 * nodes in the idle/movement/run/sprint AnimSets. Those nodes win while PzoeSwim is set and take their clip time
 * from the PzoeSwim*T variables, so the stroke phase lives here: splashes, sounds and the breaststroke surge (baked
 * into the clip's root motion) stay on the stroke. Wading still bends the land walk.
 */
public final class WaterAnimation {
    public static final String TARGET = "zombie/core/skinnedmodel/animation/AnimationPlayer";
    private static final String OWNER = "com/pzoptimizer/pzoe/water/WaterAnimation";
    private static final float TAU = (float) (2.0 * Math.PI);
    private static final Map<IsoPlayer, Motion> motions = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Quaternionf IDENTITY = new Quaternionf();

    static final int TREAD = 0, BREAST = 1, CRAWL = 2, GLIDE = 3, STRUGGLE = 4, STYLES = 5;
    private static final String[] PHASE_VAR = {"PzoeSwimTreadT", "PzoeSwimBreastT", "PzoeSwimCrawlT", "PzoeSwimGlideT", "PzoeSwimStruggleT"};
    // Cycles per second each clip plays at. Breaststroke, crawl and the moving struggle carry root motion sized for
    // these rates (tools/pzoe_swimclips/build_clips.py RATE), so they set the swim speed with the movement modifier.
    private static final float RATE_TREAD = 1f / 8f, RATE_BREAST = 0.55f, RATE_CRAWL = 0.62f,
        RATE_CRAWL_SPRINT = 0.62f * (4.134f * 0.96f) / (3.142f * 1.04f), RATE_GLIDE = 0.5f, RATE_STRUGGLE = 0.75f;
    // Hand entries in the crawl clip (left, right), hands at the surface and the kick in the breaststroke clip.
    private static final float CRAWL_LEFT = 0f, CRAWL_RIGHT = 0.45f, BREAST_HANDS = 0.4f, BREAST_KICK = 0.5f;

    private record Branch(int joint, int end, int[] members) {}

    private static final class Rig {
        final Branch pelvis, leftThigh, rightThigh, leftCalf, rightCalf;

        Rig(SkinningData skin) {
            pelvis = branch(skin, "Pelvis", "Spine");
            leftThigh = branch(skin, "L_Thigh", "L_Calf");
            rightThigh = branch(skin, "R_Thigh", "R_Calf");
            leftCalf = branch(skin, "L_Calf", "L_Foot");
            rightCalf = branch(skin, "R_Calf", "R_Foot");
        }

        boolean usable() {
            return pelvis != null && leftThigh != null && rightThigh != null;
        }
    }

    private static final class Motion {
        SkinningData skin;
        Rig rig;
        float wade, swim, cycle, speed;
        final float[] weight = new float[STYLES], goal = new float[STYLES], phase = new float[STYLES];
        float lastX = Float.NaN, lastY;
        float surface;
        boolean swimming, gliding, varsSet;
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
            Motion gone = motions.isEmpty() ? null : motions.remove(player);
            if (gone != null && gone.varsSet) player.setVariable("PzoeSwim", false);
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

        dt = Math.max(0f, Math.min(0.1f, dt));
        float speed = measure(player, motion, dt);
        if (swimming != motion.swimming) {
            // Jumping or walking in throws up a splash; climbing out a smaller one.
            splash(player, 0f, 0f, swimming ? 0.5f + 0.4f * Math.min(1f, speed / 2.5f) : 0.4f);
            motion.swimming = swimming;
        }
        motion.wade = approach(motion.wade, wading > 0f ? Math.min(1f, 0.55f + wading * 0.45f) : 0f, dt * 5.5f);
        motion.swim = ease(motion.swim, swimming ? 1f : 0f, dt, 0.28f);
        // A swimmer sits in the water plane whatever drives the body, so the waterline (and its foam) is the surface.
        motion.surface = motion.swim > 0f ? SURFACE : 0f;

        if (swimming || motion.varsSet) drive(player, motion, swimming, speed, dt);
        if (motion.wade > 0f) {
            SkinningData skin = animator.getSkinningData();
            if (skin != null && animator.getModelTransformsCount() >= skin.numBones()) {
                if (motion.skin != skin) {
                    motion.skin = skin;
                    motion.rig = new Rig(skin);
                }
                motion.cycle = frac(motion.cycle + dt * 0.94f);
                if (motion.rig.usable()) {
                    wade(animator, motion, (float) Math.sin(motion.cycle * TAU), (float) Math.cos(motion.cycle * TAU));
                }
            }
        }
        if (swimming) sink(animator, WaterSwimming.submersion(player) * motion.weight[STRUGGLE]);
        if (motion.wade <= 0f && motion.swim < 0.002f && !motion.varsSet) motions.remove(player);
    }

    // Sets the swim node variables and advances every clip's phase; the AnimSets pick the node from the state
    // (idle, walk, run, sprint) plus tired/glide, so these only need to say which idle clip and where in it.
    private static void drive(IsoPlayer player, Motion motion, boolean swimming, float speed, float dt) {
        if (!swimming) {
            player.setVariable("PzoeSwim", false);
            motion.varsSet = false;
            return;
        }
        styles(player, motion, speed, dt);
        boolean tired = motion.goal[STRUGGLE] > 0f;
        // Glide while still carried by the last stroke, back to treading once it bleeds off.
        motion.gliding = motion.gliding ? speed > 0.3f : speed > 0.5f;
        float endurance = Math.max(0f, Math.min(1f, player.getStats().get(CharacterStat.ENDURANCE)));
        float[] rate = {
            RATE_TREAD * (0.8f + 0.2f * endurance),
            RATE_BREAST,
            player.isSprinting() ? RATE_CRAWL_SPRINT : RATE_CRAWL,
            RATE_GLIDE,
            RATE_STRUGGLE,
        };
        float[] previous = new float[STYLES];
        for (int i = 0; i < STYLES; i++) {
            previous[i] = motion.phase[i];
            motion.phase[i] = frac(motion.phase[i] + dt * rate[i]);
            player.setVariable(PHASE_VAR[i], motion.phase[i]);
        }
        player.setVariable("PzoeSwim", true);
        player.setVariable("PzoeSwimTired", tired);
        player.setVariable("PzoeSwimGlide", motion.gliding && !tired);
        motion.varsSet = true;
        strokeSplashes(player, motion, previous);
    }

    static boolean locomotion(String state) {
        if (state == null) return false;
        return switch (state) {
            case "idle", "slowidleblend", "movement", "walk", "run", "sprint", "strafe", "strafing", "aim", "aim-sneak",
                "aim-strafe", "turning", "turning180", "turningAim180", "turningIdle180", "turningMovement180" -> true;
            default -> false;
        };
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

    // Style weights only time the splashes now; the clips themselves cross-fade in the animation graph.
    private static void styles(IsoPlayer player, Motion motion, float speed, float dt) {
        boolean local = player.isLocalPlayer();
        boolean stroking = local ? player.isPlayerMoving() : speed > 0.35f;
        boolean fast = stroking && (player.isSprinting() || player.isRunning());
        boolean exhausted = player.getStats().get(CharacterStat.ENDURANCE) < 0.04f;
        float[] target = motion.goal;
        Arrays.fill(target, 0f);
        if (exhausted) {
            target[STRUGGLE] = 1f;
        } else if (stroking) {
            target[fast ? CRAWL : BREAST] = 1f;
        } else {
            target[motion.gliding ? GLIDE : TREAD] = 1f;
        }
        for (int i = 0; i < STYLES; i++) motion.weight[i] = ease(motion.weight[i], target[i], dt, 0.3f);
    }

    private static void strokeSplashes(IsoPlayer player, Motion motion, float[] previous) {
        if (motion.swim < 0.5f) return;
        float[] w = motion.weight, p = motion.phase;
        if (w[CRAWL] > 0.3f) {
            // Each hand going in, ahead of the head and a little to its side.
            float loud = player.isSprinting() ? 0.8f : 0.6f;
            if (crossed(previous[CRAWL], p[CRAWL], CRAWL_LEFT)) stroke(player, 0.5f, 0.15f, 0.35f * w[CRAWL], loud);
            if (crossed(previous[CRAWL], p[CRAWL], CRAWL_RIGHT)) stroke(player, 0.5f, -0.15f, 0.35f * w[CRAWL], loud);
        }
        if (w[BREAST] > 0.3f) {
            // Hands breaking the surface on the way forward, then the kick behind.
            if (crossed(previous[BREAST], p[BREAST], BREAST_HANDS)) stroke(player, 0.35f, 0f, 0.2f * w[BREAST], 0.3f);
            if (crossed(previous[BREAST], p[BREAST], BREAST_KICK)) stroke(player, -0.35f, 0f, 0.28f * w[BREAST], 0.4f);
        }
        // Treading: a soft slosh on each eggbeater circle (six per loop).
        if (w[TREAD] > 0.6f && crossed(frac(previous[TREAD] * 6f), frac(p[TREAD] * 6f), 0f)) sound(player, 0.12f);
        if (w[STRUGGLE] > 0.3f) {
            // The struggle clip slaps a hand down at each quarter, left and right in turn.
            for (float mark = 0.125f; mark < 1f; mark += 0.25f) {
                if (crossed(previous[STRUGGLE], p[STRUGGLE], mark)) stroke(player, 0.25f, 0f, 0.45f * w[STRUGGLE], 0.9f);
            }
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

    private static boolean crossed(float previous, float current, float mark) {
        float advance = frac(current - previous);
        return advance > 0f && advance < 0.5f && frac(mark - previous) < advance;
    }

    private static void splash(IsoPlayer player, float ahead, float side, float strength) {
        var square = player.getCurrentSquare();
        if (square == null || strength <= 0.05f) return;
        float fx = player.getForwardDirectionX(), fy = player.getForwardDirectionY();
        PuddleSplash.waterImpact(square, player.getX() + fx * ahead - fy * side, player.getY() + fy * ahead + fx * side, strength);
    }

    // Drowning: the whole body slips under as the swimmer runs out of strength (model units, the rig is about 0.85 tall).
    private static void sink(AnimationPlayer animator, float amount) {
        if (amount <= 0.001f) return;
        float drop = 0.25f * amount;
        int count = animator.getModelTransformsCount();
        for (int i = 0; i < count; i++) animator.getModelTransformAt(i).m13 -= drop;
    }

    private static final float SURFACE = 0.006f;

    private static float approach(float value, float target, float limit) {
        return value + Math.max(-limit, Math.min(limit, target - value));
    }

    // Frame-rate independent exponential follow with time constant tau seconds.
    private static float ease(float value, float target, float dt, float tau) {
        return value + (target - value) * (1f - (float) Math.exp(-dt / tau));
    }

    static float frac(float v) {
        return v - (float) Math.floor(v);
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
