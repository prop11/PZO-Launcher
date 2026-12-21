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
 * PZOE's lamp effects in the 3D camera mod's view, on its lit image right after its lighting (its after-opaque point,
 * HDR target bound): Flickering Lights (fires, failing mains lights, generators starting and running low, the
 * blackout wave) and Light Colours as one multiply, the way the chunk shader changes the light map; Muzzle Flashes and
 * Explosions as light added on the surface colour. The mod's own muzzle flash light stands down while bursts draw.
 *
 * The mod bakes its lamps, so their light can't flicker or change colour at the source; changing the lit picture
 * near each lamp is what the iso view does too. Bursts have no wall test here yet.
 */
final class VpLight implements VpFrame.Pass {
    private static final String VS = "#version 330\nout vec2 uv;\nvoid main() {\n"
        + "    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
        + "    uv = p;\n    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);\n}\n";

    private static final String FS = """
        #version 330
        uniform sampler2D uDepth, uAlbedo, uNormal, uLight;
        uniform mat4 uInvViewProj;
        uniform vec3 uCam;
        uniform int uMode;              // 0 = multiply (flicker, colours), 1 = add (bursts)
        uniform vec4 uFlicker[32];
        uniform vec4 uFlickerInfo;      // count, clock, darkness, amount
        uniform vec4 uTint[32];
        uniform vec4 uTintInfo;         // count, darkness, strength, 1 = live
        uniform vec4 uBurst[32];
        uniform vec4 uBurstInfo;        // count, gain, 0, 1 = live
        in vec2 uv;
        out vec4 o;

        const float LEVEL = 2.4494896;

        float hash11(float n) {
            float a = fract(n * 0.1031);
            a *= a + 33.33;
            a *= a + a;
            return fract(a);
        }
        vec3 unpackNormal(vec4 t) {
            vec2 e = t.xy * 2.0 - 1.0;
            vec3 n = vec3(e, 1.0 - abs(e.x) - abs(e.y));
            float k = max(-n.z, 0.0);
            n.xy += vec2(n.x >= 0.0 ? -k : k, n.y >= 0.0 ? -k : k);
            return normalize(n);
        }

        void main() {
            float d = texture(uDepth, uv).r;
            vec4 nraw = texture(uNormal, uv);
            if (d >= 1.0 || nraw.w < 0.5) { o = uMode == 0 ? vec4(1.0) : vec4(0.0); return; }
            vec4 s = uInvViewProj * vec4(uv * 2.0 - 1.0, d * 2.0 - 1.0, 1.0);
            s.xyz /= s.w;
            vec3 wp = vec3(uCam.x - s.x, uCam.y - s.z, uCam.z + s.y / LEVEL);
            float outdoors = nraw.z;
            if (uMode == 0) {
                vec3 m = vec3(1.0);
                float t = uFlickerInfo.y;
                int n = int(uFlickerInfo.x + 0.5);
                float f = 1.0, warmth = 0.0;
                for (int i = 0; i < 16; i++) {
                    if (i >= n) break;
                    vec4 a = uFlicker[2 * i];
                    if (abs(wp.z - a.z - 0.5) > 1.0) continue;
                    vec2 dd = wp.xy - a.xy;
                    float r2 = dot(dd, dd);
                    if (r2 >= a.w * a.w) continue;
                    vec4 b = uFlicker[2 * i + 1];
                    float fall = 1.0 - sqrt(r2) / a.w;
                    fall *= fall;
                    if (b.x < 0.5) {
                        float w = 0.625 * sin(t * 9.0 + b.y) + 0.375 * sin(t * 17.3 + b.y * 2.0);
                        f *= 1.0 + w * b.z * fall * uFlickerInfo.w;
                    } else if (b.x >= 3.5) {
                        float gone = step(0.999, b.z);
                        float stutter = step(0.4, hash11(floor(t * 14.0) + b.y));
                        float off = max(gone, b.z * (0.3 + 0.7 * stutter));
                        f *= 1.0 - clamp(off * (0.25 + 0.75 * fall), 0.0, 0.92);
                    } else if (b.x >= 2.0) {
                        float stage = b.z, fixture = clamp(b.x - 2.0, 0.0, 1.0), sag;
                        if (stage > 0.0) {
                            float stutter = step(0.45, hash11(floor(t * 11.0) + b.y));
                            sag = mix(stage * (0.35 + 0.58 * stutter), stage * stage * 0.82, fixture);
                            warmth += fixture * stage * fall * 0.32;
                        } else {
                            float miss = step(0.79, hash11(floor(t * 6.0) + b.y));
                            sag = -stage * (0.08 + 0.49 * miss);
                        }
                        f *= 1.0 - clamp(sag * uFlickerInfo.w * (0.25 + 0.75 * fall), 0.0, 0.9);
                    } else {
                        float spell = step(0.66, hash11(floor(t * 0.5) + b.y * 7.0));
                        float drop = spell * step(0.5, hash11(floor(t * 9.0) + b.y * 13.0));
                        f *= 1.0 - drop * min(b.z * uFlickerInfo.w, 1.0) * fall;
                    }
                }
                float visible = mix(1.0, uFlickerInfo.z, outdoors);
                m *= mix(1.0, f, visible);
                m *= mix(vec3(1.0), vec3(1.04, 0.87, 0.69), clamp(warmth * visible, 0.0, 0.6));

                if (uTintInfo.w > 0.5) {
                    float lit = smoothstep(0.06, 0.45, dot(texture(uLight, uv).rgb, vec3(0.2126, 0.7152, 0.0722)));
                    int tn = int(uTintInfo.x + 0.5);
                    vec3 tint = vec3(0.0);
                    float weight = 0.0;
                    for (int i = 0; i < 16; i++) {
                        if (i >= tn || lit <= 0.0) break;
                        vec4 a = uTint[2 * i], b = uTint[2 * i + 1];
                        float level = floor(b.w);
                        if (abs(wp.z - level - 0.5) > 1.0) continue;
                        float w;
                        if (fract(b.w) > 0.6) {
                            if (outdoors > 0.5) continue;
                            vec2 dd = wp.xy - a.xy;
                            float r2 = dot(dd, dd);
                            if (r2 >= a.z * a.z) continue;
                            w = 1.0 - sqrt(r2) / a.z;
                            w *= w * 3.0;
                        } else if (fract(b.w) > 0.25) {
                            if (outdoors < 0.5) continue;
                            vec2 dd = wp.xy - a.xy;
                            float r2 = dot(dd, dd);
                            if (r2 >= a.z * a.z) continue;
                            w = 1.0 - sqrt(r2) / a.z;
                            w *= w * uTintInfo.y;
                        } else {
                            if (outdoors > 0.5) continue;
                            vec2 e = min(wp.xy - a.xy, a.zw - wp.xy);
                            float edge = min(e.x, e.y);
                            if (edge < -0.3) continue;
                            w = smoothstep(-0.3, 0.4, edge);
                        }
                        tint += b.rgb * w;
                        weight += w;
                    }
                    if (weight > 0.001) m *= mix(vec3(1.0), tint / weight, min(weight, 1.0) * lit * uTintInfo.z);
                }
                o = vec4(m, 1.0);
            } else {
                vec3 n = unpackNormal(nraw);
                vec3 albedo = texture(uAlbedo, uv).rgb;
                vec3 add = vec3(0.0);
                int bn = int(uBurstInfo.x + 0.5);
                for (int i = 0; i < 16; i++) {
                    if (i >= bn) break;
                    vec4 src = uBurst[2 * i], light = uBurst[2 * i + 1];
                    vec3 dw = src.xyz - wp;
                    // Scene space: x and z run against world x and y, levels are LEVEL tall
                    vec3 ds = vec3(-dw.x, dw.z * LEVEL, -dw.y);
                    float r2 = dot(ds, ds);
                    if (r2 >= src.w * src.w) continue;
                    float facing = clamp(0.25 + 0.75 * dot(n, ds * inversesqrt(max(r2, 0.001))), 0.0, 1.0);
                    float q = r2 / (src.w * src.w);
                    float window = 1.0 - q * q;
                    add += light.rgb * (1.5 * window * window / (1.5 + r2)) * facing;
                }
                o = vec4(albedo * add * uBurstInfo.y, 1.0);
            }
        }
        """;

