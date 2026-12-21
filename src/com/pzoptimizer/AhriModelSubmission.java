package com.pzoptimizer;

import java.util.ArrayList;
import java.util.Arrays;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import zombie.core.Core;
import zombie.core.ShaderHelper;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelMesh;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.skinnedmodel.model.VehicleModelInstance;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.SmartTexture;
import zombie.core.textures.Texture;
import zombie.debug.DebugOptions;
import zombie.iso.IsoMovingObject;
import zombie.iso.sprite.SkyBox;
import zombie.network.GameServer;

/**
 * Ahri's drawing of vehicles, and of the models outside the world pass: character previews, mannequins and corpse images.
 * They keep the game's shaders, so shader mods and PZO Enhancements look the same. The parts of one vehicle share nearly
 * everything, so a value or texture is sent once and again only when it changes. Render thread.
 */
public final class AhriModelSubmission {
    private static final int UNITS = 10;
    private static final int AMBIENT = 0, DEPTH = 3, BIAS = 4, LIGHTING = 5, HUE = 6, ALPHA = 7, SCALE = 8, HIGH_RES = 9, VALUES = 10;
    private static final int LIGHTS = 5, LIGHT_FLOATS = 11;

    /** What one of the game's shader programs holds since the batch began. */
    private static final class Program {
        Shader shader;
        int id;
        VehicleModelInstance vehicle;
        boolean lit, placed;
        final Texture[] textures = new Texture[UNITS];
        final float[] wanted = new float[VALUES], sent = new float[VALUES];
        final float[][] wantedLights = new float[LIGHTS][LIGHT_FLOATS], sentLights = new float[LIGHTS][LIGHT_FLOATS];
        final IsoMovingObject[] lightObjects = new IsoMovingObject[LIGHTS];
        int wantedMask, sentMask, wantedLightMask, sentLightMask;

        void open(Shader shader, int id) {
            this.shader = shader;
            this.id = id;
            lit = placed = false;
            wantedMask = sentMask = wantedLightMask = sentLightMask = 0;
        }

        // Keeps no texture or vehicle alive between batches
        void close() {
            shader = null;
            vehicle = null;
            Arrays.fill(textures, null);
            Arrays.fill(lightObjects, null);
        }
    }

    private static final ArrayList<Program> programs = new ArrayList<>();
    private static final Texture[] units = new Texture[UNITS];
    private static int used;
    private static Program current;
    private static AhriModelArrays arrays;
    private static boolean active, vehicle, failed, vehicleAnnounced, previewAnnounced;
    private static long vehicles, vehicleParts, previews, previewParts, stockParts;

    private AhriModelSubmission() {}

    static String diagnosticJson() {
        return "{\"vehicles\":" + vehicles + ",\"vehicle_parts\":" + vehicleParts + ",\"previews\":" + previews
            + ",\"preview_parts\":" + previewParts + ",\"parts_with_game_vertex_setup\":" + stockParts + ",\"failed\":" + failed + "}";
    }

    public static void beginVehicle() {
        begin();
        vehicle = true;
        if (active) vehicles++;
    }

    public static void beginPreview() {
        begin();
        vehicle = false;
        if (active) previews++;
    }

    private static void begin() {
        // Still open only when the draw before this one threw
        end();
        active = !failed && !AhriBenchSwitches.stockModels && !Core.debug && !GameServer.server
            && AhriOpaqueModelPass.Access.HANDLE != null && AhriOpaqueModelPass.Access.FORMAT != null
            && GL.getCapabilities().OpenGL45 && !DebugOptions.instance.debugDrawSkipVboDraw.getValue()
            && !ViewpointStanddownGovernor.ownViewNow() && !JavaModLoader.hasUnverifiedStandaloneEntrypoint()
            && !ZombieBuddyCompat.hasActiveExternalPatches();
    }

