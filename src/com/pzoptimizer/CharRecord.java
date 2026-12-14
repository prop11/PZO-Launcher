package com.pzoptimizer;

import zombie.characters.IsoZombie;
import zombie.core.skinnedmodel.ModelManager.ModelSlot;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.iso.IsoGridSquare;

final class CharRecord {
    IsoZombie zombie;
    IsoGridSquare square, renderSquare;
    ModelSlot slot;
    ModelInstance model;
    AnimationPlayer animation;
    ModelSlotRenderData data;
    float x, y, z, alpha, angle;
    int player;
    volatile boolean ready, skipped;
    private boolean partsRetained, slotRetained;

    void capture(IsoZombie zombie, ModelSlot slot, int player) {
        this.zombie = zombie;
        this.square = zombie.getCurrentSquare();
        this.renderSquare = zombie.getRenderSquare();
        this.slot = slot;
        this.model = slot.model;
        this.player = player;
        this.x = zombie.getX();
        this.y = zombie.getY();
        this.z = zombie.getZ();
        this.alpha = zombie.getAlpha(player);
        this.animation = model.animPlayer;
        this.angle = animation.getRenderedAngle();
    }

    boolean matches(ModelSlot slot, int player) {
        return this.slot == slot && this.player == player && slot.model == model
            && slot.character == zombie && zombie.legsSprite != null && zombie.legsSprite.modelSlot == slot
            && zombie.getCurrentSquare() == square && zombie.getRenderSquare() == renderSquare
            && zombie.getX() == x && zombie.getY() == y && zombie.getZ() == z && zombie.getAlpha(player) == alpha
            && model.animPlayer == animation && animation.getRenderedAngle() == angle && zombie.getTextureCreator() == null;
    }

    void retainParts() {
        if (partsRetained) return;
        RenderPrep.retainParts(data);
        partsRetained = true;
    }

    void retainSlot() {
        if (slotRetained) return;
        slot.renderRefCount++;
        slotRetained = true;
    }

    void releaseSlot() {
        if (!slotRetained) return;
        slot.renderRefCount--;
        slotRetained = false;
    }

    void clear() {
        zombie = null;
        square = null;
        renderSquare = null;
        slot = null;
        model = null;
        animation = null;
        data = null;
        ready = false;
        skipped = false;
        partsRetained = slotRetained = false;
    }
}
