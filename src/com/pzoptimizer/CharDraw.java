package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import zombie.Lua.Event;
import zombie.Lua.LuaEventManager;
import zombie.ai.states.FakeDeadZombieState;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.skinnedmodel.ModelManager.ModelSlot;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.textures.TextureDraw;
import zombie.debug.DebugOptions;
import zombie.iso.IsoCamera;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.fboRenderChunk.FBORenderCell;
import zombie.iso.fboRenderChunk.FBORenderTracerEffects;
import zombie.network.GameClient;
import zombie.network.GameServer;

public final class CharDraw {
    private static final int BATCH_SIZE = 8;
    private static final ArrayList<Build> jobs = new ArrayList<>(8);
    private static CharRecord[] ordered = new CharRecord[256];
    private static CharRecord[] bySlot = new CharRecord[256];
    private static Thread owner;
    private static FBORenderCell scene;
    private static int player, count, adopted, fellBack;
    private static long waitNs;
    private static boolean consuming, failed, logged;
    private static volatile boolean stopBuilding;

    private CharDraw() {}

    public static void start(FBORenderCell cell) {
        if (owner != null) return;
        if (failed || !CharDrawPatch.ready() || Core.debug || GameServer.server || GameClient.client
                || cell.renderDebugChunkState || IsoPlayer.numPlayers != 1 || ViewpointStanddownGovernor.ownViewNow()
                || IsoCamera.getCameraCharacter() != IsoPlayer.getInstance() || !Extensions.permitsWorkerModelPreparation()
                || !DebugOptions.instance.threadModelSlotInit.getValue()
                || !DebugOptions.instance.isoSprite.renderModels.getValue()) return;
        var world = IsoWorld.instance;
        if (world == null || world.getCell() == null) return;
        var objects = world.getCell().getObjectList();
        owner = Thread.currentThread();
        scene = cell;
        player = IsoCamera.frameState.playerIndex;
        stopBuilding = false;
        int from = 0;
        try {
            for (var object : objects) {
                if (object.getClass() != IsoZombie.class) continue;
                IsoZombie zombie = (IsoZombie) object;
                ModelSlot slot = candidate(cell, zombie);
                if (slot == null) continue;
                if (slot.id >= bySlot.length) bySlot = Arrays.copyOf(bySlot, Math.max(slot.id + 1, bySlot.length * 2));
                if (bySlot[slot.id] != null) continue;
                zombie.checkUpdateModelTextures();
                if (zombie.getTextureCreator() != null || !RenderPrep.canPrepare(slot)) continue;
                slot.model.updateLights();
                if (count == ordered.length) ordered = Arrays.copyOf(ordered, ordered.length * 2);
                CharRecord record = ordered[count];
                if (record == null) ordered[count] = record = new CharRecord();
                record.capture(zombie, slot, player);
                bySlot[slot.id] = record;
                count++;
                if (count - from == BATCH_SIZE) {
                    submit(from, count);
                    from = count;
                }
            }
            if (count > from) submit(from, count);
        } catch (Throwable problem) {
            fail(problem);
        }
    }

    private static void submit(int from, int to) {
        var build = new Build();
        CharRecord[] records = ordered;
        build.job = FrameWorkers.submit(1, ignored -> {
            if (!build.claimed.compareAndSet(false, true)) return;
            try {
                RenderPrep.build(records, from, to);
            } catch (Throwable failure) {
                build.failure = failure;
            }
        });
        jobs.add(build);
    }

    static boolean buildingStopped() { return stopBuilding; }

    private static ModelSlot candidate(FBORenderCell cell, IsoZombie zombie) throws Throwable {
        if (zombie.legsSprite == null || !zombie.legsSprite.hasActiveModel()
                || zombie.getCurrentState() == FakeDeadZombieState.instance() || !zombie.getDoRender()
                || zombie.isAlphaAndTargetZero() || zombie.isAlphaZero() || zombie.isSpriteInvisible()
                || zombie.isSeatedInVehicle() || zombie.isSittingOnFurniture() || zombie.sprite == null
                || !zombie.isbUseParts() || zombie.primaryHandModel != null || zombie.secondaryHandModel != null
                || ZombieModelBatch.ownsCharacterPreparation(zombie, player)) return null;
        var slot = zombie.legsSprite.modelSlot;
        if (slot == null || slot.id < 0 || slot.character != zombie || slot.model == null
                || slot.model.object != zombie || slot.model.animPlayer == null
                || zombie.getAnimationPlayer() != slot.model.animPlayer) return null;
        IsoGridSquare square = zombie.getCurrentSquare();
        if (square == null || !zombie.isOnScreen() || !(boolean) Visibility.CHECK.invokeExact(cell, square)) return null;
        return slot;
    }

    public static void renderOpaqueEvent(String name, Object player, Object x, Object y, Object z, Object square) {
        if (owner == Thread.currentThread() && !jobs.isEmpty()) {
            // I finish live reads before Lua can change a model or its pose.
            var events = OpaqueEvent.MAP;
            if (events == null) {
                protectBeforeLua();
            } else {
                synchronized (events) {
                    var event = events.get(name);
                    if (event != null && !event.callbacks.isEmpty()) protectBeforeLua();
                    LuaEventManager.triggerEvent(name, player, x, y, z, square);
                    return;
                }
            }
        }
        LuaEventManager.triggerEvent(name, player, x, y, z, square);
    }