    /** After the last part. Leaves the programs and bindings the way the game's last part does. */
    public static void end() {
        if (!active) return;
        try {
            if (arrays != null) arrays.release();
            if (current != null) {
                leave();
                if (!vehicle) {
                    ShaderHelper.forgetCurrentlyBound();
                    GL20C.glUseProgram(0);
                    ShaderHelper.glUseProgramObjectARB(0);
                }
            }
        } finally {
            active = false;
            for (int i = 0; i < used; i++) programs.get(i).close();
            used = 0;
            current = null;
            Arrays.fill(units, null);
        }
    }

    // PZO Enhancements clears its wounds from a program when the game ends it, so each one still ends while bound
    private static void leave() {
        settle(current);
        current.shader.End();
    }

    public static void start(Shader shader) {
        if (!active) {
            shader.Start();
            return;
        }
        int id = shader.getID();
        if (current != null && (current.shader != shader || current.id != id)) {
            leave();
            current = null;
        }
        shader.Start();
        if (current != null) return;
        for (int i = 0; i < used; i++) {
            Program known = programs.get(i);
            if (known.shader == shader && known.id == id) {
                current = known;
                return;
            }
        }
        if (used == programs.size()) programs.add(new Program());
        current = programs.get(used++);
        current.open(shader, id);
    }

    public static void stop(Shader shader) {
        if (!active) shader.End();
    }

    /** The preview unbinds its program after every part. Ahri does at the end. */
    public static void useProgram(int program) {
        if (!active) GL20C.glUseProgram(program);
    }

    public static void defaultProgram(int program) {
        if (!active) ShaderHelper.glUseProgramObjectARB(program);
    }

    public static void forgetProgram() {
        if (!active) ShaderHelper.forgetCurrentlyBound();
    }

    /** The vehicle's textures, damage, blood, rust and paint, the same for all its parts. False leaves them to the game. */
    public static boolean material(Shader shader, VehicleModelInstance vehicle, ModelSlotRenderData slot) {
        if (!active || vehicle == null) return false;
        texture(shader, vehicle.tex, "Texture0", 0);
        texture(shader, vehicle.textureRust, "TextureRust", 1);
        texture(shader, vehicle.textureMask, "TextureMask", 2);
        texture(shader, vehicle.textureLights, "TextureLights", 3);
        texture(shader, vehicle.textureDamage1Overlay, "TextureDamage1Overlay", 4);
        texture(shader, vehicle.textureDamage1Shell, "TextureDamage1Shell", 5);
        texture(shader, vehicle.textureDamage2Overlay, "TextureDamage2Overlay", 6);
        texture(shader, vehicle.textureDamage2Shell, "TextureDamage2Shell", 7);
        if (Core.getInstance().getPerfReflectionsOnLoad() && !Core.getInstance().getUseOpenGL21()) {
            sky(shader, "TextureReflectionA", 8);
            sky(shader, "TextureReflectionB", 9);
        }
        if (current.vehicle == vehicle) return true;
        shader.setReflectionParam(SkyBox.getInstance().getTextureShift(), vehicle.refWindows, vehicle.refBody);
        shader.setTextureUninstall1(vehicle.textureUninstall1);
        shader.setTextureUninstall2(vehicle.textureUninstall2);
        shader.setTextureLightsEnables1(vehicle.textureLightsEnables1);
        shader.setTextureLightsEnables2(vehicle.textureLightsEnables2);
        shader.setTextureDamage1Enables1(vehicle.textureDamage1Enables1);
        shader.setTextureDamage1Enables2(vehicle.textureDamage1Enables2);
        shader.setTextureDamage2Enables1(vehicle.textureDamage2Enables1);
        shader.setTextureDamage2Enables2(vehicle.textureDamage2Enables2);
        shader.setMatrixBlood1(vehicle.matrixBlood1Enables1, vehicle.matrixBlood1Enables2);
        shader.setMatrixBlood2(vehicle.matrixBlood2Enables1, vehicle.matrixBlood2Enables2);
        shader.setTextureRustA(vehicle.textureRustA);
        shader.setTexturePainColor(vehicle.painColor, slot.alpha);
        current.vehicle = vehicle;
        return true;
    }

