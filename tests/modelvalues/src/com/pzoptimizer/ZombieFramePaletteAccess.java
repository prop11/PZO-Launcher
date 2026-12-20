package com.pzoptimizer;

import zombie.core.skinnedmodel.model.ModelInstanceRenderData;

public final class ZombieFramePaletteAccess {
    private static final java.lang.reflect.Method SAME;

    static {
        try {
            SAME = ZombieFramePalette.class.getDeclaredMethod("sameLayerProperties", ModelInstanceRenderData.class, ModelInstanceRenderData.class);
            SAME.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static boolean same(ModelInstanceRenderData a, ModelInstanceRenderData b) throws Exception {
        return (boolean) SAME.invoke(null, a, b);
    }
}
