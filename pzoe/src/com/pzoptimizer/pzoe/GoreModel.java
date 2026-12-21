package com.pzoptimizer.pzoe;

import com.pzoptimizer.ShaderPatchHost;
import com.pzoptimizer.pzoe.gore.GoreAtlas;
import com.pzoptimizer.pzoe.gore.GoreCore;
import com.pzoptimizer.pzoe.gore.GoreImpact;
import com.pzoptimizer.pzoe.gore.GoreState;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import org.lwjgl.opengl.GL20;
import zombie.core.rendering.ShaderParameter;
import zombie.core.skinnedmodel.advancedanimation.AnimatedModel;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelMesh;
import zombie.core.skinnedmodel.model.SkinningData;
import zombie.core.skinnedmodel.shader.Shader;

/**
 * PZOE Gore on bodies: wounds where the hits landed, missing limbs and heads, bodies cut in two and rot, drawn inside
 * the game's own character shaders (patched by PZOE_Gore.lua). Nothing is re-textured and nothing extra is drawn.
 *
 * Every rig can use bone-weighted wounds and cuts. Nearby stock bodies also reshape selected vertices around
 * validated mesh-space joints to form head injuries and stumps in the existing draw.
 *
 *   uniform vec4 PZOWound[8];   bone index + 1 in this model (0 = not on this piece; negative = has a contact point),
 *                               seed 0..1 + facing sector + 8 on clothing, kind + 0.4 x how new (stain still spreading), size
 *   uniform vec4 PZOGoreInfo;   wound count, decay 0..1 + 10 x dry step (0 fresh .. 4 crusted), head shape, flags
 *   uniform vec4 PZOGoreCut;    bones that are gone: bits 0-19, 20-39, 40-59 of this model's bone indices
 */
public final class GoreModel {
    static final String MARK = "PZO_GORE_MODELS", MARK_VEH = "PZO_GORE_VEHICLES", DATA = "PZOGoreData", VEH = "PZOGoreVeh";
    static volatile boolean wanted;
    static volatile int quality = 2;
    private static long lastCheckNs;
    private static final int HEAD_PIVOT = 40, STUMPS = 44, MAX_STUMPS = 5;
    private static final int BODY_FX = STUMPS + MAX_STUMPS * 8, FLOW = BODY_FX + 4, POINTS = FLOW + 4;
    private static final int SQUASH = POINTS + GoreState.MAX_WOUNDS * 4, FLINCH = SQUASH + 4;
    private static final float[] ZERO = new float[FLINCH + 8];
    // A fresh stain spreads over this many seconds, in 4 steps
    private static final float SPREAD_SECONDS = 4f;
    private static double worldHours;

    // Cut bits to the bone the cut starts at (it and everything under it go)
    private static final int[] LIMB_BIT = {GoreState.HEAD, GoreState.ARM_L_UP, GoreState.ARM_L_LOW, GoreState.ARM_R_UP,
        GoreState.ARM_R_LOW, GoreState.LEG_L_UP, GoreState.LEG_L_LOW, GoreState.LEG_R_UP, GoreState.LEG_R_LOW};
    private static final float[] STUMP_RADIUS = {0.036f, 0.044f, 0.032f, 0.044f, 0.032f, 0.053f, 0.038f, 0.053f, 0.038f};
    private static final String[] LIMB_BONE = {"Bip01_Head", "Bip01_L_UpperArm", "Bip01_L_Forearm", "Bip01_R_UpperArm",
        "Bip01_R_Forearm", "Bip01_L_Thigh", "Bip01_L_Calf", "Bip01_R_Thigh", "Bip01_R_Calf"};

    private GoreModel() {}

    static void configure(int q) {
        quality = Math.max(1, Math.min(3, q));
    }

    /** Main thread, once a frame (ModelSnow.frame). */
    static void frame(long now) {
        if (now - lastCheckNs < 1_000_000_000L) return;
        lastCheckNs = now;
        wanted = ShaderPatchHost.liveTextContains("#define " + MARK + " 1")
            || ShaderPatchHost.liveTextContains("#define " + MARK_VEH + " 1");
        if (wanted) worldHours = GoreMap.hours();
    }

