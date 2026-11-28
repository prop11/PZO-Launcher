package com.pzoptimizer.pzoe.vp;

import com.pzoptimizer.PZOLogger;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.concurrent.CopyOnWriteArrayList;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * The 3D camera mod's 3D frame as PZOE sees it. Its renderer calls in at its own draw points (patched in by VpHooks, so this
 * only ever runs with the 3D camera mod loaded); the camera is kept from the last one, which comes after the whole 3D frame
 * and before the game's screen pass, so the screen pass can place things with this very frame's camera.
 *
 * Scene space: x = -(worldX - camX), y = (level - camLevel) * LEVEL + relief, z = -(worldY - camY). One square is one
 * unit across, one level LEVEL units up.
 *
 * Render thread only.
 */
public final class VpFrame {
    public static final int AFTER_OPAQUE = 0, AFTER_TRANSLUCENT = 1, AFTER_WEATHER = 2, BEFORE_POST = 3, FINAL = 4,
        GBUFFER = 5;
    public static final float LEVEL = 2.4494896f;
    // The mod's own passes PZOE stands in for while the matching card is on: bits for replace() / skip()
    public static final int SNOW = 0, BLOOD = 1, PUDDLES = 2, BURSTS = 3;
    public static final int GROUND = (1 << SNOW) | (1 << BLOOD) | (1 << PUDDLES), LAMPS = 1 << BURSTS;
    // The 3D camera mod's near and far planes (FrameFill sets the projection with these)
    public static final float NEAR = 0.05f, FAR = 400f;

    /** Something drawn into the 3D camera mod's frame at one of its points. */
    public interface Pass {
        void draw(Cam cam, int point);
    }

    private static final CopyOnWriteArrayList<Pass> passes = new CopyOnWriteArrayList<>();

    public static void add(Pass p) {
        if (!passes.contains(p)) passes.add(p);
    }

    /** The camera of one drawn frame. */
    public static final class Cam {
        public final Matrix4f viewProj = new Matrix4f();
        public final Matrix4f projection = new Matrix4f();
        public double camX, camY, camZ;
        public float eyeX, eyeY, eyeZ;
        public final int[] viewport = new int[4];
        public int outputFbo, depthTex, albedoTex, normalTex, lightTex, width, height;
        public long frame;
        Object relief;
        private final Vector4f clip = new Vector4f();

        /** Scene y of a world level at x, y (relief included). */
        public float sceneY(float wx, float wy, float level) {
            return (float) ((level - camZ) * LEVEL) + lift(this, wx, wy);
        }

        /**
         * A world point in the image the screen pass reads (texW x texH, v up, as the iso projections give it): u, v,
         * view depth in scene units, and the size of one scene unit there in that image's pixels. False when it's
         * behind the camera.
         */
        public boolean place(float wx, float wy, float level, int texW, int texH, float[] out) {
            float sx = (float) -(wx - camX), sz = (float) -(wy - camY);
            viewProj.transform(sx, sceneY(wx, wy, level), sz, 1f, clip);
            if (clip.w < NEAR) return false;
            float nx = clip.x / clip.w, ny = clip.y / clip.w;
            out[0] = (viewport[0] + (nx * 0.5f + 0.5f) * viewport[2]) / texW;
            out[1] = (viewport[1] + (ny * 0.5f + 0.5f) * viewport[3]) / texH;
            out[2] = clip.w;
            out[3] = projection.m11() * viewport[3] * 0.5f / clip.w;
            return true;
        }
    }

    private static final Cam cam = new Cam();
    private static volatile boolean live;
    private static long frames;
    private static boolean failed;

    // FrameContext / SceneData / Targets members, looked up on the first frame
    private static Field fView, fScene, fWidth, fHeight, fEyeX, fEyeY, fEyeZ, fViewport, fOutput;
    private static Field fProjection, fOriginX, fOriginY, fOriginZ, fRelief, fTargets, fDepth, fAlbedo, fNormal, fLight;
    private static MethodHandle hLift;

    private VpFrame() {}

    private static volatile int replaced;

    /** Which of the mod's passes stand down from the next frame on: the bits in mask set as in bits (each PZOE pass
     * owns its own bits, so one pass handing its features back leaves the others alone). */
    public static synchronized void replace(int mask, int bits) {
        replaced = (replaced & ~mask) | (bits & mask);
    }

    /** Asked at the head of the mod's own pass (patched in by VpHooks): true = PZOE draws this, skip it. */
    public static boolean skip(int feature) {
        return !failed && (replaced & (1 << feature)) != 0;
    }

