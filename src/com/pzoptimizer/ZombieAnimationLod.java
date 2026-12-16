package com.pzoptimizer;

import java.util.WeakHashMap;
import zombie.ZomboidFileSystem;
import zombie.ai.states.PathFindState;
import zombie.ai.states.WalkTowardState;
import zombie.ai.states.ZombieIdleState;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.Core;
import zombie.core.skinnedmodel.ModelManager.ModelSlot;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.animation.AnimationTrack;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.network.GameClient;
import zombie.network.GameServer;

final class ZombieAnimationLod {
    private static final float MID_DISTANCE = setting("midTiles", 24f, 12f, 100f);
    private static final float MID_ZOOM = setting("midZoom", 1.75f, 1f, 5f);
    private static final float FAR_DISTANCE = setting("bakedTiles", 32f, 16f, 120f);
    private static final float FAR_ZOOM = setting("bakedZoom", 2.25f, 1f, 5f);
    private static final float IMPOSTOR_DISTANCE = setting("impostorTiles", 40f, 20f, 150f);
    private static final float IMPOSTOR_ZOOM = setting("impostorZoom", 2.5f, 1f, 5f);
    private static final float EXIT_DISTANCE_DELTA = 3f;
    private static final float EXIT_ZOOM_DELTA = 0.15f;
    private static final float MAX_STEP = 1f / 40f;
    private static final WeakHashMap<AnimationPlayer, History> history = new WeakHashMap<>();
    private static final WeakHashMap<String, Boolean> vanillaPaths = new WeakHashMap<>();
    private static final WeakHashMap<IsoZombie, Boolean> farHistory = new WeakHashMap<>();
    private static final WeakHashMap<IsoZombie, Integer> impostorViews = new WeakHashMap<>();
    private static long epoch;
    private static volatile long held, resolved;

    private static final class History {
        AnimationTrack track;
        Object clip;
        long epoch;
        float angle, delta, trackTime;
        boolean held;
    }

    private ZombieAnimationLod() {}

    static void begin() {
        epoch++;
    }

    static void reset(Object player) {
        if (BoneBatch.gameThreadNow()) history.remove(player);
    }

    static boolean hold(AnimationPlayer player, IsoZombie zombie, float dt) {
        if (!LaunchOptimization.ZOMBIE_ANIMATION_LOD.enabled()) return false;
        History prior = history.get(player);
        IsoPlayer local = IsoPlayer.players[0];
        if (local == null || IsoPlayer.numPlayers != 1 || !Float.isFinite(dt) || dt <= 0f || dt > MAX_STEP
                || Core.debug || GameClient.client || GameServer.server || ViewpointStanddownGovernor.ownViewNow()
                || zombie.getTarget() != null || zombie.isSceneCulled() || !zombie.getDoRender()
                || player.isBoneTransformsNeedFirstFrame()
                || zombie.isOutlineHighlight(0)
                || !allowsTier(zombie.DistTo(local), Core.getInstance().getZoom(0), MID_DISTANCE, MID_ZOOM, prior != null)
                || ZombieBakedPose.needsValidationPose(zombie, local)
                || !ordinary(zombie) || zombie.legsSprite == null || !supportsModel(zombie.legsSprite.modelSlot)) {
            if (prior != null) history.remove(player);
            return false;
        }
        AnimationTrack track = stableTrack(player);
        if (track == null || Math.abs(player.getShoulderTwistAngle()) > 0.03f) {
            if (prior != null) history.remove(player);
            return false;
        }

        float angle = player.getRenderedAngle();
        boolean skip = prior != null && prior.epoch == epoch - 1 && !prior.held
            && prior.track == track && prior.clip == track.getClip()
            && Math.abs(angle - prior.angle) <= 0.025f;
        if (prior == null) {
            prior = new History();
            history.put(player, prior);
        }
        prior.track = track;
        prior.clip = track.getClip();
        prior.epoch = epoch;
        prior.angle = angle;
        prior.held = skip;
        prior.delta = dt;
        prior.trackTime = track.getCurrentAnimationTime();
        if (skip) held++;
        return skip;
    }

    static void refresh(AnimationPlayer player) {
        History pose = history.get(player);
        if (pose == null || !pose.held || pose.epoch < epoch - 1) return;
        pose.held = false;
        if (player.getMultiTrack().getTrackCount() == 1 && player.getMultiTrack().getTrackAt(0) == pose.track && pose.track.getClip() == pose.clip
                && pose.track.getCurrentAnimationTime() == pose.trackTime) {
            BoneBatch.finishHeldPose(player, pose.delta);
            resolved++;
        }
    }