    private static String key(String name) {
        return name == null ? "" : name.toLowerCase(java.util.Locale.ROOT).replace("_", "").replace(" ", "");
    }

    private static final class Bones {
        final Map<String, Integer> index = new HashMap<>();
        final long[] below;
        private float[][] pivots;

        Bones(SkinningData sd) {
            int n = sd.numBones();
            if (sd.boneIndices != null) {
                for (Map.Entry<String, Integer> e : sd.boneIndices.entrySet()) index.put(key(e.getKey()), e.getValue());
            }
            // below[j] = bit mask of j and every bone under it, first 60 bones (the shader's palette)
            below = new long[n];
            for (int i = 0; i < n && i < 60; i++) {
                for (int j = i, guard = 0; j >= 0 && j < n && guard < 128; guard++) {
                    if (j < 64) below[j] |= 1L << i;
                    int p = sd.getParentBoneIdx(j);
                    if (p == j) break;
                    j = p;
                }
            }
        }

        int bone(String name) {
            Integer i = index.get(key(name));
            return i == null || i < 0 || i >= 60 ? -1 : i;
        }

        float[] pivot(SkinningData sd, int bone) {
            if (bone < 0 || bone >= below.length || bone >= sd.boneOffset.size()) return null;
            if (pivots == null) pivots = new float[below.length][];
            float[] result = pivots[bone];
            if (result == null) {
                var offset = sd.boneOffset.get(bone);
                var inverse = offset == null ? null : org.lwjgl.util.vector.Matrix4f.invert(offset, null);
                // The X model importer stores bone offsets in row-vector order.
                result = inverse == null ? new float[0] : new float[] {inverse.m03, inverse.m13, inverse.m23};
                pivots[bone] = result;
            }
            return result.length == 3 && Float.isFinite(result[0]) && Float.isFinite(result[1]) && Float.isFinite(result[2])
                ? result : null;
        }

        long under(String name) {
            int i = bone(name);
            return i < 0 || i >= below.length ? 0L : below[i];
        }
    }

    private static final Map<SkinningData, Bones> bones = new IdentityHashMap<>();
    private static boolean logged;

    private static Bones bonesOf(SkinningData sd) {
        Bones b = bones.get(sd);
        if (b == null) {
            b = new Bones(sd);
            bones.put(sd, b);
            if (!logged && b.bone("Bip01_Head") >= 0) {
                logged = true;
                com.pzoptimizer.PZOLogger.info("[PZOE gore] body skeleton: " + sd.numBones() + " bones, head " + b.bone("Bip01_Head")
                    + ", left forearm " + b.bone("Bip01_L_Forearm") + ", spine " + b.bone("Bip01_Spine1"));
            }
        }
        return b;
    }

    // Built uniform blocks, per record and skeleton; replaced (never changed) when the record changes
    private static final class Built {
        int version = Integer.MIN_VALUE, quality, flowStage, squash, effects, spread, dry, flinch, burn;
        final Map<SkinningData, float[][]> data = new IdentityHashMap<>();
    }

    private static final Map<GoreState, Built> built = new java.util.WeakHashMap<>();
    private static final Map<ModelMesh, Boolean> stockBodies = new IdentityHashMap<>();

    static boolean stockBody(ModelMesh mesh) {
        if (mesh == null) return false;
        return stockBodies.computeIfAbsent(mesh, m -> {
            String name = m.getPath().getPath().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            return name.equals("skinned/malebody") || name.equals("skinned/femalebody")
                || name.endsWith("/models_x/skinned/malebody.x") || name.endsWith("/models_x/skinned/femalebody.x");
        });
    }

    private static boolean nearBody(Object owner) {
        if (!(owner instanceof zombie.characters.IsoGameCharacter c)) return true;
        for (zombie.characters.IsoPlayer p : zombie.characters.IsoPlayer.players) {
            if (p == null) continue;
            float dx = p.getX() - c.getX(), dy = p.getY() - c.getY();
            if (dx * dx + dy * dy < 18f * 18f) return true;
        }
        return false;
    }

    private static int spreadStep(GoreState g, int i, float now) {
        float age = now - g.openedAt[i];
        return age >= SPREAD_SECONDS || age < 0f ? 4 : (int) (age / SPREAD_SECONDS * 4f);
    }

