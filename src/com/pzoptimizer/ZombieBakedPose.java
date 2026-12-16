package com.pzoptimizer;

import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import org.lwjgl.BufferUtils;
import org.lwjgl.util.vector.Matrix4f;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.Core;
import zombie.core.skinnedmodel.animation.AnimationClip;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.core.skinnedmodel.animation.ModelTransformSampler;
import zombie.core.skinnedmodel.advancedanimation.AnimatedModel.AnimatedModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.skinnedmodel.model.SkinningData;
import zombie.network.GameClient;
import zombie.network.GameServer;

public final class ZombieBakedPose {
    static final int HZ = 30;
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_FRAMES = 180;
    private static final float MATRIX_TOLERANCE = 0.02f;
    private static final Map<Key, Clip> clips = new HashMap<>();
    private static final Map<ModelSlotRenderData, Map<ModelInstanceRenderData, Pose>> snapshots = new WeakHashMap<>();
    private static final Map<AnimationPlayer, Approved> approved = new WeakHashMap<>();
    private static final Map<AnimatedModelInstanceRenderData, Pose> fastItems = new WeakHashMap<>();
    private static final ThreadLocal<FloatBuffer> fallback = ThreadLocal.withInitial(() -> BufferUtils.createFloatBuffer(60 * 16));
    private static Build build;
    private static int bytes;
    private static long nextSamples;
    private static volatile boolean failed;
    private static volatile long completed, rejected, bypassed, restored;

    private record Key(SkinningData source, SkinningData target, AnimationClip clip, int deferredBone,
                       boolean deferredRotation, boolean deferredMovement, float rotationScale) {}

    static final class Clip {
        final FloatBuffer matrices;
        final int frames, bones;
        final float duration;
        volatile boolean gpuReady;

        Clip(FloatBuffer matrices, int frames, int bones, float duration) {
            this.matrices = matrices;
            this.frames = frames;
            this.bones = bones;
            this.duration = duration;
        }
    }

    record Pose(Clip clip, int firstTexel, int secondTexel, float fraction) {}

    private static final class Approved {
        final Map<SkinningData, Clip> clips;
        final AnimationTrack track;
        final AnimationClip key;
        int phaseMask;
        boolean pending;
        float delta;

        Approved(Map<SkinningData, Clip> clips, AnimationTrack track) {
            this.clips = clips;
            this.track = track;
            key = track.getClip();
        }
    }

    private static final class Build {
        final Key key;
        final AnimationPlayer source;
        final ModelTransformSampler sampler;
        final FloatBuffer matrices;
        final Matrix4f model = new Matrix4f();
        final Matrix4f skin = new Matrix4f();
        final int frames, bones;
        final int[] boneMap;
        int frame;

        Build(Key key, AnimationPlayer player, AnimationTrack track, int frames, int bones) {
            this.key = key;
            this.frames = frames;
            this.bones = bones;
            matrices = BufferUtils.createFloatBuffer(frames * bones * 16);
            boneMap = new int[key.source.numBones()];
            for (int i = 0; i < boneMap.length; i++) {
                boneMap[i] = key.target.boneIndices.getOrDefault(key.source.getBoneAt(i).name, -1);
            }
            source = AnimationPlayer.alloc(player.getModel());
            try {
                source.setCounterRotationBone("Bip01");
                sampler = ModelTransformSampler.alloc(source, track);
            } catch (RuntimeException ex) {
                source.release();
                throw ex;
            }
        }

        void sample() {
            sampler.moveToTime(frame * key.clip.getDuration() / frames);
            int frameStart = frame * bones * 16;
            matrices.position(frameStart);
            skin.setIdentity();
            for (int i = 0; i < bones; i++) skin.store(matrices);
            for (int i = 0; i < boneMap.length; i++) {
                sampler.getBoneMatrix(i, model);
                int dst = boneMap[i];
                if (dst < 0 || key.target.boneOffset == null || key.target.boneOffset.get(dst) == null) continue;
                Matrix4f.mul(key.target.boneOffset.get(dst), model, skin);
                matrices.position(frameStart + dst * 16);
                skin.store(matrices);
            }
            frame++;
        }

        void release() {
            try {
                sampler.release();
            } finally {
                source.release();
            }
        }
    }

    private ZombieBakedPose() {}

    static boolean enabled() {
        return LaunchOptimization.bakedPosesEnabled();
    }

    static boolean needsValidationPose(IsoZombie zombie, IsoPlayer local) {
        if (!enabled() || failed || !ZombieFramePalettePatch.installed || zombie.legsSprite == null
                || !ZombieAnimationLod.isFar(zombie, local)) return false;
        var slot = zombie.legsSprite.modelSlot;
        if (slot == null || !paletteAvailable(slot.model)) return false;
        for (ModelInstance part : slot.sub) {
            if (!paletteAvailable(part)) return false;
        }
        return true;
    }

    private static boolean paletteAvailable(ModelInstance item) {
        return item != null && item.model != null
            && (item.model.isStatic || ZombieFramePalette.supports(item.model.effect));
    }

