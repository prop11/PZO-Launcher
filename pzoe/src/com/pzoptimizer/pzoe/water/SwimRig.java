package com.pzoptimizer.pzoe.water;

import java.util.List;
import java.util.Map;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.lwjgl.util.vector.Matrix4f;

/**
 * Builds the swimming body from the skeleton's bind pose instead of bending whatever the walk or idle animation is
 * doing, so nothing of the land animation (hip bob, shoulder swing, arm swing) shows through and every limb keeps the
 * same twist from frame to frame. The result is blended over the animated pose by the swim weight.
 *
 * PZ bone matrices are row-vector: model = local * parent, rows are the bone's axes, translation in m03/m13/m23.
 * Model space is Y up, facing -Z, left along +X, with the floor (the water surface in open water) at y = 0.
 */
final class SwimRig {
    private static final int L_PIVOT = 1, R_PIVOT = -1;

    final int count;
    final int[] parent;
    private final Quaternionf[] bindRot;
    private final Vector3f[] bindPos;
    private final boolean[] body;
    private final int[] limbOf;
    private final int[] childOf;
    private final int[] pivotOf;
    private final int pelvis, spine1, neck, head, leftHand, rightHand, prop1, prop2;
    private final Quaternionf pelvisRot = new Quaternionf();
    private final Vector3f pelvisPos = new Vector3f();

    final Quaternionf[] rot;
    final Vector3f[] pos;
    private final Quaternionf bodyQ = new Quaternionf(), yawQ = new Quaternionf(), qa = new Quaternionf(), qb = new Quaternionf();
    private final Quaternionf animRot = new Quaternionf(), handRot = new Quaternionf();
    private final Vector3f va = new Vector3f(), vb = new Vector3f(), vc = new Vector3f(), animPos = new Vector3f(), handPos = new Vector3f();
    private final Quaternionf[] propRot = {new Quaternionf(), new Quaternionf()};
    private final Vector3f[] propPos = {new Vector3f(), new Vector3f()};
    private final Matrix3f m3 = new Matrix3f();

    /**
     * The game's own bindPose list isn't parent-relative (a forearm comes out ten times too long), so the rest pose
     * comes from the skin offsets. Bones the body mesh has no vertices on (the toes) have no offset and keep their place
     * on the parent from the animated pose.
     */
    SwimRig(List<Matrix4f> offsets, Matrix4f[] animated, int[] parent, Map<String, Integer> names) {
        count = parent.length;
        this.parent = parent;
        bindRot = new Quaternionf[count];
        bindPos = new Vector3f[count];
        rot = new Quaternionf[count];
        pos = new Vector3f[count];
        for (int i = 0; i < count; i++) {
            bindRot[i] = new Quaternionf();
            bindPos[i] = new Vector3f();
            rot[i] = new Quaternionf();
            pos[i] = new Vector3f();
        }
        boolean[] done = new boolean[count];
        for (int i = 0; i < count; i++) rest(i, offsets, animated, done);
        pelvis = bone(names, "Pelvis");
        spine1 = bone(names, "Spine1");
        neck = bone(names, "Neck");
        head = bone(names, "Head");
        leftHand = bone(names, "L_Hand");
        rightHand = bone(names, "R_Hand");
        prop1 = bone(names, "Prop1");
        prop2 = bone(names, "Prop2");
        body = new boolean[count];
        if (pelvis >= 0) {
            for (int i = 0; i < count; i++) {
                for (int p = i, steps = 0; p >= 0 && steps < count; p = parent[p], steps++) {
                    if (p == pelvis) {
                        body[i] = true;
                        break;
                    }
                }
            }
            pelvisRot.set(rot[pelvis]);
            pelvisPos.set(pos[pelvis]);
        }
        limbOf = new int[count];
        childOf = new int[count];
        pivotOf = new int[count];
        java.util.Arrays.fill(limbOf, -1);
        String[][] limbs = {
            {"Neck", "Head"}, {"L_UpperArm", "L_Forearm"}, {"R_UpperArm", "R_Forearm"}, {"L_Forearm", "L_Hand"},
            {"R_Forearm", "R_Hand"}, {"L_Thigh", "L_Calf"}, {"R_Thigh", "R_Calf"}, {"L_Calf", "L_Foot"},
            {"R_Calf", "R_Foot"}, {"L_Foot", "L_Toe0"}, {"R_Foot", "R_Toe0"}};
        for (int l = 0; l < limbs.length; l++) {
            int b = bone(names, limbs[l][0]), c = bone(names, limbs[l][1]);
            if (b < 0 || c < 0 || !body[b]) continue;
            limbOf[b] = l;
            childOf[b] = c;
            // Upper arms and thighs swing out to the side first: from there no stroke ever points them straight
            // back the way they came, so their twist can't flip.
            if (l == WaterAnimation.L_ARM || l == WaterAnimation.L_THIGH) pivotOf[b] = L_PIVOT;
            if (l == WaterAnimation.R_ARM || l == WaterAnimation.R_THIGH) pivotOf[b] = R_PIVOT;
        }
    }

