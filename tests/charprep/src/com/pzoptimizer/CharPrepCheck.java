package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.List;
import org.joml.Vector3f;
import zombie.asset.Asset;
import zombie.characters.IsoZombie;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.ModelManager.ModelSlot;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.TextureDraw;
import zombie.debug.DebugOptions;
import zombie.iso.IsoCamera;
import zombie.iso.sprite.IsoSprite;

public final class CharPrepCheck {
    private static final List<String> TARGETS =
        List.of(CharDrawPatch.PART, CharDrawPatch.MODEL, CharDrawPatch.DATA, CharDrawPatch.DRAW, CharDrawPatch.CELL);

    public static void premain(String args, Instrumentation inst) {
        var engine = new PZOptimAgent.EngineTransformer(IncompatibleModGuard.clearance());
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain pd, byte[] bytes) {
                return name != null && TARGETS.contains(name) ? engine.transform(loader, name, type, pd, bytes) : null;
            }
        });
    }

    public static void main(String[] args) throws Throwable {
        for (String owner : TARGETS) {
            Class.forName(owner.replace('/', '.'), false, CharPrepCheck.class.getClassLoader()).getDeclaredMethods();
        }
        require(CharDrawPatch.ready(), "not all pinned stock hooks installed");

        var unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        var zombie = (IsoZombie) unsafe.allocateInstance(IsoZombie.class);
        zombie.alpha = new float[]{.7f, 1f, 1f, 1f};
        zombie.legsSprite = (IsoSprite) unsafe.allocateInstance(IsoSprite.class);

        var model = new ModelInstance();
        model.character = zombie;
        model.object = zombie;
        model.model = asset(unsafe, false);
        var animation = AnimationPlayer.alloc(model.model);
        model.animPlayer = animation;
        field(zombie.characters.IsoGameCharacter.class, "animPlayer").set(zombie, animation);
        for (String name : new String[]{"maleModel", "femaleModel", "skeletonMaleModel", "skeletonFemaleModel"}) {
            field(ModelManager.class, name).set(ModelManager.instance, model.model);
        }
        model.playerData = new ModelInstance.PlayerData[4];
        var lights = model.playerData[0] = new ModelInstance.PlayerData();
        lights.currentAmbient = new Vector3f(.21f, .42f, .63f);
        lights.effectLightsMain = new ModelInstance.EffectLight[5];
        for (int i = 0; i < lights.effectLightsMain.length; i++) lights.effectLightsMain[i] = new ModelInstance.EffectLight();
        lights.effectLightsMain[0].set(2, 3, 1, .4f, .5f, .6f, 10);
        var slot = new ModelSlot(9, model, zombie);
        zombie.legsSprite.modelSlot = slot;
        var part = new ModelInstance();
        part.model = asset(unsafe, true);
        slot.sub.add(part);

        IsoCamera.frameState.playerIndex = 0;
        DebugOptions.instance.threadModelSlotInit.setValue(false);
        var stock = new TextureDraw();
        TextureDraw.drawModel(stock, slot);
        slot.renderRefCount++;
        var stockModel = (ModelSlotRenderData) stock.drawer;

        var record = new CharRecord();
        record.capture(zombie, slot, 0);
        prepareOnWorker(record);
        var prepared = record.data;
        require(part.renderRefCount == 1, "worker changed the stock draw's model reference count");
        require(prepared != stockModel && prepared.modelData.size() == 1 && stockModel.modelData.size() == 1,
            "worker did not build the stock attachment");
        require(prepared.alpha == stockModel.alpha && prepared.ambientR == stockModel.ambientR
            && prepared.animPlayerAngle == stockModel.animPlayerAngle && prepared.squareDepth == stockModel.squareDepth,
            "prepared sprite state differed from stock");
        for (String parameter : new String[]{"LightDirection", "LightColour"}) {
            require(Arrays.equals(prepared.properties.GetParameter(parameter).GetVector3Array(),
                stockModel.properties.GetParameter(parameter).GetVector3Array()), parameter + " differed from stock");
        }

        offer(record);
        record.retainParts();
        record.retainSlot();
        require(CharDraw.lightsDone(model), "already updated model lights did not get a stamp");
        model.updateLights();
        var draw = new TextureDraw();
        TextureDraw.drawModel(draw, slot);
        slot.renderRefCount++;
        require(draw.drawer == prepared && draw.future == null && draw.a == slot.id && draw.type == TextureDraw.Type.DrawModel,
            "prepared slot did not travel through the normal TextureDraw entry");
        require(slot.renderRefCount == 2 && part.renderRefCount == 2, "adoption did not transfer the reserved references");
        require(!CharDraw.lightsDone(model) && record.data == null, "prepared slot was offered twice");

        draw.postRender();
        stock.postRender();
        require(slot.renderRefCount == 0 && part.renderRefCount == 0, "used data kept a render reference");

        var leftover = new CharRecord();
        leftover.capture(zombie, slot, 0);
        prepareOnWorker(leftover);
        offer(leftover);
        zombie.alpha[0] = 1f;
        require(ZombieModelBatch.ownsCharacterPreparation(zombie, 0), "opaque zombies were not reserved for batching");
        require(!CharDraw.lightsDone(model) && !CharDraw.take(new TextureDraw(), slot),
            "changed alpha reused the prepared slot or bypassed batching");
        leftover.retainParts();
        leftover.retainSlot();
        var unused = new CharDraw.Leftover(leftover.data);
        unused.render();
        unused.postRender();
        require(slot.renderRefCount == 0 && part.renderRefCount == 0, "unused data kept a render reference");

        zombie.alpha[0] = .7f;
        var late = new CharRecord();
        late.capture(zombie, slot, 0);
        prepareOnWorker(late);
        late.ready = false;
        offer(late);
        var fallback = new TextureDraw();
        TextureDraw.drawModel(fallback, slot);
        slot.renderRefCount++;
        require(late.skipped && fallback.drawer != late.data && part.renderRefCount == 1,
            "an incomplete record displaced the stock draw or changed its references");
        late.ready = true;
        require(!CharDraw.take(new TextureDraw(), slot), "a late result was reused after falling back");
        late.retainParts();
        late.retainSlot();
        new CharDraw.Leftover(late.data).postRender();
        fallback.postRender();
        require(slot.renderRefCount == 0 && part.renderRefCount == 0, "late cleanup changed stock render references");
        System.out.println("PASS: pinned hooks, stock model parity, ready and late handoff, B1 ownership and reference release");
    }

    private static Model asset(sun.misc.Unsafe unsafe, boolean ready) throws Exception {
        var model = (Model) unsafe.allocateInstance(Model.class);
        model.effect = (Shader) unsafe.allocateInstance(Shader.class);
        model.isStatic = true;
        Field privateAsset = field(Asset.class, "priv");
        Object status = unsafe.allocateInstance(privateAsset.getType());
        field(privateAsset.getType(), "currentState").set(status, ready ? Asset.State.READY : Asset.State.EMPTY);
        privateAsset.set(model, status);
        return model;
    }

    private static void prepareOnWorker(CharRecord record) throws Throwable {
        Thread caller = Thread.currentThread();
        var finished = new java.util.concurrent.CountDownLatch(1);
        var job = FrameWorkers.submit(1, ignored -> {
            try {
                require(Thread.currentThread() != caller, "worker job ran on the caller");
                RenderPrep.build(new CharRecord[]{record}, 0, 1);
            } finally {
                finished.countDown();
            }
        });
        require(finished.await(5, java.util.concurrent.TimeUnit.SECONDS), "worker did not finish");
        Throwable error = job.join();
        if (error != null) throw error;
        require(record.ready, "worker did not publish a complete record");
    }

    private static void offer(CharRecord record) throws Exception {
        ((CharRecord[]) field(CharDraw.class, "bySlot").get(null))[record.slot.id] = record;
        field(CharDraw.class, "owner").set(null, Thread.currentThread());
        field(CharDraw.class, "consuming").setBoolean(null, true);
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        var result = owner.getDeclaredField(name);
        result.setAccessible(true);
        return result;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

}
