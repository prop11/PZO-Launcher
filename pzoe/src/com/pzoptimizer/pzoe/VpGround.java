package com.pzoptimizer.pzoe;

import com.pzoptimizer.ShaderPatchHost;
import com.pzoptimizer.pzoe.vp.VpFrame;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

/**
 * PZOE's ground effects in the 3D camera mod's view, written into its g-buffer after it's filled and before it's lit,
 * so its own lighting shades them: Better Ground Snow (with footprints and tyre ruts), Rain-Soaked Ground (with wet
 * tracks), Morning Frost, Ground Blood, Horde Trails and the rot stains of Flies and Rot.
 *
 * Each pixel's world square comes back from depth; the same world maps the chunk shader reads (trail map, blood map,
 * wear map, the corpse list) are read there. The mod's own snow and blood passes stand down while the matching card
 * is on (VpFrame.SNOW, VpFrame.BLOOD), so there's one of each.
 *
 * Render thread, at the g-buffer point. Card states are read from the committed defines once a second.
 */
final class VpGround implements VpFrame.Pass {
    private static final String VS = "#version 330\nout vec2 uv;\nvoid main() {\n"
        + "    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
        + "    uv = p;\n    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);\n}\n";

    private static final String FS = """
        #version 330
        uniform sampler2D uDepth, uAlbedo, uNormal, uLight, uTrail, uGore, uWear;
        uniform mat4 uInvViewProj;
        uniform vec3 uCam;          // camera square x, y and level
        uniform vec4 uSnow;         // depth 0..3, fresh 0..1, 1 = on, quality
        uniform vec4 uWet;          // wetness 0..1, strength, 1 = on, rain
        uniform vec4 uTrailInfo;    // ring texels, texels a square, 1 = snow marks, 1 = live
        uniform vec4 uGoreInfo;     // band texels, texels a square, bands, 1 = live
        uniform vec4 uGoreLook;     // quality, palette, 0, 0
        uniform vec4 uWearInfo;     // ring squares, strength, 0, 1 = live
        uniform vec4 uFrost;        // frost, melt, strength, 1 = live
        uniform vec4 uRot[64];
        uniform vec4 uRotInfo;      // count, 0, 0, 1 = live
        in vec2 uv;
        layout(location = 0) out vec4 oAlbedo;
        layout(location = 1) out vec4 oNormal;

        const float LEVEL = 2.4494896;
        const float MATERIAL_SNOW = 208.0 / 255.0, MATERIAL_MODEL = 31.0 / 255.0, MATERIAL_WATER = 0.75;
        const float MATERIAL_GLOW = 0.25, ROUGH_STEPS = 29.0;

        vec4 unpackNormal(vec4 t) {
            vec2 e = t.xy * 2.0 - 1.0;
            vec3 n = vec3(e, 1.0 - abs(e.x) - abs(e.y));
            float k = max(-n.z, 0.0);
            n.xy += vec2(n.x >= 0.0 ? -k : k, n.y >= 0.0 ? -k : k);
            return vec4(normalize(n), t.z);
        }
        vec2 wrapOct(vec2 v) {
            return (1.0 - abs(v.yx)) * vec2(v.x >= 0.0 ? 1.0 : -1.0, v.y >= 0.0 ? 1.0 : -1.0);
        }
        vec4 packNormal(vec3 n, float outdoors) {
            n /= max(abs(n.x) + abs(n.y) + abs(n.z), 1.0e-6);
            vec2 e = n.z >= 0.0 ? n.xy : wrapOct(n.xy);
            return vec4(e * 0.5 + 0.5, outdoors, 1.0);
        }
        float roughOf(float code) {
            float c = code * 255.0;
            return c > 0.5 && c < ROUGH_STEPS + 1.5 ? (round(c) - 1.0) / ROUGH_STEPS : 0.8;
        }
        float roughCode(float r) {
            return (1.0 + round(clamp(r, 0.0, 1.0) * ROUGH_STEPS)) / 255.0;
        }
        float hash(vec2 p) {
            vec3 q = fract(vec3(mod(p, 4096.0).xyx) * 0.1031);
            q += dot(q, q.yzx + 33.33);
            return fract((q.x + q.y) * q.z);
        }
        float noise(vec2 p) {
            vec2 i = floor(p), f = fract(p);
            f = f * f * (3.0 - 2.0 * f);
            return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
        }

        // Ground Blood on this pixel (floor of levels 0-3, or a north / west wall face), as the chunk shader draws it
        vec3 blood(vec3 c, vec2 w, float level, vec3 n, inout float rough) {
            float lvl = floor(level + 0.03);
            if (lvl < 0.0 || lvl > 3.5) return c;
            float R = uGoreInfo.x, T = uGoreInfo.y;
            float h = level - lvl;
            float band;
            vec2 t;
            if (h <= 0.06 && n.y > 0.7) {
                band = lvl;
                t = w * T;
            } else if (abs(n.y) < 0.35 && h < 0.98) {
                vec2 f = fract(w);
                if (f.y < 0.12 || f.y > 0.88) {
                    band = 4.0 + lvl * 2.0;
                    t = vec2(w.x * T, (floor(w.y + 0.5) + h) * T);
                } else if (f.x < 0.12 || f.x > 0.88) {
                    band = 5.0 + lvl * 2.0;
                    t = vec2(w.y * T, (floor(w.x + 0.5) + h) * T);
                } else return c;
            } else return c;
            vec4 g = texture(uGore, vec2(t.x / R, (clamp(mod(t.y, R), 0.5, R - 0.5) + band * R) / (uGoreInfo.z * R)));
            if (g.r < 0.03) return c;
            float wall = step(3.5, band);
            float absorbEdge = (1.0 - wall) * (1.0 - smoothstep(0.095, 0.31, g.b));
            float edge = mix(0.30 - 0.06 * absorbEdge, 0.20, wall);
            float m;
            float thick = g.b;
            if (uGoreLook.x >= 2.0) {
                float nz = noise(w * 9.0) * 0.6 + noise(w * 23.0) * 0.4;
                m = smoothstep(edge, edge + 0.06 + absorbEdge * 0.18, g.r + (nz - 0.5) * mix(0.32, 0.18, wall));
                vec2 cw = w * 28.0, ci = floor(cw);
                float hc = hash(ci);
                if (hc > 0.8 && g.r > 0.05 && wall < 0.5) {
                    vec2 dc = cw - ci - vec2(0.25 + 0.5 * fract(hc * 13.1), 0.25 + 0.5 * fract(hc * 7.7));
                    float rr = 0.12 + 0.2 * fract(hc * 29.3);
                    float drop = (1.0 - smoothstep(rr * 0.7, rr, length(dc))) * smoothstep(0.05, 0.22, g.r);
                    if (drop > m) { m = drop; thick = max(thick, 0.35); }
                }
            } else {
                m = smoothstep(edge + 0.02, edge + 0.12 + absorbEdge * 0.15, g.r);
            }
            if (m <= 0.0) return c;
            float fresh = clamp(g.g, 0.0, 1.0);
            vec3 absorb;
            int pal = int(uGoreLook.y + 0.5);
            if (pal == 1) absorb = mix(vec3(4.5, 8.0, 9.0), vec3(3.2, 11.0, 12.0), fresh);
            else if (pal == 2) absorb = mix(vec3(6.0, 3.0, 8.0), vec3(8.0, 1.2, 10.0), fresh);
            else if (pal == 3) absorb = vec3(8.0, 8.5, 9.0);
            else absorb = mix(vec3(3.35, 4.85, 5.6), vec3(1.9, 6.8, 7.4), fresh * (2.0 - fresh));
            float depth = (0.09 + 0.68 * thick) * (0.5 + 0.5 * smoothstep(0.25, 0.9, g.r));
            vec3 b = c * exp(-absorb * depth);
            float rim = m * (1.0 - m) * 4.0;
            b *= 1.0 - 0.18 * (1.0 - fresh) * rim;
            // Fresh thick blood is wet: the lighting gets a glossy surface instead of painted glints
            rough = mix(rough, mix(rough, 0.15, fresh * smoothstep(0.22, 0.6, thick)), m);
            return mix(c, b, m);
        }

        void main() {
            float d = texture(uDepth, uv).r;
            vec4 nraw = texture(uNormal, uv);
            if (d >= 1.0 || nraw.w < 0.5) discard;
            vec4 a = texture(uAlbedo, uv);
            if (abs(a.a - MATERIAL_MODEL) < 0.002 || abs(a.a - MATERIAL_GLOW) < 0.002 || abs(a.a - MATERIAL_WATER) < 0.01) discard;
            vec4 s = uInvViewProj * vec4(uv * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
            s.xyz /= s.w;
            vec2 w = vec2(uCam.x - s.x, uCam.y - s.z);
            float level = uCam.z + s.y / LEVEL;
            vec4 nn = unpackNormal(nraw);
            vec3 n = nn.xyz;
            float outdoors = nn.w;
            float sky = texture(uLight, uv).a;
            float open = max(outdoors, smoothstep(0.2, 0.6, sky));
            float up = smoothstep(0.55, 0.85, n.y);
            vec3 c = a.rgb;
            float rough = roughOf(a.a);
            bool snowMat = abs(a.a - MATERIAL_SNOW) < 0.002;
            float material = a.a;

            if (uGoreInfo.w > 0.5) c = blood(c, w, level, n, rough);

            if (uWearInfo.w > 0.5 && up > 0.0) {
                float wear = texture(uWear, w / uWearInfo.x).r * uWearInfo.y;
                // Trampled ground: grass and soil worn toward bare dirt
                c = mix(c, vec3(0.30, 0.25, 0.19) * (0.8 + 0.4 * noise(w * 3.0)), clamp(wear, 0.0, 1.0) * 0.6 * up * open);
            }

            if (uRotInfo.w > 0.5 && up > 0.0) {
                int count = int(uRotInfo.x + 0.5);
                for (int i = 0; i < 32; i++) {
                    if (i >= count) break;
                    vec4 b = uRot[i * 2], r = uRot[i * 2 + 1];
                    if (abs(floor(level + 0.03) - b.z) > 0.5) continue;
                    float dist = length(w - b.xy);
                    if (dist > b.w) continue;
                    float stain = (1.0 - smoothstep(b.w * 0.45, b.w, dist + (noise(w * 6.0 + r.y) - 0.5) * 0.25)) * r.x;
                    c *= mix(vec3(1.0), vec3(0.55, 0.47, 0.38), stain * 0.65);
                }
            }

            vec4 trail = uTrailInfo.w > 0.5 ? texture(uTrail, w * uTrailInfo.y / uTrailInfo.x) : vec4(0.0);

            if (uWet.z > 0.5) {
                float wet = clamp(uWet.x * uWet.y, 0.0, 1.0) * open * mix(0.35, 1.0, up);
                wet = max(wet, trail.g * up * 0.8);
                c *= 1.0 - 0.32 * wet;
                rough = mix(rough, 0.12, wet * 0.85);
            }

            if (uFrost.w > 0.5 && up > 0.0) {
                float f = uFrost.x * (1.0 - uFrost.y) * uFrost.z * open * up;
                float grain = 0.75 + 0.25 * noise(w * 41.0);
                c = mix(c, vec3(0.80, 0.84, 0.88), clamp(f * 0.6 * grain, 0.0, 0.8));
            }

            if (uSnow.z > 0.5 && uSnow.x > 0.001) {
                float lie = smoothstep(0.35, 0.8, n.y) * open;
                float nz = noise(w * 1.7) * 0.6 + noise(w * 5.3) * 0.4;
                float cover = clamp(uSnow.x * 1.25 - 0.1 + (nz - 0.5) * 0.6 * (1.0 - clamp(uSnow.x - 0.8, 0.0, 1.0)), 0.0, 1.0) * lie;
                if (uTrailInfo.z > 0.5) cover *= 1.0 - 0.55 * trail.r;
                if (uWearInfo.w > 0.5) cover *= 1.0 - 0.5 * clamp(texture(uWear, w / uWearInfo.x).r * uWearInfo.y, 0.0, 1.0);
                vec3 snow = mix(vec3(0.80, 0.83, 0.86), vec3(0.93, 0.95, 0.98), uSnow.y);
                // Pressed snow is greyer where feet and tyres went
                if (uTrailInfo.z > 0.5) snow *= 1.0 - 0.18 * trail.r;
                c = mix(c, snow, cover);
                if (cover > 0.5) { snowMat = true; material = MATERIAL_SNOW; }
            }

            if (!snowMat) material = roughCode(rough);
            oAlbedo = vec4(c, material);
            oNormal = packNormal(n, outdoors);
        }
        """;