    // The game draws on without a sky image it can't bind
    private static void sky(Shader shader, String name, int unit) {
        try {
            var sky = SkyBox.getInstance();
            texture(shader, (Texture) (unit == 8 ? sky.getTextureCurrent() : sky.getTexturePrev()), name, unit);
        } catch (Throwable ignored) {
        }
    }

    public static void texture(Shader shader, Texture texture, String name, int unit) {
        if (!active || unit < 0 || unit >= UNITS || texture == null) {
            shader.setTexture(texture, name, unit);
            return;
        }
        if (units[unit] == texture && current.textures[unit] == texture) return;
        shader.setTexture(texture, name, unit);
        if (texture instanceof SmartTexture) {
            // Binding one can bake it, which goes through other textures
            Arrays.fill(units, null);
            return;
        }
        // Nothing was bound when the shader has no such texture
        if (shader.getShaderProgram().getUniform(name, GL20C.GL_SAMPLER_2D) == null) return;
        units[unit] = texture;
        current.textures[unit] = texture;
    }

    public static void lights(Model model, ModelSlotRenderData slot, int count) {
        if (active && current.lit) return;
        model.setLights(slot, count);
        if (active) current.lit = true;
    }

    /** Only DrawVehicle, which always passes its identity matrix. */
    public static void transform(Shader shader, org.joml.Matrix4f identity, boolean transpose) {
        if (active && current.placed) return;
        shader.setTransformMatrix(identity, transpose);
        if (active) current.placed = true;
    }

    public static void light(Shader shader, int index, float x, float y, float z, float r, float g, float b, float radius,
                             float angle, ModelInstance instance) {
        IsoMovingObject object = instance.object;
        light(shader, index, x, y, z, r, g, b, radius, angle, object == null ? 0f : object.getX(),
            object == null ? 0f : object.getY(), object == null ? 0f : object.getZ(), object);
    }

    // The preview first clears all five lights, then sets some again. Only what the draw needs is sent.
    public static void light(Shader shader, int index, float x, float y, float z, float r, float g, float b, float radius,
                             float angle, float offsetX, float offsetY, float offsetZ, IsoMovingObject object) {
        if (!active || index < 0 || index >= LIGHTS) {
            shader.setLight(index, x, y, z, r, g, b, radius, angle, offsetX, offsetY, offsetZ, object);
            return;
        }
        float[] light = current.wantedLights[index];
        // The shader gets the same values for every light that is off
        if (r + g + b == 0f || radius <= 0f) {
            Arrays.fill(light, 0f);
            current.lightObjects[index] = null;
        } else {
            light[0] = x;
            light[1] = y;
            light[2] = z;
            light[3] = r;
            light[4] = g;
            light[5] = b;
            light[6] = radius;
            light[7] = angle;
            light[8] = offsetX;
            light[9] = offsetY;
            light[10] = offsetZ;
            current.lightObjects[index] = object;
        }
        current.wantedLightMask |= 1 << index;
    }

    public static void ambient(Shader shader, float r, float g, float b) {
        if (!active) {
            shader.setAmbient(r, g, b);
            return;
        }
        want(AMBIENT, r);
        want(AMBIENT + 1, g);
        want(AMBIENT + 2, b);
    }

    public static void depth(Shader shader, float value) {
        if (active) want(DEPTH, value);
        else shader.setTargetDepth(value);
    }

    public static void depthBias(Shader shader, float value) {
        if (active) want(BIAS, value);
        else shader.setDepthBias(value);
    }

    public static void lightingAmount(Shader shader, float value) {
        if (active) want(LIGHTING, value);
        else shader.setLightingAmount(value);
    }

    public static void hue(Shader shader, float value) {
        if (active) want(HUE, value);
        else shader.setHueShift(value);
    }