    static boolean bypass(AnimationPlayer player, IsoZombie zombie, float delta) {
        if (!enabled() || failed || !ZombieFramePalettePatch.paletteInitInstalled
                || !ZombieFramePalettePatch.paletteReadersInstalled || LaunchOptimization.CHAR_DRAW_PREP.enabled()) return false;
        Approved state = approved.get(player);
        if (state == null) return false;
        state.pending = false;
        IsoPlayer local = IsoPlayer.players[0];
        if (local == null || IsoPlayer.numPlayers != 1 || zombie.legsSprite == null
                || zombie.isOutlineHighlight(0) || zombie.isSceneCulled() || !zombie.getDoRender()
                || zombie.getTarget() != null || !ZombieAnimationLod.isFar(zombie, local)
                || !ZombieAnimationLod.ordinary(zombie) || Core.debug
                || GameClient.client || GameServer.server
                || ViewpointStanddownGovernor.ownViewNow() || !player.isReady()
                || Math.abs(player.getShoulderTwistAngle()) > 0.03f || Integer.bitCount(state.phaseMask) < 4) return false;
        var slot = zombie.legsSprite.modelSlot;
        if (!ZombieAnimationLod.supportsModel(slot) || ZombieAnimationLod.stableTrack(player) != state.track
                || state.track.getClip() != state.key || !covered(state, slot.model, player)) return false;
        for (ModelInstance part : slot.sub) {
            if (!covered(state, part, player)) return false;
        }
        state.pending = true;
        state.delta = delta;
        bypassed++;
        return true;
    }

    private static boolean covered(Approved state, ModelInstance item, AnimationPlayer player) {
        return item.model != null && item.animPlayer == player && item.model.effect != null
            && "basicEffect".equals(item.model.effect.getName()) && !item.model.effect.isInstanced()
            && (item.model.isStatic || (ZombieFramePalette.supports(item.model.effect) && ready(state.clips.get(item.model.tag))));
    }

    private static boolean ready(Clip clip) {
        return clip != null && clip.gpuReady;
    }

    static void newUpdate(AnimationPlayer player) {
        Approved state = approved.get(player);
        if (state != null) state.pending = false;
    }

    static void forget(Object player) {
        if (BoneBatch.gameThreadNow()) approved.remove(player);
    }

    static void refresh(AnimationPlayer player) {
        Approved state = approved.get(player);
        if (state != null && state.pending) {
            state.pending = false;
            BoneBatch.finishHeldPose(player, state.delta);
            restored++;
        }
    }

    public static boolean useBakedPalette(AnimatedModelInstanceRenderData item) {
        synchronized (fastItems) {
            fastItems.remove(item);
        }
        if (!BoneBatch.gameThreadNow() || item.modelInstance == null || !(item instanceof ModelInstanceRenderData)) return false;
        ModelInstance model = item.modelInstance;
        AnimationPlayer player = model.animPlayer;
        Approved state = approved.get(player);
        if (state == null || !state.pending || model.model.isStatic) return false;
        Clip clip = state.clips.get(model.model.tag);
        if (clip == null) {
            refresh(player);
            return false;
        }
        synchronized (fastItems) {
            fastItems.put(item, sample(clip, state.track.getCurrentAnimationTime()));
        }
        return true;
    }

    public static float renderedAngle(AnimatedModelInstanceRenderData item) {
        return item.modelInstance.animPlayer.getRenderedAngle();
    }

    static Pose fastPose(AnimatedModelInstanceRenderData item) {
        synchronized (fastItems) {
            return fastItems.get(item);
        }
    }

    public static FloatBuffer cpuPalette(AnimatedModelInstanceRenderData item) {
        Pose pose = fastPose(item);
        return pose == null ? item.matrixPalette : materialize(pose);
    }

    static FloatBuffer materialize(Pose pose) {
        FloatBuffer out = fallback.get();
        out.clear();
        FloatBuffer matrices = pose.clip.matrices;
        int start = pose.firstTexel * 4, next = pose.secondTexel * 4;
        for (int i = 0; i < pose.clip.bones * 16; i++) {
            float first = matrices.get(start + i);
            out.put(first + (matrices.get(next + i) - first) * pose.fraction);
        }
        return out.flip();
    }

    public static void capture(ModelSlotRenderData slot) {
        synchronized (snapshots) {
            snapshots.remove(slot);
        }
        if (failed || !ZombieFramePalettePatch.installed || !BoneBatch.gameThreadNow()) return;
        try {
            snapshot(slot);
        } catch (RuntimeException ex) {
            failed = true;
            if (build != null) {
                build.release();
                build = null;
            }
            PZOLogger.warn("[ZombieBakedPose] Stood down: " + ex);
        }
    }

    public static void release(ModelSlotRenderData slot) {
        synchronized (snapshots) {
            snapshots.remove(slot);
        }
    }

    static Pose pose(ModelSlotRenderData slot, ModelInstanceRenderData item) {
        synchronized (snapshots) {
            var poses = snapshots.get(slot);
            return poses != null ? poses.get(item) : null;
        }
    }

