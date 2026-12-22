package com.pzoptimizer;

import java.nio.ByteBuffer;
import java.util.HashMap;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL15C;
import org.lwjgl.opengl.GL20C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL42C;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.system.MemoryUtil;

/**
 * Makes a world image that was never drawn: the one shortly after the newest real image (ahead), or for comparison the
 * one between two real ones (draw).
 *
 * Every motion is already known: what stands still follows the camera, and characters and vehicles report where they
 * are. So nothing is searched for blindly. First each 2x2 block of both images is given the known motion that finds the
 * same picture in the other image. Then every pixel of the new image takes its color from the images whose block moves
 * the way that pixel needs. Ground that a character has just uncovered comes only from the image that shows it.
 *
 * Motion maps use 16-bit signed integers (GL_R16I): 0 is the still world, 1..MOVERS are tracked movers (up to 1024),
 * and UNMATCHED_ID (32767) marks blocks with no match in the neighbour image.
 *
 * Images are bottom up like the window's own. Mover positions are y down, so the shaders flip once on the way in.
 */
final class AhriInterpolator {
    static final int TILE = 64, PER_TILE = 31, BLOCK = 2;
    // Set next to a tile's mover count when one of them is a vehicle (PER_TILE = 31 fits in bits 0..5)
    private static final int RIGID = 64;
    static final int MOVERS = 1024;
    private static final int UNMATCHED_ID = 32767;
    // How far a character or vehicle reaches around its position, in iso units: left and right, up, down
    private static final float[][] REACH = {{110f, 230f, 60f}, {360f, 360f, 260f}};

    private final int match, settle, blend, ahead, vao;
    private AhriFrame target;
    private final View[] views = new View[AhriFrame.PLAYERS];
    private int fullWidth, fullHeight;
    private final HashMap<Integer, Integer> before = new HashMap<>();
    int moversUsed;

    AhriInterpolator() {
        this("");
    }

    /** defines: #define lines that switch single steps off, for the offline comparison. */
    AhriInterpolator(String defines) {
        match = compute(with(MATCH, defines));
        settle = compute(with(SETTLE, defines));
        int vertex = AhriComposition.compile(GL20C.GL_VERTEX_SHADER, AhriComposition.FULL_SCREEN);
        blend = AhriComposition.link(vertex, with(BLEND, defines));
        ahead = AhriComposition.link(vertex, with(AHEAD, defines));
        GL20C.glDeleteShader(vertex);
        vao = GL30C.glGenVertexArrays();
    }

    /**
     * Draws the image for the moment in to, made of the newest real image b. a is the one before: it tells what moves
     * with which mover, and shows some of what they uncover. to comes from AhriFrame.after.
     */
    void ahead(int textureA, AhriFrame a, int textureB, AhriFrame b, AhriFrame to, int w, int h) {
        target = to;
        try {
            prepare(textureA, a, textureB, b, w, h);
            for (int i = 0; i < b.players; i++) views[i].draw(ahead, textureA, a, textureB, b, 1f);
        } finally {
            target = null;
        }
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
    }

    /** Matches the two images. Once per pair, however many images are made between them. */
    void prepare(int textureA, AhriFrame a, int textureB, AhriFrame b, int w, int h) {
        fullWidth = w;
        fullHeight = h;
        moversUsed = 0;
        for (int i = 0; i < b.players; i++) {
            if (views[i] == null) views[i] = new View(i);
            views[i].prepare(textureA, a, textureB, b);
            moversUsed += views[i].used;
        }
        if (moversUsed > 0) {
            GL42C.glMemoryBarrier(GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
            for (int i = 0; i < b.players; i++) views[i].settle(a, b);
        }
        GL42C.glMemoryBarrier(GL42C.GL_TEXTURE_FETCH_BARRIER_BIT);
    }

    /** Draws the image at t (0 is a, 1 is b) into the bound framebuffer, each view into its own part of it. */
    void draw(int textureA, AhriFrame a, int textureB, AhriFrame b, float t) {
        for (int i = 0; i < b.players; i++) views[i].draw(blend, textureA, a, textureB, b, t);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
    }

    private static int compute(String source) {
        int shader = AhriComposition.compile(GL43C.GL_COMPUTE_SHADER, source);
        int program = GL20C.glCreateProgram();
        GL20C.glAttachShader(program, shader);
        GL20C.glLinkProgram(program);
        GL20C.glDeleteShader(shader);
        if (GL20C.glGetProgrami(program, GL20C.GL_LINK_STATUS) == 0) {
            throw new IllegalStateException("motion match link failed: " + GL20C.glGetProgramInfoLog(program));
        }
        return program;
    }

    private static String with(String source, String defines) {
        return source.replace("#version 430 core\n", "#version 430 core\n" + defines);
    }

    private static int uniform(int program, String name) {
        return GL20C.glGetUniformLocation(program, name);
    }

    private static void bind(int unit, int texture) {
        GL13C.glActiveTexture(GL13C.GL_TEXTURE0 + unit);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
    }

    private static void upload(int buffer, ByteBuffer data) {
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, buffer);
        GL15C.glBufferData(GL43C.GL_SHADER_STORAGE_BUFFER, data, GL15C.GL_STREAM_DRAW);
        GL15C.glBindBuffer(GL43C.GL_SHADER_STORAGE_BUFFER, 0);
    }

