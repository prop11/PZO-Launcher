package com.pzoptimizer.pzoe;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import org.lwjgl.opengl.GL20;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoLightSource;
import zombie.iso.IsoRoomLight;
import zombie.iso.IsoWorld;
import zombie.iso.LightingJNI;

/**
 * Nearby analytic point and cone lights for High/Ultra Per-Pixel Lighting.
 *
 * Game thread gathers up to MAX_GATHER active lights (torches, headlights, lamps, campfires, room ceiling bulbs)
 * around local players. Render thread culls them per chunk and uploads the closest 4 (High) or 8 (Ultra) as
 * PZODynLight[24] (3 vec4 per light: pos+radius, aim+coneDot, rgb+kind) and PZODynLightInfo (count, shadowSteps,
 * nightFactor, live).
 */
final class DynamicLights {

    static final int MAX_SHADER = 8, MAX_GATHER = 16, FLOATS = 12;
    private static final float RANGE_SQ = 34f * 34f;
    private static final float TORCH_G = 0.8235294f, TORCH_B = 0.7058824f;

    static volatile boolean wanted;

    // Main thread scratch
    private static final ArrayList<IsoGameCharacter.TorchInfo> torches = new ArrayList<>();
    private static final float[] best = new float[MAX_GATHER * (FLOATS + 1)];
    private static float[] last = {0f};
    private static volatile float[] published = {0f};
    private static volatile float nightFactor;