    static final VpGround INSTANCE = new VpGround();

    private static int program, vao, fbo, readFbo, albedoCopy, normalCopy, copyW, copyH;
    private static int[] loc;
    private static boolean failed;
    private static long checkedNs;
    private static boolean snowOn, goreOn, wetOn, trailsOn, wearOn, frostOn, rotOn;
    private static int goreQ = 2, gorePalette;
    private static float wetStrength = 1f;
    private static final Matrix4f inv = new Matrix4f();
    private static final FloatBuffer mat = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private static final FloatBuffer rotBuf = ByteBuffer.allocateDirect(64 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();

    private VpGround() {}

    private static boolean on(String define) {
        String v = ShaderPatchHost.fillCommitted("${" + define + "}");
        try {
            return Float.parseFloat(v.trim()) > 0f;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static float num(String define, float fallback) {
        try {
            return Float.parseFloat(ShaderPatchHost.fillCommitted("${" + define + "}").trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static void readCards(long now) {
        if (now - checkedNs < 1_000_000_000L) return;
        checkedNs = now;
        boolean live = ShaderPatchHost.anyLive();
        snowOn = live && on("PZOE_GSNOW");
        goreOn = live && on("PZOE_GORE");
        wetOn = live && on("PZOE_WETWALLS");
        trailsOn = live && on("PZOE_TRAILS");
        wearOn = live && on("PZOE_HORDE_TRAILS");
        frostOn = live && on("PZOE_FROST");
        rotOn = live && on("PZOE_ROT");
        goreQ = (int) num("PZOE_GORE_Q", 2f);
        gorePalette = (int) num("PZOE_GORE_PALETTE", 0f);
        wetStrength = num("PZOE_WET", 1f);
        // The maps are kept up only while something reads them; in the 3D view that's this pass
        if (goreOn) GoreMap.wanted = true;
        if (trailsOn) {
            TrailMap.chunkWanted = true;
            if (snowOn) TrailMap.snowWanted = true;
        }
        if (wearOn) HordeTrails.wanted = true;
        if (frostOn) Frost.wanted = true;
        if (rotOn) CorpseFlies.chunkWanted = true;
        if (snowOn) GroundSnow.shaderReady = true;
    }

    @Override
    public void draw(VpFrame.Cam cam, int point) {
        if (point != VpFrame.GBUFFER) return;
        if (failed || !ViewpointView.own()) {
            VpFrame.replace(0);
            return;
        }
        readCards(System.nanoTime());
        if (!(snowOn || goreOn || wetOn || trailsOn || wearOn || frostOn || rotOn) || cam.albedoTex == 0 || cam.normalTex == 0) {
            VpFrame.replace(0);
            return;
        }
        try {
            render(cam);
            VpFrame.replace((snowOn ? 1 << VpFrame.SNOW : 0) | (goreOn ? 1 << VpFrame.BLOOD : 0));
        } catch (Throwable t) {
            failed = true;
            VpFrame.replace(0);
            com.pzoptimizer.PZOLogger.warn("[PZOE] ground effects in the 3D view unavailable: " + t);
        }
    }

    private static void render(VpFrame.Cam cam) {
        int w = cam.width, h = cam.height;
        if (w <= 0 || h <= 0) return;
        if (program == 0) build();
        if (albedoCopy == 0 || w != copyW || h != copyH) copies(w, h);
        int prevProgram = GlGet.integer(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GlGet.integer(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevDraw = GlGet.integer(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int prevRead = GlGet.integer(GL30.GL_READ_FRAMEBUFFER_BINDING);
        int prevActive = GlGet.integer(GL13.GL_ACTIVE_TEXTURE);
        boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), blend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST), stencil = GL11.glIsEnabled(GL11.GL_STENCIL_TEST);
        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE), depthWrite = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

        // This frame's albedo and normals, to read while writing the originals
        copy(cam.albedoTex, albedoCopy, w, h);
        copy(cam.normalTex, normalCopy, w, h);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, cam.albedoTex, 0);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT1, GL11.GL_TEXTURE_2D, cam.normalTex, 0);
        GL20.glDrawBuffers(new int[] {GL30.GL_COLOR_ATTACHMENT0, GL30.GL_COLOR_ATTACHMENT1});
        GL11.glViewport(0, 0, w, h);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glDisable(GL11.GL_STENCIL_TEST);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDepthMask(false);
        GL11.glColorMask(true, true, true, true);
        GL20.glUseProgram(program);

        bind(0, loc[0], cam.depthTex);
        bind(1, loc[1], albedoCopy);
        bind(2, loc[2], normalCopy);
        bind(3, loc[3], cam.lightTex);
        cam.viewProj.invert(inv);
        mat.clear();
        inv.get(mat);
        GL20.glUniformMatrix4fv(loc[7], false, mat);
        GL20.glUniform3f(loc[8], (float) cam.camX, (float) cam.camY, (float) cam.camZ);
        GL20.glUniform4f(loc[9], snowOn && GroundSnow.active() ? GroundSnow.depth : 0f, GroundSnow.fresh, snowOn ? 1f : 0f, 2f);
        GL20.glUniform4f(loc[10], PixelLight.wetness, wetStrength, wetOn ? 1f : 0f, PixelLight.rainIntensity);
        int tt = trailsOn ? TrailMap.texture() : 0, tr = TrailMap.ringTexels();
        bind(4, loc[4], tt);
        GL20.glUniform4f(loc[11], Math.max(1, tr), TrailMap.TEXELS_PER_SQUARE, snowOn ? 1f : 0f, tt != 0 && tr > 0 ? 1f : 0f);
        int gt = goreOn ? GoreMap.texture() : 0, gr = GoreMap.ringTexels();
        bind(5, loc[5], gt);
        GL20.glUniform4f(loc[12], Math.max(1, gr), Math.max(1, GoreMap.texelsPerSquare()), GoreMap.BANDS, gt != 0 && gr > 0 ? 1f : 0f);
        GL20.glUniform4f(loc[13], goreQ, gorePalette, 0f, 0f);
        if (wearOn) {
            HordeTrails.bind(loc[6], loc[14], true);
        } else {
            GL20.glUniform4f(loc[14], 1f, 0f, 0f, 0f);
        }
        GL20.glUniform4f(loc[15], Frost.frost, Frost.melt, Frost.amount, frostOn && Frost.frost > 0.01f ? 1f : 0f);
        float[] rot = rotOn ? CorpseFlies.stains() : null;
        int rn = rot == null ? 0 : Math.min(32, rot.length / 8);
        if (rn > 0) {
            rotBuf.clear();
            rotBuf.put(rot, 0, rn * 8).flip();
            GL20.glUniform4fv(loc[16], rotBuf);
        }
        GL20.glUniform4f(loc[17], rn, 0f, 0f, rn > 0 ? 1f : 0f);

        GL30.glBindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);

        for (int i = 5; i >= 0; i--) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        }
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + HordeTrails.UNIT);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        GL30.glBindVertexArray(prevVao);
        GL13.glActiveTexture(prevActive);
        GL20.glUseProgram(prevProgram);
        GL11.glDepthMask(depthWrite);
        set(GL11.GL_DEPTH_TEST, depthTest);
        set(GL11.GL_BLEND, blend);
        set(GL11.GL_SCISSOR_TEST, scissor);
        set(GL11.GL_STENCIL_TEST, stencil);
        set(GL11.GL_CULL_FACE, cull);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
    }

    private static void set(int cap, boolean on) {
        if (on) GL11.glEnable(cap);
        else GL11.glDisable(cap);
    }

    private static void bind(int unit, int location, int texture) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        if (location >= 0) GL20.glUniform1i(location, unit);
    }

