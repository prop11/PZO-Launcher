package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.jar.JarFile;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;

/**
 * Offline parity probe for AhriVisPoly (Stage 3 visibility polygon pass):
 * verifies ASM hook & pin rejection on VisibilityPolygon2$Drawer$PolygonData, then compares multi-chunk
 * visibility polygon draws through stock glBufferSubData/glVertexAttribPointer vs AhriVisPoly's orphaned VAO ring.
 */
final class VisPolyProbe {
    private static final int SIZE = 64;
    private static final String VERT = """
        #version 330
        layout(location = 0) in vec3 pos;
        layout(location = 1) in float bright;
        layout(location = 2) in float depth;
        out float vBright;
        void main() {
            gl_Position = vec4(pos.xy, depth * 2.0 - 1.0, 1.0);
            vBright = bright;
        }
        """;
    private static final String FRAG = """
        #version 330
        in float vBright;
        out vec4 outColor;
        void main() {
            outColor = vec4(vBright, vBright * 0.5, 1.0 - vBright, 1.0);
        }
        """;

    private VisPolyProbe() {}

    static void check(String install) throws Exception {
        hooks(install);
        pixels();
        System.out.println("PASS: visibility polygon orphaned VAO ring matches stock color, depth and GL bindings across multi-chunk draws");
    }

    private static void hooks(String install) throws Exception {
        byte[] stock;
        try (var jar = new JarFile(install);
             var in = jar.getInputStream(jar.getJarEntry(AhriVisPolyPatch.POLYGON_DATA + ".class"))) {
            stock = in.readAllBytes();
        }
        ClassLoader loader = VisPolyProbe.class.getClassLoader();
        byte[] patched = AhriVisPolyPatch.transform(stock, loader);
        OpaqueProbe.require(patched != null, "vispoly patch refused supported PolygonData");
        WorldStatsProbe.verifies(AhriVisPolyPatch.POLYGON_DATA, patched);

        var modified = new ClassNode();
        new ClassReader(stock).accept(modified, 0);
        AsmSupport.findMethod(modified, "draw", "()V").instructions.insert(new InsnNode(Opcodes.NOP));
        var out = new ClassWriter(0);
        modified.accept(out);
        OpaqueProbe.require(AhriVisPolyPatch.transform(out.toByteArray(), loader) == null,
            "modified PolygonData accepted");

        byte[] display;
        try (var jar = new JarFile(install);
             var in = jar.getInputStream(jar.getJarEntry(AhriVisPolyPatch.DISPLAY + ".class"))) {
            display = in.readAllBytes();
        }
        byte[] cleanup = AsmSupport.transform(display, loader, "visibility polygon cleanup", AhriVisPolyPatch::patchDisplay);
        OpaqueProbe.require(cleanup != null, "visibility polygon cleanup hooks missing");
        WorldStatsProbe.verifies(AhriVisPolyPatch.DISPLAY, cleanup);
    }

