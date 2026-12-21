package com.pzoptimizer.pzoe;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.FloatBuffer;
import java.util.Arrays;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL20;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.math.PZMath;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelInstance.EffectLight;
import zombie.core.skinnedmodel.model.ModelInstance.FrameLightInfo;
import zombie.core.skinnedmodel.model.ModelInstance.PlayerData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.iso.IsoCamera;
import zombie.iso.IsoGridSquare;
import zombie.iso.fboRenderChunk.FBORenderCell;
import zombie.iso.areas.IsoRoom;

/**
 * More Character Lights. The lighting library gives every square its five nearest lights, walls already counted. The
 * game takes the first four in whatever order they come, then writes its two ambient lights and the player's torch glow
 * over the last three slots. This hands the overwritten ones to Ahri's copies of the character shaders:
 *
 *   uniform vec4 PZOMoreLights[6];   per light: (direction, count in the first one), (colour, 0)
 */
public final class MoreLights {
    static final String UNIFORM = "PZOMoreLights", MARK = "PZO_MORE_LIGHTS";
    // Only the last three of the game's five slots are ever written over
    static final int MAX = 3, FLOATS = MAX * 8;

    static volatile boolean wanted;
    private static final ThreadLocal<float[]> scratch = ThreadLocal.withInitial(() -> new float[FLOATS]);
    // Render thread only, and only needed for characters with additional lights.
    private static FloatBuffer uniformBuffer;

    private MoreLights() {}

    private static final class Fields {
        static final VarHandle FRAME_LIGHTS;

        static {
            try {
                FRAME_LIGHTS = MethodHandles.privateLookupIn(PlayerData.class, MethodHandles.lookup())
                    .findVarHandle(PlayerData.class, "frameLights", FrameLightInfo[].class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    /** How many of a square's lights a character considers: the game stops at 4 of the 5. */
    public static int limit() {
        return wanted ? 5 : 4;
    }

    /** In ModelSlotRenderData.init just before its lights are worked out, on the thread that builds it. */
    public static void slot(ModelSlotRenderData data, ModelManager.ModelSlot slot) {
        if (!wanted || data.character == null || data.modelData.isEmpty()) return;
        float[] values = scratch.get();
        int count = 0;
        try {
            count = collect(data, slot, values, 0);
        } catch (Throwable problem) {
            wanted = false;
            com.pzoptimizer.PZOLogger.warn("[MoreLights] off: " + problem);
        }
        values[3] = count;
        for (var part : data.modelData) {
            // Most characters have no overwritten lights. Do not allocate a pack just to store zero.
            float[] pack = ModelSnow.packOf(part, count != 0);
            if (pack == null) continue;
            int offset = ModelSnow.P_MORE;
            int previous = (int) pack[offset + 3];
            if (count == 0 && previous == 0) continue;
            int used = count * 8;
            if (used != 0) System.arraycopy(values, 0, pack, offset, used);
            if (previous > count) Arrays.fill(pack, offset + used, offset + previous * 8, 0f);
        }
    }

    private static int collect(ModelSlotRenderData data, ModelManager.ModelSlot slot, float[] out, int at) {
        IsoGameCharacter character = data.character;
        IsoGridSquare square = character.getCurrentSquare();
        float angle = data.animPlayerAngle;
        if (square == null || data.debugChunkState || data.inVehicle || !Float.isFinite(angle)
                || slot.model.playerData == null) return 0;
        PlayerData lights = slot.model.playerData[IsoCamera.frameState.playerIndex];
        if (lights == null || FBORenderCell.instance.isBlackedOutBuildingSquare(square)) return 0;
        FrameLightInfo[] all = (FrameLightInfo[]) Fields.FRAME_LIGHTS.get(lights);
        if (all == null) return 0;
        float cos = 0f, sin = 0f;
        int count = 0;
        for (int i = all.length - MAX; i < all.length; i++) {
            FrameLightInfo light = all[i];
            if (light == null || !light.active || light.radius <= 0) continue;
            float x = light.x + 0.5f, y = light.y + 0.5f, z = light.z + 0.5f;
            float r = light.currentColor.x * 0.7f, g = light.currentColor.y * 0.7f, b = light.currentColor.z * 0.7f;
            // The same cases as PlayerData.updateLights
            if ((light.flags & IsoGridSquare.ResultLight.RLF_ROOMLIGHT) != 0 && inRoom(square.getRoom(), light.id)) {
                x = character.getX();
                y = character.getY();
                z = PZMath.fastfloor(character.getZ()) + 1;
            } else if ((light.flags & IsoGridSquare.ResultLight.RLF_TORCH) != 0) {
                boolean player = character instanceof IsoPlayer;
                if (player) {
                    int own = ((IsoPlayer) character).playerIndex * 4;
                    if (light.id >= own + 1 && light.id <= own + 4) continue;
                }
                x = light.x;
                y = light.y;
                z = light.z;
                r = light.currentColor.x * (player ? 1f : 2f);
                g = light.currentColor.y;
                b = light.currentColor.z;
            }
            EffectLight shown = lights.effectLightsMain[i];
            if (shown.radius == light.radius && shown.r == r && shown.g == g && shown.b == b) continue;

            x -= data.x;
            y -= data.y;
            z -= data.z;
            if (r + g + b <= 0f) continue;
            float distanceSq = x * x + y * y + z * z;
            if (distanceSq >= (float) light.radius * light.radius) continue;
            float distance = (float) Math.sqrt(distanceSq);
            float near = 1f - distance / light.radius;
            if (!(near > 0f)) continue;
            if (count == 0) {
                cos = org.joml.Math.cos(-angle);
                sin = org.joml.Math.sin(-angle);
            }
            if (distance < 1e-4f) {
                x = y = 0f;
                z = distance = 1f;
            }
            // Into the shader's frame: turned with the model, y up, x mirrored
            int to = at + count * 8;
            out[to] = -(x * cos - y * sin) / distance;
            out[to + 1] = z / distance;
            out[to + 2] = (x * sin + y * cos) / distance;
            out[to + 3] = 0f;
            out[to + 4] = Math.min(1f, r * near);
            out[to + 5] = Math.min(1f, g * near);
            out[to + 6] = Math.min(1f, b * near);
            out[to + 7] = 0f;
            count++;
        }
        return count;
    }

    private static boolean inRoom(IsoRoom room, int id) {
        return room != null && room.findRoomLightByID(id) != null;
    }

    /** Render thread, Ahri's program bound. last = what this program was sent before, NaN first if nothing. */
    static void upload(int location, float[] pack, float[] last) {
        float count = !wanted || pack == null ? 0f : pack[ModelSnow.P_MORE + 3];
        if (count == 0f && last[3] == 0f) return;
        if (count == 0f) {
            GL20.glUniform4f(location, 0f, 0f, 0f, 0f);
            last[3] = 0f;
            return;
        }
        int used = (int) count * 8;
        if (Arrays.equals(pack, ModelSnow.P_MORE, ModelSnow.P_MORE + used, last, 0, used)) return;
        System.arraycopy(pack, ModelSnow.P_MORE, last, 0, used);
        if (uniformBuffer == null) uniformBuffer = BufferUtils.createFloatBuffer(FLOATS);
        uniformBuffer.clear();
        uniformBuffer.put(last, 0, used).flip();
        GL20.glUniform4fv(location, uniformBuffer);
    }
}