    /** The last drawn frame's camera, or null before the first or after an error. */
    public static Cam cam() {
        return live && !failed ? cam : null;
    }

    /** Called by the 3D camera mod's renderer at each of its draw points (ctx = its FrameContext). */
    public static void at(Object ctx, int point) {
        if (failed || ctx == null) return;
        try {
            if (point == FINAL || point == GBUFFER) capture(ctx);
            if (passes.isEmpty() || !live) return;
            for (Pass p : passes) {
                try {
                    p.draw(cam, point);
                } catch (Throwable t) {
                    passes.remove(p);
                    // Whatever it stood in for goes back to the mod
                    replaced = 0;
                    PZOLogger.warn("[PZOE] Viewpoint pass " + p.getClass().getSimpleName() + " stopped: " + t);
                }
            }
        } catch (Throwable t) {
            failed = true;
            live = false;
            replaced = 0;
            PZOLogger.warn("[PZOE] Viewpoint frame access stopped: " + t);
        }
    }

    /** Called by the 3D camera mod's renderer after its g-buffer is filled, before it's lit. */
    public static void gbuffer(Object ctx) {
        at(ctx, GBUFFER);
    }

    private static void capture(Object ctx) throws Throwable {
        if (fView == null) lookUp(ctx);
        Object scene = fScene.get(ctx);
        if (scene == null) return;
        Matrix4f view = (Matrix4f) fView.get(ctx);
        Matrix4f projection = (Matrix4f) fProjection.get(scene);
        if (view == null || projection == null) return;
        cam.projection.set(projection);
        projection.mul(view, cam.viewProj);
        cam.camX = -fOriginX.getDouble(scene);
        cam.camY = -fOriginZ.getDouble(scene);
        cam.camZ = fOriginY.getDouble(scene) / LEVEL;
        cam.relief = fRelief == null ? null : fRelief.get(scene);
        cam.eyeX = fEyeX.getFloat(ctx);
        cam.eyeY = fEyeY.getFloat(ctx);
        cam.eyeZ = fEyeZ.getFloat(ctx);
        int[] vp = (int[]) fViewport.get(ctx);
        System.arraycopy(vp, 0, cam.viewport, 0, 4);
        cam.outputFbo = fOutput.getInt(ctx);
        cam.width = fWidth.getInt(ctx);
        cam.height = fHeight.getInt(ctx);
        Object targets = fTargets.get(null);
        cam.depthTex = targets == null ? 0 : fDepth.getInt(targets);
        cam.albedoTex = targets == null ? 0 : fAlbedo.getInt(targets);
        cam.normalTex = targets == null ? 0 : fNormal.getInt(targets);
        cam.lightTex = targets == null ? 0 : fLight.getInt(targets);
        cam.frame = ++frames;
        live = true;
    }

    private static void lookUp(Object ctx) throws Throwable {
        Class<?> c = ctx.getClass();
        ClassLoader loader = c.getClassLoader();
        fView = field(c, "view");
        fScene = field(c, "scene");
        fWidth = field(c, "width");
        fHeight = field(c, "height");
        fEyeX = field(c, "eyeX");
        fEyeY = field(c, "eyeY");
        fEyeZ = field(c, "eyeZ");
        fViewport = field(c, "viewport");
        fOutput = field(c, "outputDrawFbo");
        Class<?> s = fScene.getType();
        fProjection = field(s, "projection");
        fOriginX = field(s, "originX");
        fOriginY = field(s, "originY");
        fOriginZ = field(s, "originZ");
        try {
            fRelief = field(s, "relief");
            hLift = MethodHandles.publicLookup().findVirtual(fRelief.getType(), "scene",
                MethodType.methodType(float.class, double.class, double.class));
        } catch (ReflectiveOperationException e) {
            // A version without relief: flat ground
            fRelief = null;
            hLift = null;
        }
        Class<?> w = Class.forName("viewpoint.render.WorldRenderer", false, loader);
        fTargets = field(w, "targets");
        fDepth = field(fTargets.getType(), "depth");
        fAlbedo = field(fTargets.getType(), "albedo");
        fNormal = field(fTargets.getType(), "normal");
        fLight = field(fTargets.getType(), "engineLight");
        PZOLogger.info("[PZOE] Viewpoint frame access ready");
    }

    private static Field field(Class<?> c, String name) throws NoSuchFieldException {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static float lift(Cam c, float wx, float wy) {
        Object r = c.relief;
        if (r == null || hLift == null) return 0f;
        try {
            return (float) hLift.invoke(r, (double) wx, (double) wy);
        } catch (Throwable t) {
            hLift = null;
            return 0f;
        }
    }
}