    private static void snapshot(ModelSlotRenderData slot) {
        if (!(slot.character instanceof IsoZombie zombie) || slot.inVehicle || slot.renderToTexture || slot.IsRenderingToCard()
                || slot.animPlayer == null || slot.modelSlot == null || slot.alpha != 1f || Core.debug
                || ViewpointStanddownGovernor.ownViewNow()) return;
        IsoPlayer local = IsoPlayer.players[0];
        if (local == null || IsoPlayer.numPlayers != 1 || zombie.isOutlineHighlight(0)
                || !ZombieAnimationLod.isFar(zombie, local) || !ZombieAnimationLod.ordinary(zombie)
                || !ZombieAnimationLod.supportsModel(slot.modelSlot)) return;
        AnimationPlayer player = slot.animPlayer;
        Approved state = approved.get(player);
        if (state != null && state.pending) return;
        if (player.parentPlayer != null || player.isRecording() || player.isRagdolling()
                || player.getMultiTrack().containsAnyRagdollTracks() || Math.abs(player.getShoulderTwistAngle()) > 0.03f) return;
        AnimationTrack track = ZombieAnimationLod.stableTrack(player);
        if (track == null) return;

        advanceBuild();
        var poses = new IdentityHashMap<ModelInstanceRenderData, Pose>();
        var targets = new IdentityHashMap<SkinningData, Clip>();
        for (ModelInstanceRenderData item : slot.modelData) {
            if (item.model.isStatic) continue;
            if (item.softwareMesh != null || !ZombieFramePalette.supports(item.model.effect)
                    || item.modelInstance.animPlayer != player || item.matrixPalette == null
                    || !(item.model.tag instanceof SkinningData target)) return;
            Key key = new Key(player.getSkinningData(), target, track.getClip(), track.getDeferredMovementBoneIdx(),
                track.getUseDeferredRotation(), track.getUseDeferredMovement(), track.getDeferredRotationScale());
            Clip clip = clips.get(key);
            if (clip == null) {
                startBuild(key, player, track);
                return;
            }
            Pose pose = sample(clip, track.getCurrentAnimationTime());
            if (!matches(pose, item.matrixPalette)) {
                rejected++;
                approved.remove(player);
                return;
            }
            poses.put(item, pose);
            targets.put(target, clip);
        }
        if (!poses.isEmpty()) {
            if (state == null || state.track != track || state.key != track.getClip() || !state.clips.equals(targets)) {
                state = new Approved(targets, track);
                approved.put(player, state);
            }
            float phase = track.getCurrentAnimationTime() / track.getDuration();
            if (phase >= 0f && phase < 1f) state.phaseMask |= 1 << (int) (phase * 8f);
            synchronized (snapshots) {
                snapshots.put(slot, poses);
            }
        }
    }

    private static void startBuild(Key key, AnimationPlayer player, AnimationTrack track) {
        if (build != null || key.source == null || key.source.numBones() > 60) return;
        float duration = key.clip.getDuration();
        int frames = (int) Math.ceil(duration * HZ);
        int bones = key.target.numBones();
        if (frames < 2 || frames > MAX_FRAMES || bones < 1 || bones > 60) return;
        int size = frames * bones * 64;
        if (size > MAX_BYTES - bytes) return;
        build = new Build(key, player, track, frames, bones);
        advanceBuild();
    }

    private static void advanceBuild() {
        if (build == null || System.nanoTime() < nextSamples) return;
        nextSamples = System.nanoTime() + 4_000_000L;
        for (int sample = 0; sample < 2; sample++) {
            build.sample();
            if (build.frame == build.frames) {
                int size = build.frames * build.bones * 16;
                build.matrices.position(0).limit(size);
                clips.put(build.key, new Clip(build.matrices.asReadOnlyBuffer(), build.frames, build.bones,
                    build.key.clip.getDuration()));
                bytes += size * Float.BYTES;
                completed++;
                Build finished = build;
                build = null;
                finished.release();
                break;
            }
        }
    }

    static Pose sample(Clip clip, float time) {
        float frame = time * (clip.frames / clip.duration);
        if (!Float.isFinite(frame)) frame = 0f;
        frame -= (float) Math.floor(frame / clip.frames) * clip.frames;
        int first = Math.min((int) frame, clip.frames - 1);
        int second = first + 1 == clip.frames ? 0 : first + 1;
        int stride = clip.bones * 4;
        return new Pose(clip, first * stride, second * stride, frame - first);
    }

    static boolean matches(Pose pose, FloatBuffer palette) {
        int count = pose.clip.bones * 16;
        if (palette.remaining() != count) return false;
        FloatBuffer baked = pose.clip.matrices;
        int a = pose.firstTexel * 4;
        int b = pose.secondTexel * 4;
        int start = palette.position();
        for (int i = 0; i < count; i++) {
            float from = baked.get(a + i);
            float to = baked.get(b + i);
            float value = from + (to - from) * pose.fraction;
            if (!(Math.abs(value - palette.get(start + i)) <= MATRIX_TOLERANCE)) return false;
        }
        return true;
    }

    static String report() {
        return "clips " + completed + ", palette mismatches " + rejected + ", pose solves skipped " + (bypassed - restored) + (failed ? ", disabled" : "");
    }
}