    // Rest pose in model space (rot/pos, until the first solve) and relative to the parent (bindRot/bindPos).
    private void rest(int bone, List<Matrix4f> offsets, Matrix4f[] animated, boolean[] done) {
        if (done[bone]) return;
        done[bone] = true;
        int p = parent[bone];
        if (p >= 0) rest(p, offsets, animated, done);
        Matrix4f offset = offsets.get(bone);
        boolean skinned = hasOffset(offset);
        if (skinned) {
            Matrix4f model = new Matrix4f(offset);
            model.invert();
            read(model, rot[bone], pos[bone], m3);
        } else {
            read(animated[bone], rot[bone], pos[bone], m3);
        }
        bindRot[bone].set(rot[bone]);
        bindPos[bone].set(pos[bone]);
        if (p < 0) return;
        if (skinned) {
            qa.set(rot[p]).conjugate();
            qa.transform(bindPos[bone].sub(pos[p]));
        } else {
            read(animated[p], qa, va, m3);
            qa.conjugate();
            qa.transform(bindPos[bone].sub(va));
        }
        qa.mul(bindRot[bone], bindRot[bone]);
        if (!skinned) {
            rot[p].transform(pos[bone].set(bindPos[bone])).add(pos[p]);
            rot[bone].set(rot[p]).mul(bindRot[bone]);
        }
    }

    private static boolean hasOffset(Matrix4f m) {
        return m != null && (m.m03 != 0f || m.m13 != 0f || m.m23 != 0f || m.m00 != 1f || m.m11 != 1f || m.m22 != 1f);
    }

    private static int bone(Map<String, Integer> names, String name) {
        Integer index = names.get("Bip01_" + name);
        return index == null ? -1 : index;
    }

    boolean usable() {
        return pelvis >= 0 && spine1 >= 0 && neck >= 0 && head >= 0 && limbOf.length > 0
            && countLimbs() == WaterAnimation.LIMBS;
    }

    private int countLimbs() {
        int n = 0;
        for (int l : limbOf) if (l >= 0) n++;
        return n;
    }

    static void read(Matrix4f m, Quaternionf q, Vector3f t, Matrix3f tmp) {
        // joml column-major: the first three values are column 0, the bone's X axis (row 0 of the PZ matrix).
        tmp.set(m.m00, m.m10, m.m20, m.m01, m.m11, m.m21, m.m02, m.m12, m.m22);
        q.setFromUnnormalized(tmp);
        t.set(m.m03, m.m13, m.m23);
    }

    static void write(Quaternionf q, Vector3f t, Matrix4f m, Matrix3f tmp) {
        q.normalize().get(tmp);
        m.m00 = tmp.m00; m.m10 = tmp.m01; m.m20 = tmp.m02;
        m.m01 = tmp.m10; m.m11 = tmp.m11; m.m21 = tmp.m12;
        m.m02 = tmp.m20; m.m12 = tmp.m21; m.m22 = tmp.m22;
        m.m03 = t.x; m.m13 = t.y; m.m23 = t.z;
    }