    private static void copy(int from, int to, int w, int h) {
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFbo);
        GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, from, 0);
        GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, to, 0);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT1, GL11.GL_TEXTURE_2D, 0, 0);
        GL20.glDrawBuffers(new int[] {GL30.GL_COLOR_ATTACHMENT0});
        GL30.glBlitFramebuffer(0, 0, w, h, 0, 0, w, h, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_NEAREST);
    }

    private static void build() {
        program = PzoeShaders.program(VS, FS, "PZOE 3D view ground");
        if (program == 0) throw new IllegalStateException("program did not build");
        String[] names = {"uDepth", "uAlbedo", "uNormal", "uLight", "uTrail", "uGore", "uWear", "uInvViewProj", "uCam",
            "uSnow", "uWet", "uTrailInfo", "uGoreInfo", "uGoreLook", "uWearInfo", "uFrost", "uRot", "uRotInfo"};
        loc = new int[names.length];
        for (int i = 0; i < names.length; i++) loc[i] = GL20.glGetUniformLocation(program, names[i]);
        vao = GL30.glGenVertexArrays();
        fbo = GL30.glGenFramebuffers();
        readFbo = GL30.glGenFramebuffers();
    }

    private static void copies(int w, int h) {
        if (albedoCopy != 0) {
            GL11.glDeleteTextures(albedoCopy);
            GL11.glDeleteTextures(normalCopy);
        }
        albedoCopy = texture(GL11.GL_RGBA8, GL11.GL_UNSIGNED_BYTE, w, h);
        normalCopy = texture(GL11.GL_RGB10_A2, org.lwjgl.opengl.GL12.GL_UNSIGNED_INT_2_10_10_10_REV, w, h);
        copyW = w;
        copyH = h;
    }

    private static int texture(int internal, int type, int w, int h) {
        int prev = GlGet.integer(GL11.GL_TEXTURE_BINDING_2D);
        int t = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, t);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, internal, w, h, 0, GL11.GL_RGBA, type, (ByteBuffer) null);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prev);
        return t;
    }
}