    private static void protectBeforeLua() {
        stopJobs();
        for (int i = 0; i < count; i++) {
            var record = ordered[i];
            if (record.data == null) continue;
            record.retainParts();
            record.retainSlot();
        }
    }

    private static void stopJobs() {
        stopBuilding = true;
        for (var build : jobs) {
            if (build.claimed.compareAndSet(false, true)) continue;
            var job = build.job;
            if (!job.isDone()) {
                long start = System.nanoTime();
                job.join();
                waitNs += System.nanoTime() - start;
            }
            if (build.failure != null) fail(build.failure);
        }
        jobs.clear();
    }

    public static void beginMoving() {
        if (owner != Thread.currentThread()) return;
        consuming = !failed && count != 0 && !ViewpointStanddownGovernor.ownViewNow();
    }

    public static boolean lightsDone(ModelInstance model) {
        if (!consuming || owner != Thread.currentThread() || !(model.character instanceof IsoZombie zombie)
                || zombie.legsSprite == null) return false;
        ModelSlot slot = zombie.legsSprite.modelSlot;
        var record = matching(slot);
        return record != null && record.model == model;
    }

    public static boolean take(TextureDraw draw, ModelSlot slot) {
        if (!consuming || owner != Thread.currentThread()) return false;
        var record = offered(slot);
        if (record == null || record.skipped) return false;
        if (!record.ready || matching(slot) == null) return fallBack(record);
        try {
            FBORenderTracerEffects.getInstance().releaseWeaponTransform(record.zombie);
            Extensions.finishWorkerModelPreparation(record.data);
        } catch (Throwable failure) {
            fail(failure);
            return fallBack(record);
        }
        record.retainParts();
        record.releaseSlot();
        draw.type = TextureDraw.Type.DrawModel;
        draw.a = slot.id;
        draw.drawer = record.data;
        draw.future = null;
        record.data = null;
        record.ready = false;
        bySlot[slot.id] = null;
        adopted++;
        if (!logged) {
            logged = true;
            PZOLogger.info("[CharDrawPrep] Using a worker-prepared character model");
        }
        return true;
    }

    private static boolean fallBack(CharRecord record) {
        record.skipped = true;
        fellBack++;
        return false;
    }

    private static CharRecord offered(ModelSlot slot) {
        if (slot == null || slot.id < 0 || slot.id >= bySlot.length) return null;
        return bySlot[slot.id];
    }

    private static CharRecord matching(ModelSlot slot) {
        var record = offered(slot);
        return record != null && record.matches(slot, IsoCamera.frameState.playerIndex)
            && !ZombieModelBatch.ownsCharacterPreparation(record.zombie, player) ? record : null;
    }

    public static void endMoving() {
        consuming = false;
        if (owner == Thread.currentThread()) stopBuilding = true;
    }

    public static void finish(FBORenderCell cell) {
        if (owner != Thread.currentThread() || scene != cell) return;
        consuming = false;
        // I keep live model and pose reads inside this render pass.
        if (!jobs.isEmpty()) stopJobs();
        for (int i = 0; i < count; i++) {
            var record = ordered[i];
            if (record.data != null) {
                record.retainParts();
                record.retainSlot();
                SpriteRenderer.instance.drawGeneric(new Leftover(record.data));
            }
            bySlot[record.slot.id] = null;
            record.clear();
        }
        CharAb.sample(count, adopted, fellBack, waitNs);
        count = adopted = fellBack = 0;
        waitNs = 0;
        scene = null;
        owner = null;
    }

    static final class Leftover extends TextureDraw.GenericDrawer {
        private final ModelSlotRenderData data;

        Leftover(ModelSlotRenderData data) {
            this.data = data;
        }

        @Override public void render() {}
        @Override public void postRender() { data.postRender(); }
    }

    private static void fail(Throwable failure) {
        if (!failed) PZOLogger.warn("[CharDrawPrep] Returning to stock: " + failure);
        failed = true;
        consuming = false;
    }

    private static final class Build {
        final AtomicBoolean claimed = new AtomicBoolean();
        FrameWorkers.Job job;
        Throwable failure;
    }

    private static final class OpaqueEvent {
        static final HashMap<String, Event> MAP = map();

        @SuppressWarnings("unchecked")
        private static HashMap<String, Event> map() {
            try {
                return (HashMap<String, Event>) MethodHandles.privateLookupIn(LuaEventManager.class, MethodHandles.lookup())
                    .findStaticGetter(LuaEventManager.class, "EventMap", HashMap.class).invokeExact();
            } catch (Throwable failure) {
                return null;
            }
        }
    }

    private static final class Visibility {
        static final MethodHandle CHECK;
        static {
            try {
                CHECK = MethodHandles.privateLookupIn(FBORenderCell.class, MethodHandles.lookup())
                    .findVirtual(FBORenderCell.class, "shouldRenderSquare", MethodType.methodType(boolean.class, IsoGridSquare.class));
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }
}
