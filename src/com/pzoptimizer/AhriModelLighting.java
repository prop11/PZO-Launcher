package com.pzoptimizer;

import zombie.core.math.PZMath;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;

final class AhriModelLighting {
    static final int LIGHT_LIMIT = 5;
    static final int FLOATS_PER_LIGHT = 6;
    static final int UNSUPPORTED = -1;

    private AhriModelLighting() {}

    static int collect(ModelSlotRenderData slot, float[] lighting) {
        if (slot.effectLights == null || slot.effectLights.length != LIGHT_LIMIT) return UNSUPPORTED;
        float angle = slot.animPlayerAngle;
        boolean worldRelative = !Float.isNaN(angle);
        if (worldRelative && (!Float.isFinite(angle) || !Float.isFinite(slot.x)
                || !Float.isFinite(slot.y) || !Float.isFinite(slot.z))) return UNSUPPORTED;

        float cos = org.joml.Math.cos(-angle);
        float sin = org.joml.Math.sin(-angle);
        int count = 0;
        for (int i = 0; i < LIGHT_LIMIT; i++) {
            var light = slot.effectLights[i];
            if (light == null) return UNSUPPORTED;
            int offset = i * FLOATS_PER_LIGHT;
            if (light.radius <= 0 || light.r + light.g + light.b == 0f) {
                lighting[offset] = 0f;
                lighting[offset + 1] = 1f;
                lighting[offset + 2] = 0f;
                lighting[offset + 3] = 0f;
                lighting[offset + 4] = 0f;
                lighting[offset + 5] = 0f;
                continue;
            }
            float x = light.x;
            float y = light.y;
            float z = light.z;
            if (worldRelative) {
                x -= slot.x;
                y -= slot.y;
                z -= slot.z;
            }
            float distance = length(x, y, z);
            if (!Float.isFinite(distance) || !Float.isFinite(light.r)
                    || !Float.isFinite(light.g) || !Float.isFinite(light.b)) return UNSUPPORTED;

            if (distance < 1.0e-4f) {
                x = 0f;
                y = 0f;
                z = 1f;
            } else {
                float inverse = 1f / distance;
                x *= inverse;
                y *= inverse;
                z *= inverse;
            }
            if (worldRelative) {
                float rotatedX = x * cos - y * sin;
                y = x * sin + y * cos;
                x = rotatedX;
            }

            // Character shaders use X/Z/Y coordinates, with the outward X axis flipped.
            // Keep each light in its stock slot index (even when attenuated to zero): shaders such as
            // PZOE_WetChars read Light0Direction directly without weighting by Light0Colour.
            float len = length(x, z, y);
            if (len < 1.0e-4f) {
                lighting[offset] = 0f;
                lighting[offset + 1] = 1f;
                lighting[offset + 2] = 0f;
            } else {
                float inverse = 1f / len;
                lighting[offset] = -x * inverse;
                lighting[offset + 1] = z * inverse;
                lighting[offset + 2] = y * inverse;
            }
            float attenuation = PZMath.clamp(1f - distance / light.radius, 0f, 1f);
            lighting[offset + 3] = PZMath.clamp(light.r * attenuation, 0f, 1f);
            lighting[offset + 4] = PZMath.clamp(light.g * attenuation, 0f, 1f);
            lighting[offset + 5] = PZMath.clamp(light.b * attenuation, 0f, 1f);
            count = i + 1;
        }
        return count;
    }

    private static float length(float x, float y, float z) {
        return (float) Math.sqrt(x * x + y * y + z * z);
    }
}