    private static void pixels() throws Exception {
        while (GL11C.glGetError() != GL11C.GL_NO_ERROR) {}
        int program = link();
        int stockVbo = GL15C.glGenBuffers();
        FloatBuffer data = BufferUtils.createFloatBuffer(15360);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, stockVbo);
        GL15C.glBufferData(GL15C.GL_ARRAY_BUFFER, data, GL15C.GL_STREAM_DRAW);
        GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);

        // 6 chunks (exceeds the 4-slot ring to test wrap-around and orphaning)
        FloatBuffer[] chunks = new FloatBuffer[6];
        for (int c = 0; c < chunks.length; c++) {
            FloatBuffer buf = BufferUtils.createFloatBuffer(15 * 6);
            for (int t = 0; t < 6; t++) {
                float x0 = -0.9f + (c * 0.28f) + (t % 3) * 0.08f;
                float y0 = -0.8f + (t / 3) * 0.7f;
                float b = 0.15f + (c * 0.12f) + (t * 0.02f);
                float d = 0.2f + c * 0.08f + t * 0.01f;
                put(buf, x0, y0, 0f, b, d);
                put(buf, x0 + 0.22f, y0, 0f, b * 0.8f, d);
                put(buf, x0 + 0.11f, y0 + 0.55f, 0f, Math.min(1f, b * 1.1f), d);
            }
            buf.flip();
            chunks[c] = buf;
        }

        try {
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0);
            GL11C.glViewport(0, 0, SIZE, SIZE);
            GL11C.glEnable(GL11C.GL_DEPTH_TEST);
            GL11C.glDepthFunc(GL11C.GL_LEQUAL);
            GL11C.glDepthMask(true);
            GL11C.glDisable(GL11C.GL_BLEND);
            GL11C.glDisable(GL11C.GL_CULL_FACE);
            GL20C.glUseProgram(program);

            // Stock draw
            GL11C.glClearColor(0f, 0f, 0f, 1f);
            GL11C.glClearDepth(1.0);
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            for (FloatBuffer chunk : chunks) {
                chunk.rewind();
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, stockVbo);
                GL15C.glBufferSubData(GL15C.GL_ARRAY_BUFFER, 0L, chunk);
                GL20C.glEnableVertexAttribArray(0);
                GL20C.glEnableVertexAttribArray(1);
                GL20C.glEnableVertexAttribArray(2);
                GL20C.glVertexAttribPointer(0, 3, GL11C.GL_FLOAT, false, 20, 0L);
                GL20C.glVertexAttribPointer(1, 1, GL11C.GL_FLOAT, false, 20, 12L);
                GL20C.glVertexAttribPointer(2, 1, GL11C.GL_FLOAT, false, 20, 16L);
                GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, chunk.limit() / 5);
                GL20C.glDisableVertexAttribArray(0);
                GL20C.glDisableVertexAttribArray(1);
                GL20C.glDisableVertexAttribArray(2);
                GL15C.glBindBuffer(GL15C.GL_ARRAY_BUFFER, 0);
            }
            byte[] stockColor = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
            byte[] stockDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);

            // AhriVisPoly draw
            long beforeDraws = AhriVisPoly.draws;
            GL11C.glClearColor(0f, 0f, 0f, 1f);
            GL11C.glClearDepth(1.0);
            GL11C.glClear(GL11C.GL_COLOR_BUFFER_BIT | GL11C.GL_DEPTH_BUFFER_BIT);
            for (FloatBuffer chunk : chunks) {
                chunk.rewind();
                OpaqueProbe.require(AhriVisPoly.draw(chunk), "AhriVisPoly refused chunk");
            }
            byte[] ahriColor = read(GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE);
            byte[] ahriDepth = read(GL11C.GL_DEPTH_COMPONENT, GL11C.GL_FLOAT);

            int lit = 0;
            for (int i = 0; i < stockColor.length; i += 4) {
                if ((stockColor[i] | stockColor[i + 1] | stockColor[i + 2]) != 0) lit++;
            }
            OpaqueProbe.require(lit > 500, "vispoly probe drew too few pixels: " + lit);
            OpaqueProbe.require(Arrays.equals(stockColor, ahriColor), "vispoly color differs from stock");
            OpaqueProbe.require(Arrays.equals(stockDepth, ahriDepth), "vispoly depth differs from stock");
            OpaqueProbe.require(AhriVisPoly.draws - beforeDraws == chunks.length, "vispoly draw count mismatch");
            OpaqueProbe.require(GL11C.glGetInteger(GL30C.GL_VERTEX_ARRAY_BINDING) == 0, "VAO left bound after AhriVisPoly");
            OpaqueProbe.require(GL11C.glGetInteger(GL15C.GL_ARRAY_BUFFER_BINDING) == 0, "VBO left bound after AhriVisPoly");

            // stockWorld switch must fall back cleanly
            AhriBenchSwitches.stockWorld = true;
            try {
                OpaqueProbe.require(!AhriVisPoly.draw(chunks[0]), "AhriVisPoly ran with stockWorld enabled");
            } finally {
                AhriBenchSwitches.stockWorld = false;
            }
            int err = GL11C.glGetError();
            OpaqueProbe.require(err == 0, "OpenGL error after vispoly check: " + err);

            var active = AhriVisPoly.class.getDeclaredField("active");
            active.setAccessible(true);
            Object ring = active.get(null);
            var vaoField = ring.getClass().getDeclaredField("vaos");
            var vboField = ring.getClass().getDeclaredField("vbos");
            vaoField.setAccessible(true);
            vboField.setAccessible(true);
            int[] vaos = (int[]) vaoField.get(ring), vbos = (int[]) vboField.get(ring);
            AhriVisPoly.releaseCurrent();
            OpaqueProbe.require(active.get(null) == null, "visibility polygon retained a released ring");
            for (int i = 0; i < vaos.length; i++) {
                OpaqueProbe.require(!GL30C.glIsVertexArray(vaos[i]) && !GL15C.glIsBuffer(vbos[i]),
                    "visibility polygon leaked a GL object");
            }
            OpaqueProbe.require(AhriVisPoly.draw(chunks[0]), "visibility polygon ring could not be rebuilt");
            AhriVisPoly.releaseCurrent();
        } finally {
            GL20C.glUseProgram(0);
            GL20C.glDeleteProgram(program);
            GL15C.glDeleteBuffers(stockVbo);
        }
    }

    private static void put(FloatBuffer buf, float x, float y, float z, float b, float d) {
        buf.put(x).put(y).put(z).put(b).put(d);
    }

    private static int link() {
        int v = GL20C.glCreateShader(GL20C.GL_VERTEX_SHADER);
        GL20C.glShaderSource(v, VERT);
        GL20C.glCompileShader(v);
        OpaqueProbe.require(GL20C.glGetShaderi(v, GL20C.GL_COMPILE_STATUS) != 0, GL20C.glGetShaderInfoLog(v));
        int f = GL20C.glCreateShader(GL20C.GL_FRAGMENT_SHADER);
        GL20C.glShaderSource(f, FRAG);
        GL20C.glCompileShader(f);
        OpaqueProbe.require(GL20C.glGetShaderi(f, GL20C.GL_COMPILE_STATUS) != 0, GL20C.glGetShaderInfoLog(f));
        int p = GL20C.glCreateProgram();
        GL20C.glAttachShader(p, v);
        GL20C.glAttachShader(p, f);
        GL20C.glLinkProgram(p);
        OpaqueProbe.require(GL20C.glGetProgrami(p, GL20C.GL_LINK_STATUS) != 0, GL20C.glGetProgramInfoLog(p));
        GL20C.glDeleteShader(v);
        GL20C.glDeleteShader(f);
        return p;
    }

    private static byte[] read(int format, int type) {
        var buf = ByteBuffer.allocateDirect(SIZE * SIZE * 4);
        GL11C.glReadPixels(0, 0, SIZE, SIZE, format, type, buf);
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }
}
