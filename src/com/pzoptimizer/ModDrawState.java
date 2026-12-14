package com.pzoptimizer;

import zombie.core.sprite.GenericSpriteRenderState;

/** One recorded stretch of drawing: where it belongs in the world list, and its own draws (ModDrawLists). */
final class ModDrawState extends GenericSpriteRenderState {
    int at;
    int postAt;

    ModDrawState(int index) {
        super(index);
    }
}