    private static int spreadKey(GoreState g, float now) {
        int key = 0;
        for (int i = 0; i < g.count; i++) key = key * 5 + spreadStep(g, i, now);
        return key;
    }

    private static int dryStep(GoreState g, boolean corpse) {
        if (g.woundHours < 0f) return corpse ? 3 : 0;
        double h = worldHours - g.woundHours;
        return h < 0.5 ? 0 : h < 2 ? 1 : h < 6 ? 2 : h < 24 ? 3 : 4;
    }

    private static float[] build(GoreState g, Bones b, SkinningData sd, int variant, int flowStage, boolean cloth, int dry, int burn) {
        float[] d = new float[ZERO.length];
        float now = GoreCore.clock();
        boolean compatible = variant != 0, geometry = variant == 2;
        int max = quality <= 1 ? 4 : GoreState.MAX_WOUNDS, w = 0, used = 0;
        for (int pass = 0; pass < Math.min(g.count, max); pass++) {
            int i = pass;
            if (g.count > max) {
                float priority = -1f;
                for (int j = 0; j < g.count; j++) {
                    if ((used & (1 << j)) != 0) continue;
                    float score = g.size[j] + (g.part[j] == 8 ? 0.45f : 0f) + (g.kind[j] == GoreState.BANDAGE ? 2f : 0f);
                    if (score <= priority) continue;
                    i = j;
                    priority = score;
                }
                used |= 1 << i;
            }
            int p = g.part[i];
            String name = GoreImpact.boneName(p);
            if (name == null) continue;
            int bone = b.bone(name);
            int o = w * 4;
            // A piece that doesn't carry that bone (shoes for an arm wound) keeps the slot empty
            long point = g.point(i);
            d[o] = bone < 0 ? 0f : point == 0L ? bone + 1 : -bone - 1;
            if (bone >= 0 && point != 0L) {
                int at = POINTS + w * 4;
                d[at] = GoreImpact.x(point);
                d[at + 1] = GoreImpact.y(point);
                d[at + 2] = GoreImpact.z(point);
                int k = g.kind[i];
                boolean shot = k == GoreState.BULLET || k == GoreState.EXIT || k == GoreState.BUCKSHOT;
                d[at + 3] = shot ? Math.min(0.094f, (k == GoreState.BUCKSHOT ? 0.036f : 0.014f) + g.size[i] * 0.028f)
                    : Math.min(0.11f, 0.02f + g.size[i] * 0.036f);
                d[BODY_FX + 3] = 1f;
            }
            float turn = g.around[i] * 4f;
            float seed = (float) ((g.around[i] * 0.618 + g.along[i] * 0.377 + p * 0.131) % 1.0);
            d[o + 1] = seed + (g.directed[i] ? Math.min(3, Math.max(0, Math.round(turn))) + 1f : 0f)
                + (cloth && p != 8 && p != 9 ? 8f : 0f);
            d[o + 2] = g.kind[i] + 0.1f * (4 - spreadStep(g, i, now));
            d[o + 3] = g.size[i];
            w++;
        }
        long bits = 0;
        int head = b.bone("Bip01_Head");
        float[] pivot = GoreCore.dismemberLook && geometry && (g.cut != 0 || g.crush || g.headStyle != 0) ? b.pivot(sd, head) : null;
        // The two stock meshes have the same unit scale and a head joint at y=0.825.
        boolean shapes = pivot != null && pivot[1] > 0.78f && pivot[1] < 0.88f
            && Math.abs(pivot[0]) < 0.06f && Math.abs(pivot[2]) < 0.12f;
        boolean removedHead = g.crush || (g.headStyle == GoreState.HEAD_CRUSHED && !shapes);
        int cut = GoreCore.dismemberLook ? g.cut | (removedHead ? GoreState.HEAD : 0) : 0;
        int slice = GoreCore.dismemberLook ? g.slice : 0;
        for (int k = 0; k < LIMB_BIT.length; k++) {
            if ((cut & LIMB_BIT[k]) != 0) bits |= b.under(LIMB_BONE[k]);
        }
        if (slice >= 1 && slice <= 3 && compatible) d[BODY_FX] = slice + (geometry ? 4f : 0f);
        else if (slice != 0) bits |= b.under("Bip01_Spine1");
        if (compatible && GoreFx.decayOn) d[BODY_FX + 1] = switch (GoreState.decayStage(g.decay)) {
            case 1 -> 0.06f;
            case 2 -> 0.17f;
            case 3 -> 0.12f;
            case 4 -> 0.035f;
            default -> 0f;
        };
        if (flowStage > 0) flow(d, g, b, sd, flowStage);
        int fl = flinchStep(g);
        if (fl > 0) {
            float k = fl / 6f;
            d[FLINCH] = g.flinchX;
            d[FLINCH + 1] = g.flinchY;
            d[FLINCH + 2] = g.flinchZ;
            d[FLINCH + 3] = 0.075f;
            d[FLINCH + 4] = g.flinchDX * k;
            d[FLINCH + 5] = g.flinchDY * k;
            d[FLINCH + 6] = g.flinchDZ * k;
            d[FLINCH + 7] = 1f;
        }
        d[32] = w;
        d[33] = (GoreFx.decayOn ? g.decay : 0f) + 10f * dry;
        // Flags: 1 = some bones are gone, plus 2 x (char step 0-4, + 5 while it burns)
        d[35] = (bits != 0 ? 1f : 0f) + 2f * burn;
        d[36] = (float) (bits & 0xFFFFF);
        d[37] = (float) ((bits >>> 20) & 0xFFFFF);
        d[38] = (float) ((bits >>> 40) & 0xFFFFF);
        if (shapes) {
            boolean jaw = g.lost(GoreState.JAW);
            if ((cut & GoreState.HEAD) == 0 && (g.headStyle != 0 || jaw)) {
                System.arraycopy(pivot, 0, d, HEAD_PIVOT, 3);
                d[HEAD_PIVOT + 3] = head + 1;
                // Head shape, and +32 when the jaw hangs
                d[34] = g.headStyle * 4 + g.headSide + (jaw ? 32 : 0);
            }
            d[39] = stumps(d, b, sd, cut, bits);
        }
        return d;
    }

