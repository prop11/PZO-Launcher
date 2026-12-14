package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import zombie.characters.IsoGameCharacter;
import zombie.core.skinnedmodel.ModelManager.ModelSlot;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.iso.fboRenderChunk.FBORenderTracerEffects;

public final class RenderPrep {
    private static final ThreadLocal<CharRecord> PREPARING = new ThreadLocal<>();

    private RenderPrep() {}

    public static boolean preparingCharacterModel() {
        return PREPARING.get() != null;
    }

    static void build(CharRecord[] records, int from, int to) {
        try {
            for (int i = from; i < to; i++) {
                if (CharDraw.buildingStopped()) return;
                CharRecord record = records[i];
                if (record.skipped) continue;
                PREPARING.set(record);
                build(record);
            }
        } finally {
            PREPARING.remove();
        }
    }

    public static AnimationPlayer animationPlayer(IsoGameCharacter character) {
        CharRecord record = PREPARING.get();
        return record != null && character == record.zombie ? record.animation : character.getAnimationPlayer();
    }

    private static void build(CharRecord record) {
        var data = ModelSlotRenderData.alloc();
        data.modelSlot = record.slot;
        Rendered.FIELD.set(data, false);
        record.data = data;
        data.initModel(record.slot);
        data.init(record.slot);
        record.ready = true;
    }

    static boolean canPrepare(ModelSlot slot) {
        if (usesTexturePreparation(slot.model)) return false;
        for (int i = 0; i < slot.sub.size(); i++) {
            if (usesTexturePreparation(slot.sub.get(i))) return false;
        }
        return true;
    }

    public static void addModelReference(ModelInstance model) {
        if (!preparingCharacterModel()) model.renderRefCount++;
    }

    static void retainParts(ModelSlotRenderData data) {
        // I take the references on the same thread as stock drawModel.
        for (int i = 0; i < data.modelData.size(); i++) data.modelData.get(i).modelInstance.renderRefCount++;
    }

    private static boolean usesTexturePreparation(ModelInstance model) {
        if (model.hasTextureCreator() || model.getTextureInitializer() != null) return true;
        for (int i = 0; i < model.sub.size(); i++) {
            if (usesTexturePreparation(model.sub.get(i))) return true;
        }
        return false;
    }

    public static void releaseWeaponTransform(FBORenderTracerEffects effects, IsoGameCharacter character) {
        if (!preparingCharacterModel()) effects.releaseWeaponTransform(character);
    }

    private static final class Rendered {
        static final VarHandle FIELD;
        static {
            try {
                FIELD = MethodHandles.privateLookupIn(ModelSlotRenderData.class, MethodHandles.lookup())
                    .findVarHandle(ModelSlotRenderData.class, "rendered", boolean.class);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }
}
