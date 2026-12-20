package com.pzoptimizer;

import java.util.HashMap;
import org.lwjgl.opengl.GL11C;

/**
 * Testing only, with -Dpzo.coldShaders=<number> -Dpzo.coldShaderTrace=true: logs which program the driver was busy with
 * when it stopped the render thread. The driver does its last compile step at a program's first draw, on its own thread,
 * and the wait shows up at some later call that has nothing to do with it. Waiting for it at every program change puts
 * the time on the right program. Far too slow for anything but a test.
 */
final class ColdShaderTrace {
    static final boolean on = System.getProperty("pzo.coldShaders") != null && Boolean.getBoolean("pzo.coldShaderTrace");
    private static final HashMap<Integer, String> names = new HashMap<>();
    private static int current;
    private static long since;
    private static String from;

    private ColdShaderTrace() {}

    static void name(int program, String what) {
        if (on) names.put(program, what);
    }

    /** Render thread, just before another program is bound. */
    static void next(int program) {
        long before = System.nanoTime();
        GL11C.glFinish();
        long now = System.nanoTime();
        if (since != 0 && now - since > 40_000_000L) {
            boolean waited = now - before > 40_000_000L;
            PZOLogger.info(String.format("[ColdShaders] %.0f ms (%.0f waiting) with program %d %s%s%s", (now - since) / 1e6,
                (now - before) / 1e6, current, names.getOrDefault(current, "?"), waited ? " | " + state() : "",
                waited && from != null ? " | " + from : ""));
        }
        current = program;
        from = null;
        if (program > 1) {
            var text = new StringBuilder();
            int shown = 0;
            for (StackTraceElement e : new Throwable().getStackTrace()) {
                if (shown > 0 || !e.getClassName().startsWith("com.pzoptimizer.ColdShader")) {
                    if (shown++ == 9) break;
                    text.append(e.getClassName().substring(e.getClassName().lastIndexOf('.') + 1)).append('.')
                        .append(e.getMethodName()).append(':').append(e.getLineNumber()).append(" < ");
                }
            }
            from = text.toString();
        }
        since = System.nanoTime();
    }

    // Whatever a driver could build into a shader variant
    private static String state() {
        var s = new StringBuilder();
        for (int[] cap : new int[][] {{0x0BC0, 'A'}, {0x0BE2, 'B'}, {0x0B60, 'F'}, {0x0B44, 'C'}, {0x0B71, 'D'}, {0x0B90, 'S'},
                {0x0C11, 'X'}, {0x0B50, 'L'}, {0x3000, 'P'}, {0x0BF2, 'O'}, {0x809D, 'M'}, {0x0DE1, 'T'}, {0x8DB9, 'G'}, {0x8F9D, 'r'}}) {
            if (GL11C.glIsEnabled(cap[0])) s.append((char) cap[1]);
        }
        s.append(" alpha=").append(Integer.toHexString(GL11C.glGetInteger(0x0BC1)));
        s.append(" blend=").append(Integer.toHexString(GL11C.glGetInteger(0x80C9))).append('/').append(Integer.toHexString(GL11C.glGetInteger(0x80C8)))
            .append('/').append(Integer.toHexString(GL11C.glGetInteger(0x80CB))).append('/').append(Integer.toHexString(GL11C.glGetInteger(0x80CA)));
        s.append(" shade=").append(Integer.toHexString(GL11C.glGetInteger(0x0B54)));
        s.append(" poly=").append(Integer.toHexString(GL11C.glGetInteger(0x0B40)));
        int[] mask = new int[4];
        GL11C.glGetIntegerv(0x0C23, mask);
        s.append(" mask=").append(mask[0]).append(mask[1]).append(mask[2]).append(mask[3]);
        int fbo = GL11C.glGetInteger(0x8CA6);
        s.append(" fbo=").append(fbo);
        if (fbo != 0) {
            int type = org.lwjgl.opengl.GL30C.glGetFramebufferAttachmentParameteri(0x8CA9, 0x8CE0, 0x8CD0);
            int id = type == 0 ? 0 : org.lwjgl.opengl.GL30C.glGetFramebufferAttachmentParameteri(0x8CA9, 0x8CE0, 0x8CD1);
            s.append(" color=").append(type == 0x1702 ? Integer.toHexString(org.lwjgl.opengl.GL45C.glGetTextureLevelParameteri(id, 0, 0x1003)) : "t" + type);
            s.append(" depth=").append(org.lwjgl.opengl.GL30C.glGetFramebufferAttachmentParameteri(0x8CA9, 0x8D00, 0x8CD0));
        }
        s.append(" vao=").append(GL11C.glGetInteger(0x85B5)).append(" attribs=");
        for (int i = 0; i < 8; i++) {
            int stride = org.lwjgl.opengl.GL20C.glGetVertexAttribi(i, 0x8624);
            if (stride == 0) continue;
            s.append(org.lwjgl.opengl.GL20C.glGetVertexAttribi(i, 0x8622) != 0 ? "+" : "-").append(i).append(':').append(org.lwjgl.opengl.GL20C.glGetVertexAttribi(i, 0x8623)).append('x')
                .append(Integer.toHexString(org.lwjgl.opengl.GL20C.glGetVertexAttribi(i, 0x8625))).append('@')
                .append(org.lwjgl.opengl.GL20C.glGetVertexAttribPointer(i, 0x8645)).append('/').append(stride).append(',');
        }
        int unit = GL11C.glGetInteger(0x84E0);
        s.append(" tex=");
        for (int i = 0; i < 24; i++) {
            org.lwjgl.opengl.GL13C.glActiveTexture(0x84C0 + i);
            int tex = GL11C.glGetInteger(0x8069);
            if (tex == 0) continue;
            s.append(i).append(':').append(Integer.toHexString(org.lwjgl.opengl.GL45C.glGetTextureLevelParameteri(tex, 0, 0x1003)));
            if (org.lwjgl.opengl.GL45C.glGetTextureParameteri(tex, 0x884C) != 0) s.append('c');
            s.append(',');
        }
        org.lwjgl.opengl.GL13C.glActiveTexture(unit);
        return s.toString();
    }
}
