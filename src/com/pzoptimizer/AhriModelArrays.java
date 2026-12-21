package com.pzoptimizer;

import java.util.HashMap;
import java.util.WeakHashMap;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL45C;
import org.lwjgl.system.MemoryStack;
import zombie.core.opengl.ShaderProgram;
import zombie.core.skinnedmodel.model.VertexBufferObject;
import zombie.core.skinnedmodel.shader.Shader;

/**
 * Draws the game's model meshes with any of its shaders through vertex arrays, one per vertex layout. Element i goes to
 * attribute i, like VertexBufferObject.BeginDraw. Render thread, OpenGL 4.5.
 */
final class AhriModelArrays {
    private static final class Layout {
        final int vao, provides;
        int vertices, indices, stride;

        Layout(int vao, int provides) {
            this.vao = vao;
            this.provides = provides;
        }
    }

    // For formats that stay with the game, so they are only looked at once
    private static final Layout STOCK = new Layout(0, 0);
    private final WeakHashMap<VertexBufferObject.VertexFormat, Layout> formats = new WeakHashMap<>();
    private final HashMap<String, Layout> layouts = new HashMap<>();
    private final WeakHashMap<ShaderProgram, int[]> attributes = new WeakHashMap<>();
    private int bound;
    // The last mesh to fill each attribute
    private final VertexBufferObject[] fillers = new VertexBufferObject[16];
    private final long[] filled = new long[16];
    private long draws;

    /** False with nothing drawn and no vertex array bound when the mesh or shader needs the game's own draw. */
    boolean draw(VertexBufferObject mesh, Shader shader) {
        var handle = (VertexBufferObject.Vbo) AhriOpaqueModelPass.Access.HANDLE.get(mesh);
        var format = (VertexBufferObject.VertexFormat) AhriOpaqueModelPass.Access.FORMAT.get(mesh);
        Layout layout = handle == null || format == null || handle.faceDataOnly || handle.vboId <= 0 || handle.eboId <= 0
            || handle.numElements <= 0 || handle.vertexStride <= 0 || handle.vertexStride > 2048 ? STOCK : layout(format);
        int missing = layout == STOCK ? 0 : attributesOf(shader.getShaderProgram()) & ~layout.provides;
        if (layout == STOCK || missing != 0) {
            unbind();
            AhriOpaqueModelPass.stockNext();
            leftovers(missing, shader);
            filled(mesh, layout.provides);
            return false;
        }
        VertexBufferObject.setModelViewProjection(shader);
        if (layout.vertices != handle.vboId || layout.stride != handle.vertexStride) {
            GL45C.glVertexArrayVertexBuffer(layout.vao, 0, handle.vboId, 0, handle.vertexStride);
            layout.vertices = handle.vboId;
            layout.stride = handle.vertexStride;
        }
        if (layout.indices != handle.eboId) {
            GL45C.glVertexArrayElementBuffer(layout.vao, handle.eboId);
            layout.indices = handle.eboId;
        }
        if (bound != layout.vao) {
            GL30C.glBindVertexArray(layout.vao);
            bound = layout.vao;
        }
        GL11C.glDrawElements(GL11C.GL_TRIANGLES, handle.numElements, GL11C.GL_UNSIGNED_INT, 0L);
        filled(mesh, layout.provides);
        return true;
    }

    private void filled(VertexBufferObject mesh, int attributes) {
        draws++;
        for (int i = 0; attributes != 0; i++, attributes >>>= 1) {
            if ((attributes & 1) == 0) continue;
            fillers[i] = mesh;
            filled[i] = draws;
        }
    }

    // The game leaves attributes on, so a mesh without one its shader reads gets the last mesh's that had it. The
    // meshes Ahri drew since are set up again for that, oldest first.
    private void leftovers(int missing, Shader shader) {
        long after = 0;
        while (missing != 0) {
            int next = -1;
            for (int i = 0; i < fillers.length; i++) {
                if ((missing & 1 << i) != 0 && fillers[i] != null && filled[i] > after && (next < 0 || filled[i] < filled[next])) next = i;
            }
            if (next < 0) return;
            after = filled[next];
            VertexBufferObject mesh = fillers[next];
            var handle = (VertexBufferObject.Vbo) AhriOpaqueModelPass.Access.HANDLE.get(mesh);
            // Unloaded since
            if (handle == null || handle.vboId <= 0) fillers[next] = null;
            else mesh.FinishDraw(shader, mesh.BeginDraw(shader));
        }
    }