    // Render thread upload cache
    private static long sentOrder = -1;
    private static float[] sentSnapshot;
    private static final float[] sentInfo = new float[4];
    private static final FloatBuffer buf = ByteBuffer.allocateDirect(MAX_SHADER * FLOATS * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private static final int[] pickIdx = new int[MAX_SHADER];
    private static final float[] pickDist = new float[MAX_SHADER];

    private DynamicLights() {}

    /** Main thread, once a frame (PixelLight.globalFrame). */
    static void frame(float dayLight, boolean active) {
        if (!wanted || !active) {
            if (last.length > 1) publish(new float[] {0f});
            return;
        }
        nightFactor = Math.max(0f, Math.min(1f, 1f - dayLight * 1.25f));
        IsoCell cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null) return;
        IsoPlayer[] players = IsoPlayer.players;
        int n = 0;

        try {
            torches.clear();
            LightingJNI.getTorches(torches);
            for (int i = 0, size = torches.size(); i < size; i++) {
                IsoGameCharacter.TorchInfo t = torches.get(i);
                if (t == null || t.strength <= 0.02f || t.dist <= 0.5f) continue;
                float d = distSq(t.x, t.y, players);
                if (d < 0f) continue;
                boolean handheld = t.r == 1f && t.g == TORCH_G && t.b == TORCH_B;
                float height = handheld ? 0.48f : 0.24f;
                float k = Math.min(1.5f, t.strength);
                if (!handheld && t.r > t.g * 1.6f) k *= 0.4f;
                float reach = Math.min(Math.max(t.dist, 2.5f), 26f);
                if (t.cone) {
                    float ax = t.angleX, ay = t.angleY, al = (float) Math.sqrt(ax * ax + ay * ay);
                    if (al < 1e-4f) continue;
                    float tilt = handheld ? -0.22f : -0.08f;
                    float dl = (float) Math.sqrt(1f + tilt * tilt);
                    // Prioritise active cones (player flashlight and vehicle headlights) over distant room bulbs.
                    n = offer(n, d * 0.35f, t.x, t.y, t.z + height, reach,
                        ax / al / dl, ay / al / dl, tilt / dl, Math.max(0.55f, Math.min(0.985f, t.dot)),
                        t.r * k, t.g * k, t.b * k, 1f);
                } else {
                    n = offer(n, d * 0.5f, t.x, t.y, t.z + height, Math.min(reach, 18f),
                        0f, 0f, 0f, -2f, t.r * k, t.g * k, t.b * k, 0f);
                }
            }

            java.util.Stack<IsoLightSource> lamps = cell.getLamppostPositions();
            if (lamps != null) {
                for (int i = 0, size = lamps.size(); i < size; i++) {
                    IsoLightSource l = lamps.get(i);
                    if (l == null || !l.isActive() || l.getRadius() < 2) continue;
                    if (l.r + l.g + l.b < 0.05f) continue;
                    float lx = l.getX() + 0.5f, ly = l.getY() + 0.5f;
                    float d = distSq(lx, ly, players);
                    if (d < 0f) continue;
                    IsoGridSquare sq = cell.getGridSquare(l.getX(), l.getY(), l.getZ());
                    boolean outdoors = sq != null && sq.getRoom() == null;
                    boolean fire = !l.isHydroPowered() && l.r > l.b * 1.45f;
                    float height = fire ? 0.22f : (outdoors && l.isHydroPowered() && l.getRadius() >= 5 ? 1.35f : 0.60f);
                    float kind = fire ? 2f : 0f;
                    float reach = Math.min(Math.max(l.getRadius(), 2.5f), 22f);
                    n = offer(n, d, lx, ly, l.getZ() + height, reach,
                        0f, 0f, 0f, -2f, l.r, l.g, l.b, kind);
                }
            }

            ArrayList<IsoRoomLight> rooms = cell.roomLights;
            if (rooms != null) {
                for (int i = 0, size = rooms.size(); i < size; i++) {
                    IsoRoomLight l = rooms.get(i);
                    if (l == null || !l.active || l.r + l.g + l.b < 0.05f) continue;
                    float cx = l.x + l.width * 0.5f, cy = l.y + l.height * 0.5f;
                    float d = distSq(cx, cy, players);
                    if (d < 0f) continue;
                    float reach = Math.min(Math.max(Math.max(l.width, l.height) * 0.72f + 2.5f, 4f), 18f);
                    n = offer(n, d, cx, cy, l.z + 0.92f, reach,
                        0f, 0f, 0f, -2f, l.r, l.g, l.b, 0f);
                }
            }
        } catch (Throwable ignored) {
        }

        boolean same = last.length == 1 + n * FLOATS;
        for (int i = 0; same && i < n; i++) {
            for (int j = 0; j < FLOATS; j++) {
                if (best[i * (FLOATS + 1) + j] != last[1 + i * FLOATS + j]) {
                    same = false;
                    break;
                }
            }
        }
        if (same) return;
        float[] out = new float[1 + n * FLOATS];
        out[0] = n;
        for (int i = 0; i < n; i++) System.arraycopy(best, i * (FLOATS + 1), out, 1 + i * FLOATS, FLOATS);
        publish(out);
    }

    private static void publish(float[] out) {
        last = out;
        published = out;
    }

    private static float distSq(float x, float y, IsoPlayer[] players) {
        float bestD = -1f;
        for (IsoPlayer p : players) {
            if (p == null) continue;
            float dx = p.getX() - x, dy = p.getY() - y, d = dx * dx + dy * dy;
            if (d < RANGE_SQ && (bestD < 0f || d < bestD)) bestD = d;
        }
        return bestD;
    }

    private static int offer(int n, float score, float x, float y, float z, float reach,
            float dx, float dy, float dz, float coneDot, float r, float g, float b, float kind) {
        int at;
        if (n < MAX_GATHER) {
            at = n++;
        } else {
            at = -1;
            float worst = score;
            for (int i = 0; i < MAX_GATHER; i++) {
                float s = best[i * (FLOATS + 1) + FLOATS];
                if (s > worst) {
                    worst = s;
                    at = i;
                }
            }
            if (at < 0) return n;
        }
        int o = at * (FLOATS + 1);
        best[o] = x;
        best[o + 1] = y;
        best[o + 2] = z;
        best[o + 3] = reach;
        best[o + 4] = dx;
        best[o + 5] = dy;
        best[o + 6] = dz;
        best[o + 7] = coneDot;
        best[o + 8] = r;
        best[o + 9] = g;
        best[o + 10] = b;
        best[o + 11] = kind;
        best[o + FLOATS] = score;
        return n;
    }