    private static void flow(float[] data, GoreState state, Bones b, SkinningData sd, int stage) {
        long point = state.flowPoint;
        if (point != 0L) {
            data[FLOW] = GoreImpact.x(point);
            data[FLOW + 1] = GoreImpact.y(point);
            data[FLOW + 2] = GoreImpact.z(point);
        } else {
            String name = GoreImpact.boneName(state.flowPart);
            float[] pivot = name == null ? null : b.pivot(sd, b.bone(name));
            if (pivot == null || pivot[1] < 0.025f || pivot[1] > 1.45f) return;
            data[FLOW] = pivot[0];
            data[FLOW + 1] = pivot[1] + 0.042f;
            data[FLOW + 2] = pivot[2];
        }
        data[FLOW + 3] = state.flowSide;
        data[BODY_FX + 2] = state.flowPower * stage / 20f;
    }

    private static boolean calibrated(SkinningData sd, Bones b) {
        float[] head = b.pivot(sd, b.bone("Bip01_Head"));
        return head != null && head[1] > 0.78f && head[1] < 0.88f
            && Math.abs(head[0]) < 0.06f && Math.abs(head[2]) < 0.12f;
    }

    private static int variant(ModelInstance mi, SkinningData sd, Bones b, GoreState g, Object owner) {
        if (g.cut == 0 && g.headStyle == 0 && !g.crush && g.slice == 0 && g.decay <= 0f) return 0;
        if (stockBody(mi.model.mesh) && calibrated(sd, b)) {
            return nearBody(owner) ? 2 : 1;
        }
        if (g.slice == 0 && g.decay <= 0f) return 0;
        for (ModelInstance parent = mi.parent; parent != null; parent = parent.parent) {
            if (parent.model != null && stockBody(parent.model.mesh) && parent.model.tag instanceof SkinningData root
                && calibrated(root, bonesOf(root))) return 1;
        }
        return 0;
    }

    static String detachedBone(int part) {
        int index = Integer.numberOfTrailingZeros(part);
        return index < LIMB_BONE.length ? LIMB_BONE[index] : null;
    }