    private final class View {
        private final int player;
        private final int moverBuffer = GL15C.glGenBuffers(), tileBuffer = GL15C.glGenBuffers();
        private final int[] motion = new int[4];
        private int left, bottom, width, height, tilesX, tilesY, used;
        private ByteBuffer moverData, tileData;

        View(int player) {
            this.player = player;
        }

        void prepare(int textureA, AhriFrame a, int textureB, AhriFrame b) {
            resize(b.width[player], b.height[player]);
            left = b.left[player];
            bottom = fullHeight - b.top[player] - height;
            fill(a, b);
            GL20C.glUseProgram(match);
            view(match, a, b);
            bindBuffers();
            for (int pass = 0; pass < 2; pass++) {
                GL20C.glUniform1i(uniform(match, "Backward"), pass);
                bind(0, pass == 0 ? textureA : textureB);
                bind(1, pass == 0 ? textureB : textureA);
                GL20C.glUniform1i(uniform(match, "Here"), 0);
                GL20C.glUniform1i(uniform(match, "There"), 1);
                GL42C.glBindImageTexture(0, motion[used > 0 ? pass + 2 : pass], 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R16I);
                GL43C.glDispatchCompute(((width + BLOCK - 1) / BLOCK + 7) / 8, ((height + BLOCK - 1) / BLOCK + 7) / 8, 1);
            }
        }

        void settle(AhriFrame a, AhriFrame b) {
            // The matching wrote straight to the final pair
            if (used == 0) return;
            GL20C.glUseProgram(settle);
            view(settle, a, b);
            bindBuffers();
            for (int pass = 0; pass < 2; pass++) {
                bind(0, motion[pass + 2]);
                bind(1, motion[2]);
                GL20C.glUniform1i(uniform(settle, "Matched"), 0);
                GL20C.glUniform1i(uniform(settle, "Older"), 1);
                GL20C.glUniform1i(uniform(settle, "Newer"), pass);
                GL42C.glBindImageTexture(0, motion[pass], 0, false, 0, GL15C.GL_WRITE_ONLY, GL30C.GL_R16I);
                GL43C.glDispatchCompute(((width + BLOCK - 1) / BLOCK + 7) / 8, ((height + BLOCK - 1) / BLOCK + 7) / 8, 1);
            }
        }

        void draw(int program, int textureA, AhriFrame a, int textureB, AhriFrame b, float t) {
            GL20C.glUseProgram(program);
            view(program, a, b);
            bindBuffers();
            GL20C.glUniform1f(uniform(program, "T"), t);
            int[] textures = {textureA, textureB, motion[0], motion[1]};
            String[] names = {"ImageA", "ImageB", "MotionA", "MotionB"};
            for (int i = 0; i < 4; i++) {
                bind(i, textures[i]);
                GL20C.glUniform1i(uniform(program, names[i]), i);
            }
            GL30C.glBindVertexArray(vao);
            GL11C.glViewport(left, bottom, width, height);
            GL11C.glDrawArrays(GL11C.GL_TRIANGLES, 0, 3);
        }

        private void bindBuffers() {
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 0, moverBuffer);
            GL30C.glBindBufferBase(GL43C.GL_SHADER_STORAGE_BUFFER, 1, tileBuffer);
        }