    static void invalidate() {
        sentOrder = -1;
        sentSnapshot = null;
        java.util.Arrays.fill(sentInfo, Float.NaN);
    }

    /** Render thread, per chunk draw: upload the closest lights overlapping this chunk. */
    static void upload(int locLights, int locInfo, boolean active, int quality, float ox, float oy, float minLevel, float topLevel) {
        if (locLights < 0 || locInfo < 0) return;
        if (!active || quality < 3) {
            sendInfo(locInfo, 0f, 0f, 0f, 0f);
            return;
        }
        float[] snap = published;
        int n = (int) snap[0];
        int cap = quality >= 4 ? MAX_SHADER : 4;
        float shadowSteps = quality >= 4 ? 6f : 0f;
        float cx = ox + 4f, cy = oy + 4f;
        int picked = 0;
        for (int i = 0; i < n; i++) {
            int o = 1 + i * FLOATS;
            float lx = snap[o], ly = snap[o + 1], lz = snap[o + 2], r = snap[o + 3];
            if (lx + r < ox - 0.5f || ly + r < oy - 0.5f || lx - r > ox + 8.5f || ly - r > oy + 8.5f) continue;
            if (lz < minLevel - 1.2f || lz > topLevel + 2.2f) continue;
            float dx = lx - cx, dy = ly - cy;
            float score = dx * dx + dy * dy;
            if (snap[o + 11] > 0.5f && snap[o + 11] < 1.5f) score *= 0.35f;
            if (picked < cap) {
                pickIdx[picked] = i;
                pickDist[picked] = score;
                picked++;
            } else {
                int worst = -1;
                float worstScore = score;
                for (int j = 0; j < cap; j++) {
                    if (pickDist[j] > worstScore) {
                        worstScore = pickDist[j];
                        worst = j;
                    }
                }
                if (worst >= 0) {
                    pickIdx[worst] = i;
                    pickDist[worst] = score;
                }
            }
        }
        // Keep nearest lights first so Ultra's per-light depth shadows run on the closest sources.
        for (int i = 1; i < picked; i++) {
            int idx = pickIdx[i];
            float dist = pickDist[i];
            int j = i - 1;
            while (j >= 0 && pickDist[j] > dist) {
                pickIdx[j + 1] = pickIdx[j];
                pickDist[j + 1] = pickDist[j];
                j--;
            }
            pickIdx[j + 1] = idx;
            pickDist[j + 1] = dist;
        }
        long order = 0;
        for (int i = 0; i < picked; i++) order = (order << 5) | (pickIdx[i] + 1);
        // Ultra shadows only the first three lights. The same set in a different order must be uploaded again.
        if (order != sentOrder || snap != sentSnapshot) {
            if (picked > 0) {
                buf.clear();
                for (int i = 0; i < picked; i++) buf.put(snap, 1 + pickIdx[i] * FLOATS, FLOATS);
                buf.flip();
                GL20.glUniform4fv(locLights, buf);
            }
            sentOrder = order;
            sentSnapshot = snap;
        }
        sendInfo(locInfo, picked, shadowSteps, nightFactor, 1f);
    }

    private static void sendInfo(int locInfo, float count, float steps, float night, float live) {
        if (sentInfo[0] == count && sentInfo[1] == steps && sentInfo[2] == night && sentInfo[3] == live) return;
        sentInfo[0] = count;
        sentInfo[1] = steps;
        sentInfo[2] = night;
        sentInfo[3] = live;
        GL20.glUniform4f(locInfo, count, steps, night, live);
    }
}