    private static long detachedBones(Bones b, int root, int omit) {
        long keep = 0L;
        for (int i = 0; i < LIMB_BIT.length; i++) {
            if (root == LIMB_BIT[i]) keep = b.under(LIMB_BONE[i]);
        }
        if (omit != 0) {
            for (int i = 0; i < LIMB_BIT.length; i++) {
                if (omit == LIMB_BIT[i]) keep &= ~b.under(LIMB_BONE[i]);
            }
        }
        return keep;
    }

    private static final float[] HIDE_DETACHED = detached(0L);

    private static float[] detached(long keep) {
        float[] data = new float[ZERO.length];
        data[BODY_FX] = -1f;
        data[35] = 1f;
        data[36] = keep & 0xFFFFFL;
        data[37] = (keep >>> 20) & 0xFFFFFL;
        data[38] = (keep >>> 40) & 0xFFFFFL;
        return data;
    }

    private static int stumps(float[] d, Bones b, SkinningData sd, int cut, long bits) {
        int used = 0;
        for (int i = 0; i < LIMB_BIT.length && used < MAX_STUMPS; i++) {
            if ((cut & LIMB_BIT[i]) == 0) continue;
            int bone = b.bone(LIMB_BONE[i]);
            if (bone < 0) continue;
            int parent = sd.getParentBoneIdx(bone);
            if (parent < 0 || (parent < 60 && (bits & (1L << parent)) != 0)) continue;
            float[] at = b.pivot(sd, bone), from = b.pivot(sd, parent);
            if (at == null || from == null) continue;
            float x = at[0] - from[0], y = at[1] - from[1], z = at[2] - from[2];
            float len = (float) Math.sqrt(x * x + y * y + z * z);
            if (len < 0.012f || len > 0.29f) continue;
            int o = STUMPS + used++ * 8;
            System.arraycopy(at, 0, d, o, 3);
            d[o + 3] = bone + 1;
            d[o + 4] = x / len;
            d[o + 5] = y / len;
            d[o + 6] = z / len;
            d[o + 7] = STUMP_RADIUS[i];
        }
        return used;
    }

    // Set while ModelSnow.initSlot goes through one character's parts
    private static GoreState slotState;
    private static Built slotBuilt;

    static void slotDone() {
        slotState = null;
        slotBuilt = null;
    }

    /** Main thread, from ModelSnow.initModel: the model's gore block, from its owner or the corpse being drawn. */
    static void initModel(AnimatedModel.AnimatedModelInstanceRenderData data, ModelInstance mi, Object owner) {
        if (!wanted || data == null || mi == null) return;
        float[] d = ZERO;
        if (owner instanceof zombie.vehicles.BaseVehicle v) {
            float[] gl = GoreFx.glassOf(v);
            data.properties.SetVector4(VEH, gl == null ? 0f : gl[0], gl == null ? 0f : gl[1], GoreFx.palette, gl == null ? 0f : 1f);
            return;
        }
        try {
            GoreState corpse = data instanceof ModelInstanceRenderData ? null : GoreAtlas.current();
            GoreState g = corpse == null ? GoreState.of(owner) : corpse;
            if (g != null && g.detachedRoot != 0 && mi.model != null) {
                if (mi.model.isStatic) {
                    SkinningData sd = mi.parent != null && mi.parent.model != null && mi.parent.model.tag instanceof SkinningData root ? root : null;
                    long keep = sd == null ? 0L : detachedBones(bonesOf(sd), g.detachedRoot, g.detachedOmit);
                    d = mi.parentBoneName != null && mi.parentBone >= 0 && mi.parentBone < 60
                        && (keep & (1L << mi.parentBone)) != 0 ? ZERO : HIDE_DETACHED;
                } else if (mi.model.tag instanceof SkinningData sd) {
                    Built bt = built.computeIfAbsent(g, unused -> new Built());
                    float[][] cache = bt.data.computeIfAbsent(sd, unused -> new float[3][]);
                    if (cache[0] == null) cache[0] = detached(detachedBones(bonesOf(sd), g.detachedRoot, g.detachedOmit));
                    d = cache[0];
                } else d = HIDE_DETACHED;
            } else if (g != null && mi.model != null && mi.model.tag instanceof SkinningData sd) {
                Built bt = corpse == null && g == slotState ? slotBuilt : refresh(g, corpse);
                if (corpse == null && ModelSnow.inSlot()) {
                    slotState = g;
                    slotBuilt = bt;
                }
                Bones b = bonesOf(sd);
                int variant = variant(mi, sd, b, g, corpse == null ? owner : null);
                float[][] cache = bt.data.get(sd);
                if (cache == null) {
                    cache = new float[6][];
                    bt.data.put(sd, cache);
                }
                // Clothing and hair hang under the body instance; wounds tear clothing open
                boolean cloth = mi.parent != null && !stockBody(mi.model.mesh);
                int slot = variant + (cloth ? 3 : 0);
                d = cache[slot];
                if (d == null) {
                    cache[slot] = d = build(g, b, sd, variant, bt.flowStage, cloth, bt.dry, bt.burn);
                    if (bt.squash != 0) addSquash(d, sd, b, g.squashPart, bt.squash);
                }
                g.lastSeen = com.pzoptimizer.pzoe.gore.GoreCore.clock();
            }
        } catch (Throwable ignored) {
            d = ZERO;
        }
        data.properties.SetFloatArray(DATA, d);
    }

