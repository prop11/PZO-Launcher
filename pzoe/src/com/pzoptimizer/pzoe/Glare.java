package com.pzoptimizer.pzoe;

import java.util.ArrayList;
import org.joml.Vector3f;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.core.textures.Texture;
import zombie.iso.IsoCamera;
import zombie.iso.IsoLightSource;
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.iso.PlayerCamera;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.objects.IsoFire;
import zombie.iso.objects.IsoFireManager;
import zombie.iso.objects.IsoLightSwitch;
import zombie.iso.sprite.IsoSprite;
import zombie.iso.sprite.IsoSpriteManager;
import zombie.vehicles.VehicleIDMap;

/**
 * Lens glare on bright lights at night for PZO Enhancements' Lens Glare (screen.frag declares PZOGlare):
 *
 *   uniform vec4 PZOGlare[48];   per light: (u, v in the world image, one square's width in pixels, brightness),
 *                                (r, g, b, 0)
 *   uniform vec4 PZOGlareInfo;   count, rain 0..1, night 0..1, 1 = live
 *
 * Sources: the game's cone lights (headlights and torches, brighter the more they point toward the camera), active
 * outdoor lamps with lit sprites (street lights, porch lights), and fires. The 24 nearest to
 * player 0 within 30 squares. Main thread, from ScreenPass.main: lamps and fires picked 4 times a second, cone
 * lights every frame since they move.
 */
final class Glare {

    static final int MAX = 24;
    private static final float RANGE_SQ = 30f * 30f;

    static volatile long askedNanos;
    // Card strength (modApi "glare")
    static volatile float amount = 1f;
    static volatile float rain, night;

    // x, y, z, r, g, b, brightness, distance squared, screen offset x, y (pixels at zoom 1)
    private static final int F = 10;
    private static final float[] fixed = new float[MAX * F], all = new float[MAX * 2 * F];
    private static int fixedCount, allCount;
    private static long lastGather;
    private static final ArrayList<IsoGameCharacter.TorchInfo> torches = new ArrayList<>();
    private static final Vector3f bulb = new Vector3f();
    private Glare() {}

    /** Main thread, once a frame from ScreenPass.main while the shader asks. */
    static void frame() {
        try {
            zombie.iso.weather.ClimateManager cm = zombie.iso.weather.ClimateManager.getInstance();
            night = Math.max(0f, Math.min(1f, 1f - cm.getDayLightStrength() * 1.3f));
            rain = cm.getPrecipitationIsSnow() ? 0f : Math.max(0f, Math.min(1f, com.pzoptimizer.pzoe.weather.WeatherLook.precipitation()));
            IsoPlayer p0 = IsoPlayer.players[0];
            if (p0 == null || night <= 0.02f) {
                allCount = 0;
                return;
            }
            float px = p0.getX(), py = p0.getY();
            long now = System.currentTimeMillis();
            if (now - lastGather > 250) {
                lastGather = now;
                gatherFixed(px, py);
            }
            System.arraycopy(fixed, 0, all, 0, fixedCount * F);
            allCount = fixedCount;
            torches.clear();
            zombie.iso.LightingJNI.getTorches(torches);
            for (int i = 0, n = torches.size(); i < n; i++) {
                IsoGameCharacter.TorchInfo t = torches.get(i);
                if (t == null || !t.cone || t.strength <= 0.05f) continue;
                float ax = t.angleX, ay = t.angleY, al = (float) Math.sqrt(ax * ax + ay * ay);
                // The camera sits toward +x +y: a light pointing that way shines into the lens
                float facing = al < 1e-4f ? 0f : Math.max(0f, (ax + ay) / al * 0.7071f);
                float k = Math.min(1.5f, t.strength) * (0.25f + 0.75f * facing * facing);
                if (t.r > t.g * 1.6f) k *= 0.4f;
                if (t.id >= 4096) {
                    if (!vehicleBulb(t.id)) continue;
                } else {
                    // Held at chest height (a level is 2.45 m, so 0.5 is about 1.2 m) and a little in front of the body
                    float fx = al < 1e-4f ? 0f : ax / al * 0.25f, fy = al < 1e-4f ? 0f : ay / al * 0.25f;
                    bulb.set(t.x + fx, t.y + fy, t.z + 0.5f);
                }
                allCount = offer(all, allCount, MAX, px, py, bulb.x, bulb.y, bulb.z, t.r, t.g, t.b, k, 0f, 0f);
            }
        } catch (Throwable e) {
            allCount = 0;
        }
    }