    public static void alpha(Shader shader, float value) {
        if (active) want(ALPHA, value);
        else shader.setShaderAlpha(value);
    }

    public static void scale(Shader shader, float value) {
        if (active) want(SCALE, value);
        else shader.setScale(value);
    }

    public static void highResDepth(Shader shader, float value) {
        if (active) want(HIGH_RES, value);
        else shader.setHighResDepthMultiplier(value);
    }

    private static void want(int value, float x) {
        current.wanted[value] = x;
        current.wantedMask |= 1 << value;
    }

    public static void draw(ModelMesh mesh, Shader shader) {
        if (!active || shader == null || current == null || mesh.vb == null) {
            AhriOpaqueModelPass.stockNext();
            mesh.Draw(shader);
            return;
        }
        settle(current);
        boolean drawn = false;
        if (!failed) {
            try {
                if (arrays == null) arrays = new AhriModelArrays();
                drawn = arrays.draw(mesh.vb, shader);
                // An instanced mesh in a preview goes through the game's own vertex setup next
                if (!vehicle) arrays.unbind();
            } catch (RuntimeException | LinkageError error) {
                failed = true;
                PZOLogger.error("[Ahri] Vehicle and preview drawing disabled for this session, using stock drawing", error);
                GL30C.glBindVertexArray(0);
            }
        }
        if (!drawn) {
            stockParts++;
            AhriOpaqueModelPass.stockNext();
            mesh.Draw(shader);
        }
        if (vehicle) vehicleParts++;
        else previewParts++;
        if (vehicle ? vehicleAnnounced : previewAnnounced) return;
        if (vehicle) vehicleAnnounced = true;
        else previewAnnounced = true;
        PZOLogger.info(vehicle ? "[Ahri] Drawing vehicles" : "[Ahri] Drawing previews, mannequins and corpse images");
    }

    // Sends what changed since the program's last draw. The program is bound.
    private static void settle(Program p) {
        Shader shader = p.shader;
        for (int i = 0; i < LIGHTS; i++) {
            int bit = 1 << i;
            if ((p.wantedLightMask & bit) == 0) continue;
            float[] l = p.wantedLights[i];
            if ((p.sentLightMask & bit) != 0 && Arrays.equals(l, p.sentLights[i])) continue;
            shader.setLight(i, l[0], l[1], l[2], l[3], l[4], l[5], l[6], l[7], l[8], l[9], l[10], p.lightObjects[i]);
            System.arraycopy(l, 0, p.sentLights[i], 0, LIGHT_FLOATS);
            p.sentLightMask |= bit;
        }
        if (changed(p, AMBIENT) | changed(p, AMBIENT + 1) | changed(p, AMBIENT + 2)) {
            shader.setAmbient(p.wanted[AMBIENT], p.wanted[AMBIENT + 1], p.wanted[AMBIENT + 2]);
        }
        if (changed(p, DEPTH)) shader.setTargetDepth(p.wanted[DEPTH]);
        if (changed(p, BIAS)) shader.setDepthBias(p.wanted[BIAS]);
        if (changed(p, LIGHTING)) shader.setLightingAmount(p.wanted[LIGHTING]);
        if (changed(p, HUE)) shader.setHueShift(p.wanted[HUE]);
        if (changed(p, ALPHA)) shader.setShaderAlpha(p.wanted[ALPHA]);
        if (changed(p, SCALE)) shader.setScale(p.wanted[SCALE]);
        if (changed(p, HIGH_RES)) shader.setHighResDepthMultiplier(p.wanted[HIGH_RES]);
    }

    private static boolean changed(Program p, int value) {
        int bit = 1 << value;
        if ((p.wantedMask & bit) == 0 || (p.sentMask & bit) != 0 && p.wanted[value] == p.sent[value]) return false;
        p.sent[value] = p.wanted[value];
        p.sentMask |= bit;
        return true;
    }
}