    // The record's blocks, dropped if anything they were built from has changed
    private static Built refresh(GoreState g, GoreState corpse) {
        Built bt = built.get(g);
        if (bt == null) built.put(g, bt = new Built());
        int stage = !GoreCore.runoffLook ? 0 : corpse == null ? g.flowStage(worldHours) : g.corpseFlowStage;
        int effects = (GoreCore.dismemberLook ? 1 : 0) | (GoreFx.decayOn ? 2 : 0);
        int squash = corpse == null && g.squashPart >= 0 ? squashStep(g) : 0;
        float now = GoreCore.clock();
        int spread = spreadKey(g, now), dry = dryStep(g, corpse != null), flinch = corpse == null ? flinchStep(g) : 0;
        int burn = !GoreCore.charLook ? 0 : Math.min(4, Math.round(g.charred * 4f)) + (corpse == null && now - g.burningAt < 0.6f ? 5 : 0);
        if (bt.version != g.version || bt.quality != quality || bt.flowStage != stage || bt.squash != squash || bt.effects != effects
            || bt.spread != spread || bt.dry != dry || bt.flinch != flinch || bt.burn != burn) {
            bt.burn = burn;
            bt.spread = spread;
            bt.dry = dry;
            bt.flinch = flinch;
            bt.version = g.version;
            bt.quality = quality;
            bt.flowStage = stage;
            bt.squash = squash;
            bt.effects = effects;
            bt.data.clear();
        }
        return bt;
    }

    private static int flinchStep(GoreState g) {
        if (!GoreCore.flinchLook) return 0;
        float t = GoreCore.clock() - g.flinchAt;
        return t < 0f || t >= 6f / 35f ? 0 : 6 - (int) (t * 35f);
    }

    private static int squashStep(GoreState g) {
        int step = 6 - Math.max(0, (int) ((com.pzoptimizer.pzoe.gore.GoreCore.clock() - g.squashAt) * 35f));
        if (step > 0 && GoreFx.squashOn) return step;
        g.squashPart = -1;
        return 0;
    }

    private static void addSquash(float[] data, SkinningData sd, Bones b, int part, int step) {
        String name = GoreImpact.boneName(part);
        float[] pivot = name == null ? null : b.pivot(sd, b.bone(name));
        if (pivot == null || pivot[1] < 0.025f || pivot[1] > 1.15f) return;
        System.arraycopy(pivot, 0, data, SQUASH, 3);
        data[SQUASH + 3] = 0.17f * step * step / 36f;
    }