    private static boolean vehicleBulb(int torchId) {
        // LightingJNI uses 4096 + vehicle ID * 10 + light index on both supported builds.
        int id = torchId - 4096;
        var vehicle = VehicleIDMap.instance.get((short) (id / 10));
        int index = id % 10;
        if (vehicle == null || index >= vehicle.getLightCount()) return false;
        var part = vehicle.getLightByIndex(index);
        var script = vehicle.getScript();
        var light = part == null ? null : part.getLight();
        if (script == null || light == null || !light.getActive()) return false;

        String name = part.getId();
        if (vehicle.getAttachmentLocalPos(name, bulb) == null) {
            if (!name.startsWith("Headlight")) return false;
            // Stock cars define spotlight origins for lighting the road. Estimate the bulbs from the body dimensions.
            var extents = script.getExtents();
            var center = script.getCenterOfMassOffset();
            bulb.set(center.x + Math.signum(light.offset.x) * extents.x * 0.36f,
                center.y, center.z + Math.copySign(extents.z * 0.48f, light.offset.y));
        }
        vehicle.getWorldPos(bulb, bulb);
        // Match the vehicle renderer's chassis height and convert the rotated offset to levels.
        float base = vehicle.getDebugZ();
        bulb.z = base + (bulb.z - base - 0.7f) / 2.44949f;
        return true;
    }