    static AnimationTrack stableTrack(AnimationPlayer player) {
        if (player.getMultiTrack().getTrackCount() != 1) return null;
        AnimationTrack track = player.getMultiTrack().getTrackAt(0);
        if (!track.hasClip() || !track.isLooping() || track.isRagdoll() || track.hasBoneMask()
                || track.isGrappler() || track.reverse || track.getLayerIdx() != 0
                || !(track.getBlendWeight() >= 0.999f)) return null;
        String name = track.getClip().name;
        return name.equals("Zombie_Idle") || name.equals("Zombie_Walk") || name.equals("Zombie_Walk2")
            || name.equals("Zombie_Walk3") || name.equals("Zombie_Walk4") || name.equals("Zombie_Walk5") ? track : null;
    }

    static boolean ordinary(IsoZombie zombie) {
        if (!zombie.isCurrentState(ZombieIdleState.instance()) && !zombie.isCurrentState(WalkTowardState.instance())
                && !zombie.isCurrentState(PathFindState.instance())) return false;
        if (zombie.isOnFire() || zombie.isCrawling() || zombie.isOnFloor() || zombie.isSkeleton()
                || zombie.isDead() || zombie.isAiming() || zombie.isSeatedInVehicle()
                || zombie.primaryHandModel != null || zombie.secondaryHandModel != null
                || !zombie.getAttachedItems().isEmpty() || ModApi.isFullRate(zombie) || RealLimbsCompat.isBody(zombie)) return false;
        String walk = zombie.getWalkType();
        return walk == null || !walk.startsWith("sprint");
    }

    static boolean supportsModel(ModelSlot slot) {
        if (slot == null || slot.model == null || !vanilla(slot.model.model)) return false;
        ModelInstance body = slot.model;
        for (ModelInstance part : slot.sub) {
            if (part == null || !part.sub.isEmpty() || part.animPlayer != body.animPlayer || !vanilla(part.model)) return false;
        }
        return true;
    }

    private static boolean vanilla(Model model) {
        if (model == null || model.mesh == null || !model.mesh.isReady()) return false;
        String path = model.mesh.fullPath;
        return path != null && vanillaPaths.computeIfAbsent(path,
            file -> ZomboidFileSystem.instance.getModIdForFile(file) == null);
    }

    static boolean isFar(IsoZombie zombie, IsoPlayer local) {
        boolean far = allowsTier(zombie.DistTo(local), Core.getInstance().getZoom(0), FAR_DISTANCE, FAR_ZOOM,
            farHistory.containsKey(zombie));
        if (far) farHistory.put(zombie, Boolean.TRUE);
        else farHistory.remove(zombie);
        return far;
    }

    static boolean allowImpostor(IsoZombie zombie, int view, float x, float y, float zoom) {
        int bit = 1 << view;
        boolean wasFlat = (impostorViews.getOrDefault(zombie, 0) & bit) != 0;
        float distance = (float) Math.sqrt(x * x + y * y);
        return allowsTier(distance, zoom, IMPOSTOR_DISTANCE, IMPOSTOR_ZOOM, wasFlat)
            && !zombie.isOutlineHighlight(view) && ordinary(zombie)
            && zombie.legsSprite != null && supportsModel(zombie.legsSprite.modelSlot);
    }

    static void setImpostor(IsoZombie zombie, int view, boolean flat) {
        int bit = 1 << view;
        int views = impostorViews.getOrDefault(zombie, 0);
        if (flat) views |= bit;
        else views &= ~bit;
        if (views == 0) impostorViews.remove(zombie);
        else impostorViews.put(zombie, views);
    }

    static boolean allowsTier(float distance, float zoom, float tiles, float minimumZoom, boolean inTier) {
        return distance >= tiles - (inTier ? EXIT_DISTANCE_DELTA : 0f)
            && zoom >= minimumZoom - (inTier ? EXIT_ZOOM_DELTA : 0f);
    }

    private static float setting(String name, float defaultValue, float min, float max) {
        try {
            float value = Float.parseFloat(System.getProperty("pzo.zombieLod." + name, Float.toString(defaultValue)));
            return value >= min && value <= max ? value : defaultValue;
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    static long heldUpdates() {
        return held - resolved;
    }
}