    // Render thread
    private static final Map<Integer, int[]> locs = new HashMap<>();
    private static final Map<Integer, float[]> sent = new HashMap<>();
    // The current program's last upload, out of the map: every zombie has its own array, so this changes every draw
    private static int sentProg = -1;
    private static float[] sentForProg;
    private static long locsClearedNs;
    // Nearly every character in a row uses the same program
    private static int lastProg = -1;
    private static int[] lastProgLocs;
    private static int geometryProg = -1;
    private static final FloatBuffer buf = ByteBuffer.allocateDirect(MAX_STUMPS * 8 * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();

    /** Program bound (ModelSnow's character, preview and vehicle hooks). */
    static void upload(int prog, AnimatedModel.AnimatedModelInstanceRenderData d) {
        if (!wanted) return;
        long now = System.nanoTime();
        if (now - locsClearedNs > 500_000_000L) {
            locsClearedNs = now;
            locs.clear();
            sent.clear();
            sentProg = -1;
            sentForProg = null;
            lastProg = -1;
            lastProgLocs = null;
        }
        int[] l = prog == lastProg ? lastProgLocs : locs.get(prog);
        if (l == null) {
            l = new int[] {GL20.glGetUniformLocation(prog, "PZOWound"), GL20.glGetUniformLocation(prog, "PZOGoreInfo"),
                GL20.glGetUniformLocation(prog, "PZOGoreCut"), GL20.glGetUniformLocation(prog, VEH),
                GL20.glGetUniformLocation(prog, "PZOHeadPivot"), GL20.glGetUniformLocation(prog, "PZOStump"),
                GL20.glGetUniformLocation(prog, "PZOBodyFx"), GL20.glGetUniformLocation(prog, "PZOFlowOrigin"),
                GL20.glGetUniformLocation(prog, "PZOImpact"), GL20.glGetUniformLocation(prog, "PZOSquash"),
                GL20.glGetUniformLocation(prog, "PZOFlinch")};
            locs.put(prog, l);
        }
        lastProg = prog;
        lastProgLocs = l;
        if (l[3] >= 0) {
            ShaderParameter q = d == null ? null : d.properties.GetParameter(VEH);
            if (q != null && q.GetValue() instanceof org.lwjgl.util.vector.Vector4f g) GL20.glUniform4f(l[3], g.x, g.y, g.z, g.w);
            else GL20.glUniform4f(l[3], 0f, 0f, 0f, 0f);
        }
        if (l[1] < 0) return;
        float[] v = ZERO;
        ShaderParameter p = d == null ? null : d.properties.GetParameter(DATA);
        if (p != null && p.GetValue() instanceof float[] f && f.length == ZERO.length) v = f;
        float[] prior;
        if (prog == sentProg) {
            prior = sentForProg;
        } else {
            if (sentProg >= 0) {
                if (sentForProg != null) sent.put(sentProg, sentForProg);
                else sent.remove(sentProg);
            }
            sentProg = prog;
            prior = sentForProg = sent.get(prog);
        }
        if (prior == v) return;
        if (v[34] > 0f || ((int) v[35] & 1) != 0 || v[BODY_FX] != 0f) geometryProg = prog;
        if (l[0] >= 0) {
            buf.clear();
            buf.put(v, 0, 32).flip();
            GL20.glUniform4fv(l[0], buf);
        }
        GL20.glUniform4f(l[1], v[32], v[33], v[34], v[35]);
        if (l[2] >= 0) GL20.glUniform4f(l[2], v[36], v[37], v[38], v[39]);
        if (l[4] >= 0 && v[34] > 0f) GL20.glUniform4f(l[4], v[40], v[41], v[42], v[43]);
        if (l[5] >= 0 && v[39] > 0f) {
            buf.clear();
            buf.put(v, STUMPS, (int) v[39] * 8).flip();
            GL20.glUniform4fv(l[5], buf);
        }
        if (l[6] >= 0 && (prior == null || v[BODY_FX] != prior[BODY_FX] || v[BODY_FX + 1] != prior[BODY_FX + 1]
            || v[BODY_FX + 2] != prior[BODY_FX + 2] || v[BODY_FX + 3] != prior[BODY_FX + 3])) {
            GL20.glUniform4f(l[6], v[BODY_FX], v[BODY_FX + 1], v[BODY_FX + 2], v[BODY_FX + 3]);
        }
        if (l[7] >= 0 && v[BODY_FX + 2] > 0f) GL20.glUniform4f(l[7], v[FLOW], v[FLOW + 1], v[FLOW + 2], v[FLOW + 3]);
        if (l[9] >= 0 && (v[SQUASH + 3] > 0f || prior == null || prior[SQUASH + 3] > 0f)) {
            GL20.glUniform4f(l[9], v[SQUASH], v[SQUASH + 1], v[SQUASH + 2], v[SQUASH + 3]);
        }
        if (l[10] >= 0 && (v[FLINCH + 7] > 0f || prior == null || prior[FLINCH + 7] > 0f)) {
            buf.clear();
            buf.put(v, FLINCH, 8).flip();
            GL20.glUniform4fv(l[10], buf);
        }
        if (l[8] >= 0 && v[BODY_FX + 3] > 0f) {
            buf.clear();
            buf.put(v, POINTS, (int) v[32] * 4).flip();
            GL20.glUniform4fv(l[8], buf);
        }
        sentForProg = v;
    }

    /**
     * Instanced zombie batch, render thread: the same values upload sends, written into the zombie's own instance
     * slot. Every slot gets all of them, so nothing carries over from the zombie drawn before and endShader has
     * nothing to undo.
     */
    static void instance(AnimatedModel.AnimatedModelInstanceRenderData d, zombie.core.rendering.ShaderPropertyBlock props) {
        if (!wanted || d == null) return;
        float[] v = ZERO;
        ShaderParameter p = d.properties.GetParameter(DATA);
        if (p != null && p.GetValue() instanceof float[] f && f.length == ZERO.length) v = f;
        vec4s(props, "PZOWound", v, 0, 8);
        vec4s(props, "PZOGoreInfo", v, 32, 1);
        vec4s(props, "PZOGoreCut", v, 36, 1);
        vec4s(props, "PZOHeadPivot", v, HEAD_PIVOT, 1);
        vec4s(props, "PZOStump", v, STUMPS, MAX_STUMPS * 2);
        vec4s(props, "PZOBodyFx", v, BODY_FX, 1);
        vec4s(props, "PZOFlowOrigin", v, FLOW, 1);
        vec4s(props, "PZOImpact", v, POINTS, GoreState.MAX_WOUNDS);
        vec4s(props, "PZOSquash", v, SQUASH, 1);
        vec4s(props, "PZOFlinch", v, FLINCH, 2);
    }

    // count vec4s from v[at..]; a member the live shader doesn't have is skipped
    private static void vec4s(zombie.core.rendering.ShaderPropertyBlock props, String name, float[] v, int at, int count) {
        ShaderParameter p = props.GetParameter(name);
        if (p == null) return;
        Object o = p.GetValue();
        if (o instanceof org.lwjgl.util.vector.Vector4f one && count == 1) {
            one.set(v[at], v[at + 1], v[at + 2], v[at + 3]);
        } else if (o instanceof org.lwjgl.util.vector.Vector4f[] arr) {
            for (int i = 0; i < count && i < arr.length; i++) {
                int k = at + i * 4;
                if (arr[i] == null) arr[i] = new org.lwjgl.util.vector.Vector4f();
                arr[i].set(v[k], v[k + 1], v[k + 2], v[k + 3]);
            }
        }
    }

    /** Clear geometry effects before another draw can use this shared shader without the model hook. */
    public static void endShader(Shader shader) {
        if (geometryProg < 0 || shader.getID() != geometryProg) return;
        int prog = geometryProg;
        geometryProg = -1;
        forgetSent(prog);
        int[] l = prog == lastProg ? lastProgLocs : locs.get(prog);
        if (l == null) return;
        if (l[1] >= 0) GL20.glUniform4f(l[1], 0f, 0f, 0f, 0f);
        if (l[2] >= 0) GL20.glUniform4f(l[2], 0f, 0f, 0f, 0f);
        if (l[6] >= 0) GL20.glUniform4f(l[6], 0f, 0f, 0f, 0f);
    }

    private static void forgetSent(int prog) {
        sent.remove(prog);
        if (prog == sentProg) {
            sentProg = -1;
            sentForProg = null;
        }
    }

    static void forgetProgram(int program) {
        locs.remove(program);
        forgetSent(program);
        if (lastProg == program) {
            lastProg = -1;
            lastProgLocs = null;
        }
        if (geometryProg == program) geometryProg = -1;
    }

    static String stateText() {
        return "goreModels=" + (wanted ? 1 : 0) + ";goreSkeletons=" + bones.size() + ";goreBuilt=" + built.size();
    }
}