    static final VpLight INSTANCE = new VpLight();
    // The iso flash is tuned on the game's light map; the mod's lit image is linear and brighter
    private static final float BURST_GAIN = 2.0f;

    private static int program, vao;
    private static int[] loc;
    private static boolean failed;
    private static long checkedNs;
    private static boolean flickerOn, tintOn, burstsOn;
    private static final Matrix4f inv = new Matrix4f();
    private static final FloatBuffer mat = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private static final FloatBuffer arr = ByteBuffer.allocateDirect(32 * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();

    private VpLight() {}

    private static boolean on(String define) {
        try {
            return Float.parseFloat(ShaderPatchHost.fillCommitted("${" + define + "}").trim()) > 0f;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void readCards(long now) {
        if (now - checkedNs < 1_000_000_000L) return;
        checkedNs = now;
        boolean live = ShaderPatchHost.anyLive();
        flickerOn = live && ShaderPatchHost.liveTextContains("PZOFlicker[");
        tintOn = live && on("PZOE_LIGHT_COLOURS");
        burstsOn = live && on("PZOE_BURSTS");
        // The lists are only gathered while something draws them; in the 3D view that's this pass
        if (flickerOn) FlickerLights.wanted = true;
        if (tintOn) LightColours.wanted = true;
        if (burstsOn) FlashLights.wanted = true;
    }

    @Override
    public void draw(VpFrame.Cam cam, int point) {
        if (point != VpFrame.AFTER_OPAQUE) return;
        if (failed || !GlSupport.modern() || !ViewpointView.own()) {
            VpFrame.replace(VpFrame.LAMPS, 0);
            return;
        }
        readCards(System.nanoTime());
        float[] flicker = flickerOn ? FlickerLights.list() : null;
        float[] tint = tintOn ? LightColours.list() : null;
        float[] bursts = burstsOn ? FlashLights.list() : null;
        VpFrame.replace(VpFrame.LAMPS, burstsOn ? VpFrame.LAMPS : 0);
        int fn = flicker == null ? 0 : Math.min(16, flicker.length / 8);
        int tn = tint == null ? 0 : Math.min(16, tint.length / 8);
        int bn = bursts == null ? 0 : Math.min(16, bursts.length / 8);
        if (fn + tn + bn == 0 || cam.albedoTex == 0) return;
        try {
            render(cam, flicker, fn, tint, tn, bursts, bn);
        } catch (Throwable t) {
            failed = true;
            VpFrame.replace(VpFrame.LAMPS, 0);
            com.pzoptimizer.PZOLogger.warn("[PZOE] lamp effects in the 3D view unavailable: " + t);
        }
    }

    private static void render(VpFrame.Cam cam, float[] flicker, int fn, float[] tint, int tn, float[] bursts, int bn) {
        if (program == 0) {
            program = PzoeShaders.program(VS, FS, "PZOE 3D view lamps");
            if (program == 0) throw new IllegalStateException("program did not build");
            String[] names = {"uDepth", "uAlbedo", "uNormal", "uLight", "uInvViewProj", "uCam", "uMode", "uFlicker",
                "uFlickerInfo", "uTint", "uTintInfo", "uBurst", "uBurstInfo"};
            loc = new int[names.length];
            for (int i = 0; i < names.length; i++) loc[i] = GL20.glGetUniformLocation(program, names[i]);
            vao = GL30.glGenVertexArrays();
        }
        int prevProgram = GlGet.integer(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GlGet.integer(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevActive = GlGet.integer(GL13.GL_ACTIVE_TEXTURE);
        boolean depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), blend = GL11.glIsEnabled(GL11.GL_BLEND);
        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE), depthWrite = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int srcRgb = GlGet.integer(GL14_BLEND_SRC_RGB), dstRgb = GlGet.integer(GL14_BLEND_DST_RGB);
        int srcA = GlGet.integer(GL14_BLEND_SRC_ALPHA), dstA = GlGet.integer(GL14_BLEND_DST_ALPHA);

        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDepthMask(false);
        GL11.glEnable(GL11.GL_BLEND);
        GL20.glUseProgram(program);
        bind(0, loc[0], cam.depthTex);
        bind(1, loc[1], cam.albedoTex);
        bind(2, loc[2], cam.normalTex);
        bind(3, loc[3], cam.lightTex);
        cam.viewProj.invert(inv);
        mat.clear();
        inv.get(mat);
        GL20.glUniformMatrix4fv(loc[4], false, mat);
        GL20.glUniform3f(loc[5], (float) cam.camX, (float) cam.camY, (float) cam.camZ);
        GL30.glBindVertexArray(vao);

        if (fn + tn > 0) {
            if (fn > 0) upload(loc[7], flicker, fn);
            GL20.glUniform4f(loc[8], fn, ScreenPass.effectClock(), FlickerLights.darkness(), PixelLight.tune[11]);
            if (tn > 0) upload(loc[9], tint, tn);
            GL20.glUniform4f(loc[10], tn, LightColours.darkness(), LightColours.amount, tn > 0 ? 1f : 0f);
            GL20.glUniform1i(loc[6], 0);
            org.lwjgl.opengl.GL14.glBlendFuncSeparate(GL11.GL_DST_COLOR, GL11.GL_ZERO, GL11.GL_ZERO, GL11.GL_ONE);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }
        if (bn > 0) {
            upload(loc[11], bursts, bn);
            GL20.glUniform4f(loc[12], bn, BURST_GAIN, 0f, 1f);
            GL20.glUniform1i(loc[6], 1);
            org.lwjgl.opengl.GL14.glBlendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }

        for (int i = 3; i >= 0; i--) {
            GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        }
        GL30.glBindVertexArray(prevVao);
        GL13.glActiveTexture(prevActive);
        GL20.glUseProgram(prevProgram);
        org.lwjgl.opengl.GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcA, dstA);
        if (!blend) GL11.glDisable(GL11.GL_BLEND);
        if (depthTest) GL11.glEnable(GL11.GL_DEPTH_TEST);
        if (cull) GL11.glEnable(GL11.GL_CULL_FACE);
        GL11.glDepthMask(depthWrite);
    }

    private static final int GL14_BLEND_SRC_RGB = 0x80C9, GL14_BLEND_DST_RGB = 0x80C8, GL14_BLEND_SRC_ALPHA = 0x80CB,
        GL14_BLEND_DST_ALPHA = 0x80CA;

    private static void upload(int location, float[] d, int n) {
        if (location < 0) return;
        arr.clear();
        arr.put(d, 0, n * 8).flip();
        GL20.glUniform4fv(location, arr);
    }

    private static void bind(int unit, int location, int texture) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, texture);
        if (location >= 0) GL20.glUniform1i(location, unit);
    }
}