    /** Forward kinematics for the pelvis subtree with the pose's body attitude and limb directions. */
    void solve(WaterAnimation.Pose pose, float yaw) {
        yawQ.rotationY(yaw);
        bodyQ.rotationY(yaw).rotateX(-pose.pitch).rotateY(-0.5f * pose.roll);
        for (int i = 0; i < count; i++) {
            if (!body[i]) continue;
            if (i == pelvis) {
                rot[i].set(bodyQ).mul(pelvisRot);
                pos[i].set(pelvisPos).add(0f, pose.lift, 0f);
                continue;
            }
            int p = parent[i];
            rot[p].transform(pos[i].set(bindPos[i])).add(pos[p]);
            rot[i].set(rot[p]).mul(bindRot[i]);
            if (i == spine1) {
                // Chest arches up (breathing in breaststroke) and takes the other half of the crawl roll.
                qa.fromAxisAngleRad(bodyQ.transform(va.set(1f, 0f, 0f)), pose.arch);
                qb.fromAxisAngleRad(bodyQ.transform(vb.set(0f, 1f, 0f)), -0.5f * pose.roll);
                rot[i].premul(qa).premul(qb);
            }
            int limb = limbOf[i];
            if (limb < 0) continue;
            aim(i, limb, pose);
            if (i == neck && Math.abs(pose.turn) > 1e-4f) {
                rot[i].transform(va.set(bindPos[head])).normalize();
                rot[i].premul(qa.fromAxisAngleRad(va, -pose.turn));
            }
        }
    }

    private void aim(int bone, int limb, WaterAnimation.Pose pose) {
        float x = pose.limb[limb * 3], y = pose.limb[limb * 3 + 1], z = pose.limb[limb * 3 + 2];
        if (x * x + y * y + z * z < 1e-8f) return;
        boolean right = limb == WaterAnimation.R_ARM || limb == WaterAnimation.R_FORE || limb == WaterAnimation.R_THIGH
            || limb == WaterAnimation.R_CALF || limb == WaterAnimation.R_FOOT;
        // Pose directions: x back, y up, z out to the limb's own side, in the heading frame.
        Vector3f target = yawQ.transform(vb.set(right ? -z : z, y, x)).normalize();
        Vector3f from = rot[bone].transform(va.set(bindPos[childOf[bone]]));
        if (from.lengthSquared() < 1e-10f) return;
        from.normalize();
        int pivot = pivotOf[bone];
        if (pivot != 0) {
            Vector3f out = bodyQ.transform(vc.set(pivot, 0f, 0f));
            qa.rotationTo(from, out);
            qb.rotationTo(out, target);
            rot[bone].premul(qa).premul(qb);
        } else {
            rot[bone].premul(qa.rotationTo(from, target));
        }
    }

    /** Blends the solved body over the animated model transforms; held props stay in the hands. */
    void apply(Matrix4f[] model, float weight) {
        // Props hang off the root, not the hands: carry each one's offset from its hand over to the new hand.
        int[] props = {prop1, prop2}, hands = {rightHand, leftHand};
        for (int k = 0; k < 2; k++) {
            int prop = props[k], hand = hands[k];
            if (prop < 0 || hand < 0) continue;
            read(model[hand], handRot, handPos, m3);
            read(model[prop], animRot, animPos, m3);
            handRot.conjugate();
            Vector3f offset = handRot.transform(animPos.sub(handPos));
            Quaternionf relative = handRot.mul(animRot, qa);
            propRot[k].set(rot[hand]).mul(relative);
            propPos[k].set(rot[hand].transform(vc.set(offset))).add(pos[hand]);
        }
        for (int i = 0; i < count; i++) {
            if (!body[i]) continue;
            blend(model[i], rot[i], pos[i], weight);
        }
        for (int k = 0; k < 2; k++) {
            if (props[k] >= 0 && hands[k] >= 0) blend(model[props[k]], propRot[k], propPos[k], weight);
        }
    }

    private void blend(Matrix4f matrix, Quaternionf q, Vector3f t, float weight) {
        if (weight >= 0.999f) {
            write(animRot.set(q), animPos.set(t), matrix, m3);
            return;
        }
        read(matrix, animRot, animPos, m3);
        animRot.slerp(q, weight);
        animPos.lerp(t, weight);
        write(animRot, animPos, matrix, m3);
    }
}
