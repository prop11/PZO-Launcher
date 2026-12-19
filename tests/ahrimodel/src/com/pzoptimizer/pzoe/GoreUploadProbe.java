package com.pzoptimizer.pzoe;

import java.lang.reflect.Field;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL20C;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;

/*
 * GoreModel keeps the program in use's last upload outside its map. Switching between two real PZOE model programs
 * with different zombies' gore must still leave each program with the values of its own last draw.
 */
public final class GoreUploadProbe {
    private GoreUploadProbe() {}

    public static void check(int first, int second) throws Exception {
        Field zero = GoreModel.class.getDeclaredField("ZERO");
        zero.setAccessible(true);
        int length = ((float[]) zero.get(null)).length;
        boolean wanted = GoreModel.wanted;
        GoreModel.wanted = true;
        ModelInstanceRenderData a = zombie(length, 0.25f), b = zombie(length, 0.75f);
        int[][] steps = {{first, 0}, {first, 1}, {second, 0}, {first, 1}, {first, 0}, {second, 1}, {first, 1}, {second, 0},
            {second, 0}, {first, 0}};
        try {
            for (int[] step : steps) {
                int program = step[0];
                ModelInstanceRenderData data = step[1] == 0 ? a : b;
                GL20C.glUseProgram(program);
                GoreModel.upload(program, data);
                float want = step[1] == 0 ? 0.25f : 0.75f;
                var got = BufferUtils.createFloatBuffer(4);
                GL20C.glGetUniformfv(program, GL20C.glGetUniformLocation(program, "PZOGoreInfo"), got);
                require(got.get(0) == want, "program " + program + " kept another draw's gore: " + got.get(0) + " instead of " + want);
            }
        } finally {
            GL20C.glUseProgram(0);
            GoreModel.forgetProgram(first);
            GoreModel.forgetProgram(second);
            GoreModel.wanted = wanted;
        }
        System.out.println("PASS: gore uploads keep each program's last zombie apart across program switches");
    }

    private static ModelInstanceRenderData zombie(int length, float mark) {
        var data = new ModelInstanceRenderData();
        float[] gore = new float[length];
        gore[32] = mark;
        data.properties.SetFloatArray(GoreModel.DATA, gore);
        return data;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