    void unbind() {
        if (bound == 0) return;
        bound = 0;
        GL30C.glBindVertexArray(0);
    }

    /** Meshes can unload between slots and their buffer ids come back for others, so none stay attached. */
    void release() {
        unbind();
        for (Layout layout : layouts.values()) {
            if (layout.indices != 0) GL45C.glVertexArrayElementBuffer(layout.vao, 0);
            if (layout.vertices != 0) GL45C.glVertexArrayVertexBuffer(layout.vao, 0, 0, 0, 0);
            layout.vertices = layout.indices = layout.stride = 0;
        }
    }

    private Layout layout(VertexBufferObject.VertexFormat format) {
        Layout layout = formats.get(format);
        if (layout == null) {
            layout = build(format);
            formats.put(format, layout);
        }
        return layout;
    }

    private Layout build(VertexBufferObject.VertexFormat format) {
        int count = format.getNumElements();
        if (count > 16) return STOCK;
        int[] sizes = new int[count];
        int provides = 0;
        var key = new StringBuilder();
        for (int i = 0; i < count; i++) {
            var element = format.getElement(i);
            if (element == null || element.type == null) return STOCK;
            switch (element.type) {
                case VertexArray, NormalArray -> sizes[i] = 3;
                case TextureCoordArray -> sizes[i] = 2;
                case BlendWeightArray, BlendIndexArray -> sizes[i] = 4;
                // The game skips these too
                case TangentArray, IndexArray -> sizes[i] = 0;
                default -> {
                    return STOCK;
                }
            }
            if (sizes[i] == 0) continue;
            if (element.byteOffset < 0 || element.byteOffset > 2047) return STOCK;
            provides |= 1 << i;
            key.append(i).append(':').append(sizes[i]).append('@').append(element.byteOffset).append(' ');
        }
        Layout known = layouts.get(key.toString());
        if (known != null) return known;
        int vao = GL45C.glCreateVertexArrays();
        if (vao == 0) return STOCK;
        for (int i = 0; i < count; i++) {
            if (sizes[i] == 0) continue;
            GL45C.glEnableVertexArrayAttrib(vao, i);
            GL45C.glVertexArrayAttribBinding(vao, i, 0);
            GL45C.glVertexArrayAttribFormat(vao, i, sizes[i], GL11C.GL_FLOAT, false, format.getElement(i).byteOffset);
        }
        Layout made = new Layout(vao, provides);
        layouts.put(key.toString(), made);
        return made;
    }

    // The attribute locations a linked program reads, one bit each
    private int attributesOf(ShaderProgram program) {
        int id = program.getShaderID();
        int[] known = attributes.get(program);
        if (known != null && known[0] == id) return known[1];
        // A new link can get the old id back
        if (!attributes.containsKey(program)) program.addCompileListener(relinked -> attributes.put(relinked, null));
        int mask = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var size = stack.mallocInt(1);
            var type = stack.mallocInt(1);
            for (int i = 0, n = GL20C.glGetProgrami(id, GL20C.GL_ACTIVE_ATTRIBUTES); i < n; i++) {
                int location = GL20C.glGetAttribLocation(id, GL20C.glGetActiveAttrib(id, i, size, type));
                if (location < 0) continue;
                int kind = type.get(0);
                boolean oneSlot = size.get(0) == 1 && kind != GL20C.GL_FLOAT_MAT2 && kind != GL20C.GL_FLOAT_MAT3 && kind != GL20C.GL_FLOAT_MAT4;
                mask |= oneSlot ? 1 << location : -1;
            }
        }
        attributes.put(program, new int[] {id, mask});
        return mask;
    }
}