    private static void gatherFixed(float px, float py) {
        fixedCount = 0;
        zombie.iso.IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null) return;
        java.util.Stack<IsoLightSource> lights = cell.getLamppostPositions();
        for (int i = 0, n = lights.size(); i < n; i++) {
            IsoLightSource l = lights.get(i);
            if (l == null || !l.isActive() || l.startlife > 0 || l.getRadius() < 4) continue;
            zombie.iso.IsoGridSquare sq = cell.getGridSquare(l.x, l.y, l.z);
            if (sq == null || !sq.isOutside()) continue;
            gatherLamp(l, px, py);
        }
        for (int i = 0, n = IsoFireManager.FireStack.size(); i < n; i++) {
            IsoFire f = IsoFireManager.FireStack.get(i);
            if (f == null || f.getSquare() == null) continue;
            fixedCount = offer(fixed, fixedCount, MAX, px, py, f.getSquare().getX() + 0.5f, f.getSquare().getY() + 0.5f,
                f.getSquare().getZ() + 0.3f, 1f, 0.55f, 0.2f, 0.55f, 0f, 0f);
        }
    }

    private static void gatherLamp(IsoLightSource light, float px, float py) {
        // Tile lighting also includes ground proxies for effects such as vehicle lightbars.
        if (light.switches == null) return;
        for (IsoLightSwitch sw : light.switches) {
            IsoSprite sprite = sw == null ? null : sw.getSprite();
            if (sprite == null || !sw.getProperties().has(IsoFlagType.HasLightOnSprite)
                || !sw.shouldShowOnOverlay()) continue;
            var overlay = sw.getOnOverlay();
            IsoSprite on = overlay != null ? overlay.getParentSprite()
                : sprite.tilesetName == null ? null
                : IsoSpriteManager.instance.namedMap.get(sprite.tilesetName + "_on_" + sprite.tileSheetIndex);
            Texture texture = on == null ? null : on.getTextureForFrame(
                0, sw.getForwardIsoDirection(), sw.isUseSnowSprite());
            if (texture == null || texture.getWidth() <= 0 || texture.getHeight() <= 0) continue;

            // Match the sprite renderer's trim and the individual fixture's render offset.
            float scale = texture.getWidthOrig() == 64 && texture.getHeightOrig() == 128 ? 2f : 1f;
            float ox = (texture.getOffsetX() + texture.getWidth() * 0.5f) * scale + on.soffX - sw.offsetX;
            float oy = (texture.getOffsetY() + texture.getHeight() * 0.5f) * scale + on.soffY
                - sw.offsetY - sw.getRenderYOffset() * 2f;
            fixedCount = offer(fixed, fixedCount, MAX, px, py, sw.getX(), sw.getY(), sw.getZ(),
                light.r, light.g, light.b, 0.8f, ox, oy);
            return;
        }
    }

    // Only lights player 0 can see: nothing through walls, from unseen areas, or from the surface while in a basement
    private static boolean seen(float x, float y, float z) {
        IsoPlayer p0 = IsoPlayer.players[0];
        zombie.iso.IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (p0 == null || cell == null || (p0.getZ() < 0f) != (z < 0f)) return false;
        zombie.iso.IsoGridSquare sq = cell.getGridSquare((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z));
        return sq != null && sq.isCouldSee(0);
    }

    // The max nearest; a full list drops its farthest for a nearer one
    private static int offer(float[] a, int count, int max, float px, float py, float x, float y, float z, float r, float g, float b, float k, float ox, float oy) {
        float dx = x - px, dy = y - py, d = dx * dx + dy * dy;
        if (d > RANGE_SQ || k <= 0.01f || !seen(x, y, z)) return count;
        int at = count;
        if (count >= max) {
            at = -1;
            float far = d;
            for (int i = 0; i < max; i++) {
                if (a[i * F + 7] > far) {
                    far = a[i * F + 7];
                    at = i;
                }
            }
            if (at < 0) return count;
        } else {
            count++;
        }
        int o = at * F;
        a[o] = x;
        a[o + 1] = y;
        a[o + 2] = z;
        a[o + 3] = r;
        a[o + 4] = g;
        a[o + 5] = b;
        a[o + 6] = k;
        a[o + 7] = d;
        a[o + 8] = ox;
        a[o + 9] = oy;
        return count;
    }

    /** This frame's lights for one player's camera, as the shader wants them, or null with none. */
    /** The 3D camera mod's 3D view: (x, y, level, brightness, r, g, b) per light, or null. */
    static float[] world() {
        int n = allCount;
        if (n == 0) return null;
        float[] out = new float[n * VpScreen.STRIDE];
        for (int i = 0; i < n; i++) {
            int o = i * F, d = i * VpScreen.STRIDE;
            out[d] = all[o];
            out[d + 1] = all[o + 1];
            out[d + 2] = all[o + 2];
            out[d + 3] = all[o + 6] * amount;
            out[d + 4] = all[o + 3];
            out[d + 5] = all[o + 4];
            out[d + 6] = all[o + 5];
        }
        return out;
    }

    static float[] project(int playerIndex, float zoom, int texW, int texH) {
        int n = allCount;
        if (n == 0) return null;
        PlayerCamera cam = IsoCamera.cameras[playerIndex];
        if (cam == null || texW <= 0 || texH <= 0 || zoom <= 0f) return null;
        float left = IsoCamera.getScreenLeft(playerIndex), top = IsoCamera.getScreenTop(playerIndex);
        float sh = IsoCamera.getScreenHeight(playerIndex);
        float tile = (IsoUtils.XToScreen(1f, 0f, 0f, 0) - IsoUtils.XToScreen(0f, 1f, 0f, 0)) / zoom;
        float[] out = new float[n * 8];
        boolean depthWanted = SceneDepth.asked(System.nanoTime());
        for (int i = 0; i < n; i++) {
            int o = i * F;
            float sx = (cam.XToScreenExact(all[o], all[o + 1], all[o + 2], 0) + all[o + 8]) / zoom;
            float sy = (cam.YToScreenExact(all[o], all[o + 1], all[o + 2], 0) + all[o + 9]) / zoom;
            int d = i * 8;
            out[d] = (left + sx) / texW;
            out[d + 1] = (top + sh - sy) / texH;
            out[d + 2] = tile;
            out[d + 3] = all[o + 6] * amount;
            out[d + 4] = all[o + 3];
            out[d + 5] = all[o + 4];
            out[d + 6] = all[o + 5];
            // Scene depth of the bulb: the shader hides the glare when a wall or roof stands in front of it
            out[d + 7] = depthWanted ? SceneDepth.depthOf(playerIndex, all[o], all[o + 1], all[o + 2]) : -1f;
        }
        return out;
    }
}