        private void view(int program, AhriFrame a, AhriFrame b) {
            GL20C.glUniform2i(uniform(program, "Size"), width, height);
            GL20C.glUniform2i(uniform(program, "Corner"), left, bottom);
            GL20C.glUniform2i(uniform(program, "Full"), fullWidth, fullHeight);
            // Half the difference is lost to float rounding far from the map's origin, so only differences go in
            GL20C.glUniform3f(uniform(program, "ViewA"), 0f, 0f, a.zoom[player]);
            GL20C.glUniform3f(uniform(program, "ViewB"), b.cameraX[player] - a.cameraX[player], b.cameraY[player] - a.cameraY[player], b.zoom[player]);
            if (target != null) {
                GL20C.glUniform3f(uniform(program, "ViewNow"), target.cameraX[player] - a.cameraX[player], target.cameraY[player] - a.cameraY[player], target.zoom[player]);
            }
            GL20C.glUniform1i(uniform(program, "TilesX"), tilesX);
        }

        // Movers seen in both frames, and for every tile the ones that can cover it at any time between them
        private void fill(AhriFrame a, AhriFrame b) {
            before.clear();
            for (int i = 0; i < a.movers; i++) before.put(a.moverId[i] * 2 + a.moverKind[i], i);
            moverData.clear();
            MemoryUtil.memSet(tileData, 0);
            used = 0;
            float ox = a.cameraX[player], oy = a.cameraY[player];
            for (int i = 0; i < b.movers && used < MOVERS; i++) {
                Integer j = before.get(b.moverId[i] * 2 + b.moverKind[i]);
                if (j == null) continue;
                float ax = a.moverX[j] - ox, ay = a.moverY[j] - oy, bx = b.moverX[i] - ox, by = b.moverY[i] - oy;
                // Standing ones move like the ground, and would only use up the places in the list
                float nx = target == null ? bx : target.moverX[i] - ox, ny = target == null ? by : target.moverY[i] - oy;
                if (Math.abs(bx - ax) < 0.05f && Math.abs(by - ay) < 0.05f && Math.abs(nx - bx) < 0.05f && Math.abs(ny - by) < 0.05f) continue;
                // A teleport is not a motion
                if (Math.abs(bx - ax) > 512f || Math.abs(by - ay) > 512f) continue;
                float[] reach = REACH[b.moverKind[i]];
                float bcx = b.cameraX[player] - ox, bcy = b.cameraY[player] - oy;
                float x0 = Math.min((ax - reach[0]) / a.zoom[player], (bx - bcx - reach[0]) / b.zoom[player]);
                float x1 = Math.max((ax + reach[0]) / a.zoom[player], (bx - bcx + reach[0]) / b.zoom[player]);
                float y0 = Math.min((ay - reach[1]) / a.zoom[player], (by - bcy - reach[1]) / b.zoom[player]);
                float y1 = Math.max((ay + reach[2]) / a.zoom[player], (by - bcy + reach[2]) / b.zoom[player]);
                if (target != null) {
                    float ncx = target.cameraX[player] - ox, ncy = target.cameraY[player] - oy, nz = target.zoom[player];
                    x0 = Math.min(x0, (nx - ncx - reach[0]) / nz);
                    x1 = Math.max(x1, (nx - ncx + reach[0]) / nz);
                    y0 = Math.min(y0, (ny - ncy - reach[1]) / nz);
                    y1 = Math.max(y1, (ny - ncy + reach[2]) / nz);
                }
                if (x1 < 0 || y1 < 0 || x0 >= width || y0 >= height) continue;
                used++;
                moverData.putFloat(ax).putFloat(ay).putFloat(bx).putFloat(by).putFloat(nx).putFloat(ny).putFloat(0f).putFloat(0f);
                for (int ty = Math.max(0, (int) y0 / TILE); ty <= Math.min(tilesY - 1, (int) y1 / TILE); ty++) {
                    for (int tx = Math.max(0, (int) x0 / TILE); tx <= Math.min(tilesX - 1, (int) x1 / TILE); tx++) {
                        int at = (ty * tilesX + tx) * (PER_TILE + 1) * 4;
                        int head = tileData.getInt(at), n = head & (RIGID - 1);
                        if (n == PER_TILE) continue;
                        tileData.putInt(at + 4 + n * 4, used);
                        tileData.putInt(at, (head + 1) | (b.moverKind[i] == AhriFrame.VEHICLE ? RIGID : 0));
                    }
                }
            }
            if (used == 0) for (int i = 0; i < 8; i++) moverData.putFloat(0f);
            moverData.flip();
            upload(moverBuffer, moverData);
            upload(tileBuffer, tileData);
        }

        private void resize(int w, int h) {
            if (w == width && h == height) return;
            if (motion[0] != 0) GL11C.glDeleteTextures(motion);
            if (tileData != null) {
                MemoryUtil.memFree(tileData);
                MemoryUtil.memFree(moverData);
            }
            width = w;
            height = h;
            tilesX = (w + TILE - 1) / TILE;
            tilesY = (h + TILE - 1) / TILE;
            tileData = MemoryUtil.memCalloc(tilesX * tilesY * (PER_TILE + 1) * 4);
            moverData = MemoryUtil.memAlloc((MOVERS + 1) * 32);
            for (int i = 0; i < motion.length; i++) {
                motion[i] = GL11C.glGenTextures();
                GL13C.glActiveTexture(GL13C.GL_TEXTURE0);
                GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, motion[i]);
                GL42C.glTexStorage2D(GL11C.GL_TEXTURE_2D, 1, GL30C.GL_R16I, (w + BLOCK - 1) / BLOCK, (h + BLOCK - 1) / BLOCK);
                GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
                GL11C.glTexParameteri(GL11C.GL_TEXTURE_2D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
            }
        }
    }

    // Both programs: positions are iso units from the first frame's camera, y down
    private static final String SHARED = """
        #version 430 core
        #define PER_TILE %d
        #define TILE %d
        #define BLOCK %d
        #define RIGID %d
        #define STILL 0
        #define UNMATCHED_ID %d
        // This player's part of the image, from the bottom left
        uniform ivec2 Size, Corner, Full;
        uniform vec3 ViewA, ViewB;
        uniform int TilesX;
        // Where a mover is in the older image, in the newer one and in the made one
        struct Mover { vec2 a, b, now, unused; };
        layout(std430, binding = 0) readonly buffer Movers { Mover mover[]; };
        layout(std430, binding = 1) readonly buffer Tiles { uint tile[]; };

        int tileAt(vec2 p) {
            ivec2 c = clamp(ivec2(p), ivec2(0), Size - 1) / TILE;
            return (c.y * TilesX + c.x) * (PER_TILE + 1);
        }
        vec2 toWorld(vec2 p, vec3 view) { return view.xy + p * view.z; }
        vec2 toScreen(vec2 w, vec3 view) { return (w - view.xy) / view.z; }
        // Pixels y down to texture coordinates of a bottom up image
        vec2 uv(vec2 p) {
            p = clamp(p, vec2(0.5), vec2(Size) - 0.5);
            return (vec2(Corner) + vec2(p.x, float(Size.y) - p.y)) / vec2(Full);
        }
        bool inside(vec2 p) { return all(greaterThanEqual(p, vec2(0.0))) && all(lessThan(p, vec2(Size))); }
        """.formatted(PER_TILE, TILE, BLOCK, RIGID, UNMATCHED_ID);

    // Motion of a block: 0 for the still world, 1..MOVERS for a mover, UNMATCHED_ID when nothing fits
    private static final String MATCH = SHARED + """
        layout(local_size_x = 8, local_size_y = 8) in;
        layout(r16i, binding = 0) writeonly uniform iimage2D Motion;
        uniform sampler2D Here, There;
        uniform int Backward;

        const vec2 taps[9] = vec2[](vec2(0, 0), vec2(-3, -1), vec2(3, 1), vec2(1, -3), vec2(-1, 3),
            vec2(-6, 4), vec2(6, -4), vec2(4, 6), vec2(-4, -6));
        vec3 seen[9];
        #ifndef UNMATCHED
        #define UNMATCHED 1.8
        #endif

        float cost(vec2 q) {
            float sum = 0.0;
            for (int i = 0; i < 9; i++) {
                vec3 d = abs(seen[i] - textureLod(There, uv(q + taps[i]), 0.0).rgb);
                sum += min(d.r + d.g + d.b, 0.6);
            }
            return sum;
        }

        void main() {
            ivec2 cell = ivec2(gl_GlobalInvocationID.xy);
            if (any(greaterThanEqual(cell * BLOCK, Size))) return;
            // The cell is stored bottom up like the image, the position is y down
            vec2 p = (vec2(cell) + 0.5) * float(BLOCK);
            p.y = float(Size.y) - p.y;
            vec3 from = Backward == 1 ? ViewB : ViewA, to = Backward == 1 ? ViewA : ViewB;
            vec2 w = toWorld(p, from);
            vec2 q = toScreen(w, to);
            int at = tileAt(p);
            int n = int(tile[at]) & (RIGID - 1);
            bool rigid = int(tile[at]) >= RIGID;
            #ifdef NO_MOVERS
            n = 0;
            #endif
            if (n == 0) {
                imageStore(Motion, cell, ivec4(STILL, 0, 0, 0));
                return;
            }
            for (int i = 0; i < 9; i++) seen[i] = textureLod(Here, uv(p + taps[i]), 0.0).rgb;
            float best = inside(q) ? cost(q) : 5.4, still = best;
            int chosen = STILL;
            // A tie goes to the still world
            best = best * 0.85 - 0.04;
            for (int i = 0; i < n; i++) {
                int id = int(tile[at + 1 + i]);
                Mover m = mover[id - 1];
                vec2 there = toScreen(w + (Backward == 1 ? m.a - m.b : m.b - m.a), to);
                if (!inside(there)) continue;
                float c = cost(there);
                if (c < best) {
                    best = c;
                    chosen = id;
                }
            }
            #ifndef LIMBS
            #define LIMBS 1
            #endif
            #if LIMBS
            // Not the ground, and no body moved this way as a whole: an arm or leg that swung a bit further
            if (chosen == STILL && !rigid && still > 0.7) {
                float swung = still * 0.6;
                for (int i = 0; i < n; i++) {
                    int id = int(tile[at + 1 + i]);
                    Mover m = mover[id - 1];
                    vec2 there = toScreen(w + (Backward == 1 ? m.a - m.b : m.b - m.a), to);
                    for (int k = 0; k < 16; k++) {
                        float turn = float(k) * 0.785398;
                        vec2 q2 = there + vec2(cos(turn), sin(turn)) * (k < 8 ? 4.0 : 9.0);
                        if (!inside(q2)) continue;
                        float c = cost(q2);
                        if (c < swung) {
                            swung = c;
                            chosen = id;
                        }
                    }
                }
                if (chosen == STILL) chosen = UNMATCHED_ID;
            }
            #endif
            // A car looks the same in both images, a walking body never quite does
            imageStore(Motion, cell, ivec4(rigid && best > UNMATCHED ? UNMATCHED_ID : chosen, 0, 0, 0));
        }
        """;

    // What is about to be covered, or was until now, is always the thing further back
    private static final String SETTLE = SHARED + """
        layout(local_size_x = 8, local_size_y = 8) in;
        layout(r16i, binding = 0) writeonly uniform iimage2D Motion;
        uniform isampler2D Matched, Older;
        uniform int Newer;
        const ivec2 ways[8] = ivec2[](ivec2(1, 0), ivec2(-1, 0), ivec2(0, 1), ivec2(0, -1),
            ivec2(1, 1), ivec2(-1, 1), ivec2(1, -1), ivec2(-1, -1));

        void main() {
            ivec2 cell = ivec2(gl_GlobalInvocationID.xy), size = textureSize(Matched, 0);
            if (any(greaterThanEqual(cell, size))) return;
            int own = texelFetch(Matched, cell, 0).x;
            bool rigid = false, arrived = false;
            if (own == UNMATCHED_ID) {
                vec2 p = (vec2(cell) + 0.5) * float(BLOCK);
                p.y = float(Size.y) - p.y;
                rigid = int(tile[tileAt(p)]) >= RIGID;
                if (Newer == 1 && !rigid) {
                    // Ground before and something else now: part of a body came here
                    vec2 q = toScreen(toWorld(p, ViewB), ViewA);
                    ivec2 old = ivec2(vec2(q.x, float(Size.y) - q.y)) / BLOCK;
                    arrived = inside(q) && texelFetch(Older, clamp(old, ivec2(0), size - 1), 0).x == STILL;
                }
            }
            if (arrived) {
                own = STILL;
                const int near[4] = int[](1, 2, 4, 7);
                for (int r = 0; r < 4 && own == STILL; r++) for (int i = 0; i < 8; i++) {
                    int other = texelFetch(Matched, clamp(cell + ways[i] * near[r], ivec2(0), size - 1), 0).x;
                    if (other == UNMATCHED_ID || other == STILL) continue;
                    own = other;
                    break;
                }
            } else if (own == UNMATCHED_ID) {
                own = STILL;
                float back = 1e9;
                const int reach[5] = int[](2, 5, 9, 14, 20);
                for (int r = 0; r < 5; r++) for (int i = 0; i < 8; i++) {
                    ivec2 at = cell + ways[i] * reach[r];
                    if (any(lessThan(at, ivec2(0))) || any(greaterThanEqual(at, size))) continue;
                    int other = texelFetch(Matched, at, 0).x;
                    if (other == UNMATCHED_ID) continue;
                    float depth = other == STILL ? -1e8 : mover[other - 1].b.y;
                    if (depth < back) {
                        back = depth;
                        own = other;
                    }
                }
            }
            else {
                // A stray block inside a body would show as a hole in it
                int near[8], same = 0;
                for (int i = 0; i < 8; i++) {
                    near[i] = texelFetch(Matched, clamp(cell + ways[i], ivec2(0), size - 1), 0).x;
                    if (near[i] == own) same++;
                }
                if (same < 3) {
                    int most = same;
                    for (int i = 0; i < 8; i++) {
                        if (near[i] == UNMATCHED_ID) continue;
                        int count = 0;
                        for (int j = 0; j < 8; j++) if (near[j] == near[i]) count++;
                        if (count > most) {
                            most = count;
                            own = near[i];
                        }
                    }
                }
            }
            imageStore(Motion, cell, ivec4(own, 0, 0, 0));
        }
        """;

    private static final String MOTION = """
        ivec4 motionAt(isampler2D map, vec2 p) {
            ivec2 cell = ivec2(vec2(p.x, float(Size.y) - p.y)) / BLOCK;
            return texelFetch(map, clamp(cell, ivec2(0), textureSize(map, 0) - 1), 0);
        }
        """;

    private static final String AHEAD = SHARED + MOTION + """
        uniform sampler2D ImageA, ImageB;
        uniform isampler2D MotionA, MotionB;
        uniform vec3 ViewNow;
        out vec4 color;
        const vec2 ways[8] = vec2[](vec2(1, 0), vec2(-1, 0), vec2(0, 1), vec2(0, -1),
            vec2(1, 1), vec2(-1, 1), vec2(1, -1), vec2(-1, -1));

        vec3 newer(vec2 p) { return textureLod(ImageB, uv(p), 0.0).rgb; }

        void main() {
            vec2 p = vec2(gl_FragCoord.x - float(Corner.x), float(Size.y + Corner.y) - gl_FragCoord.y);
            vec2 w = toWorld(p, ViewNow);
            // Past the edge of B, fall back to A when A still covers it (zoom-in or reversal) before stretching B's edge
            vec2 b = toScreen(w, ViewB);
            if (!inside(b)) {
                vec2 aEdge = toScreen(w, ViewA);
                if (inside(aEdge)) {
                    color = vec4(textureLod(ImageA, uv(aEdge), 0.0).rgb, 1.0);
                    return;
                }
            }
            color = vec4(newer(b), 1.0);
            int at = tileAt(p);
            int n = int(tile[at]) & (RIGID - 1);
            #ifdef NO_MOVERS
            n = 0;
            #endif
            if (n == 0) return;
            float front = -1e9;
            vec2 from = b;
            for (int i = 0; i < n; i++) {
                int id = int(tile[at + 1 + i]);
                Mover m = mover[id - 1];
                if (m.now.y <= front) continue;
                vec2 mb = toScreen(w - m.now + m.b, ViewB);
                if (!inside(mb) || motionAt(MotionB, mb).x != id) continue;
                front = m.now.y;
                from = mb;
            }
            if (front > -1e9) {
                color.rgb = newer(from);
                return;
            }
            int covered = motionAt(MotionB, b).x;
            if (covered == STILL) return;
            // Still on the body that was here, in a spot that matched something else
            Mover here = mover[covered - 1];
            vec2 mb = toScreen(w - here.now + here.b, ViewB);
            for (int i = 0; i < 8; i++) {
                if (motionAt(MotionB, mb + ways[i] * 4.0).x == covered && motionAt(MotionB, mb - ways[i] * 4.0).x == covered) {
                    color.rgb = newer(mb);
                    return;
                }
            }
            // Just uncovered: the image before may still show it
            vec2 a = toScreen(w, ViewA);
            if (inside(a) && motionAt(MotionA, a).x == STILL) {
                color.rgb = textureLod(ImageA, uv(a), 0.0).rgb;
                return;
            }
            // Average all still hits at the closest ring to avoid single-pixel disocclusion specks in dense crowds
            for (int r = 2; r <= 32; r *= 2) {
                vec3 sum = vec3(0.0);
                float hits = 0.0;
                for (int i = 0; i < 8; i++) {
                    vec2 q = b + ways[i] * float(r);
                    if (!inside(q) || motionAt(MotionB, q).x != STILL) continue;
                    sum += newer(q);
                    hits += 1.0;
                }
                if (hits > 0.0) {
                    color.rgb = sum / hits;
                    return;
                }
            }
        }
        """;

    private static final String BLEND = SHARED + MOTION + """
        uniform sampler2D ImageA, ImageB;
        uniform isampler2D MotionA, MotionB;
        uniform float T;
        out vec4 color;


        void main() {
            vec2 p = vec2(gl_FragCoord.x - float(Corner.x), float(Size.y + Corner.y) - gl_FragCoord.y);
            vec3 view = mix(ViewA, ViewB, T);
            vec2 w = toWorld(p, view);
            vec2 a = toScreen(w, ViewA), b = toScreen(w, ViewB);
            int at = tileAt(p);
            int n = int(tile[at]) & (RIGID - 1);
            bool rigid = int(tile[at]) >= RIGID;
            #ifdef NO_MOVERS
            n = 0;
            #endif
            vec2 weight = vec2(1.0 - T, T) * vec2(inside(a), inside(b));
            if (n > 0) {
                vec2 bestA = a, bestB = b;
                float front = -1e9;
                vec2 taken = vec2(0.0);
                for (int i = 0; i < n; i++) {
                    int id = int(tile[at + 1 + i]);
                    Mover m = mover[id - 1];
                    vec2 now = mix(m.a, m.b, T);
                    if (now.y <= front) continue;
                    vec2 ma = toScreen(w - now + m.a, ViewA), mb = toScreen(w - now + m.b, ViewB);
                    ivec4 la = motionAt(MotionA, ma), lb = motionAt(MotionB, mb);
                    vec2 hit = vec2(la.x == id && inside(ma), lb.x == id && inside(mb));
                    if (hit.x + hit.y == 0.0) continue;
                    // Seen in one image only: it has to beat a still world both images agree on
                    if (hit.x + hit.y < 2.0 && motionAt(MotionA, a).x == STILL && motionAt(MotionB, b).x == STILL
                        && inside(a) && inside(b)) continue;
                    front = now.y;
                    bestA = ma;
                    bestB = mb;
                    taken = hit;
                }
                if (taken.x + taken.y > 0.0) {
                    a = bestA;
                    b = bestB;
                    if (rigid) {
                        // Behind something else in one of them
                        ivec2 seenAs = ivec2(motionAt(MotionA, a).x, motionAt(MotionB, b).x);
                        taken = max(taken, vec2(inside(a) && seenAs.x == STILL, inside(b) && seenAs.y == STILL));
                    } else {
                        // Bodies change shape between the two, so both have a say even where only one matched
                        taken = vec2(inside(a), inside(b));
                    }
                    weight = vec2(1.0 - T, T) * taken;
                } else {
                    vec2 clear = vec2(motionAt(MotionA, a).x == STILL, motionAt(MotionB, b).x == STILL);
                    if (dot(weight, clear) > 0.0) weight *= clear;
                }
            }
            float sum = weight.x + weight.y;
            if (sum <= 0.0) {
                color = vec4(textureLod(ImageB, uv(b), 0.0).rgb, 1.0);
                return;
            }
            weight /= sum;
            vec3 c = vec3(0.0);
            if (weight.x > 0.0) c += weight.x * textureLod(ImageA, uv(a), 0.0).rgb;
            if (weight.y > 0.0) c += weight.y * textureLod(ImageB, uv(b), 0.0).rgb;
            color = vec4(c, 1.0);
        }
        """;
}
