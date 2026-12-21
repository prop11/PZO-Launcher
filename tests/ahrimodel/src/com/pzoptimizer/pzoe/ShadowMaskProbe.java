package com.pzoptimizer.pzoe;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;

/*
 * Character shadows stamped on a worker and only uploaded on the render thread must give the same texture and chunk
 * slots as the old render-thread stamping, at both resolutions, and again when a second snapshot lands on top.
 */
public final class ShadowMaskProbe {
    private ShadowMaskProbe() {}

    public static void check() {
        Random random = new Random(7);
        int checked = 0;
        for (int maxTexture : new int[] {16384, 2048}) {
            OldShadowMask old = new OldShadowMask(maxTexture);
            CharacterShadowMask render = new CharacterShadowMask(maxTexture);
            CharacterShadowMask uploadOnly = new CharacterShadowMask(maxTexture);
            CharacterShadowMask builder = CharacterShadowMask.builder(render.texelsPerSquare());
            try {
                for (int round = 0; round < 3; round++) {
                    CharShadows.Snapshot snapshot = snapshot(random, 10 + round * 12);
                    old.update(snapshot);
                    render.update(snapshot);
                    uploadOnly.apply(builder.raster(snapshot));
                    require(render.current() == snapshot && uploadOnly.current() == snapshot, "current snapshot not kept");
                    byte[] expected = pixels(old.texture());
                    int lit = 0;
                    for (byte v : expected) if (v != 0) lit++;
                    require(lit > 100, "test snapshot stamped almost nothing: " + lit);
                    require(Arrays.equals(expected, pixels(render.texture())), "render-thread stamping changed the mask, round " + round);
                    require(Arrays.equals(expected, pixels(uploadOnly.texture())), "worker stamping changed the mask, round " + round);
                    for (int level = -3; level < 6; level++) {
                        for (int y = 0; y < CharacterShadowMask.CHUNKS; y++) {
                            for (int x = 0; x < CharacterShadowMask.CHUNKS; x++) {
                                int want = old.chunkSlots(x, y, level);
                                require(render.chunkSlots(x, y, level) == want && uploadOnly.chunkSlots(x, y, level) == want,
                                    "chunk slots differ at " + x + "," + y + " level " + level);
                            }
                        }
                    }
                    checked++;
                    // Keep the atlas region fixed and change its coverage, then submit identical coverage again.
                    // Both the changed-row upload and the unchanged-region skip must match a full upload.
                    float[] dimmed = snapshot.casters().clone();
                    for (int i = 6; i < dimmed.length; i += CharShadows.STRIDE) dimmed[i] *= 0.5f;
                    for (int repeat = 0; repeat < 2; repeat++) {
                        var changed = new CharShadows.Snapshot(snapshot.originX(), snapshot.originY(), snapshot.count(), dimmed);
                        old.update(changed);
                        render.update(changed);
                        uploadOnly.apply(builder.raster(changed));
                        byte[] full = pixels(old.texture());
                        require(Arrays.equals(full, pixels(render.texture())), "partial row upload changed mask");
                        require(Arrays.equals(full, pixels(uploadOnly.texture())), "worker partial row upload changed mask");
                        checked++;
                    }
                }
            } finally {
                GL11C.glDeleteTextures(new int[] {old.texture(), render.texture(), uploadOnly.texture()});
            }
        }
        System.out.println("PASS: character shadows stamped on a worker match render-thread stamping (" + checked
            + " snapshots at both mask resolutions, texture and chunk slots)");
    }

    // Humanoids in every pose, animals and car boxes, over several floors
    private static CharShadows.Snapshot snapshot(Random random, int count) {
        int stride = CharShadows.STRIDE;
        float[] casters = new float[count * stride];
        int[] levels = {0, 0, 1, 3, -1};
        for (int n = 0; n < count; n++) {
            int d = n * stride;
            casters[d] = 4f + random.nextFloat() * 72f;
            casters[d + 1] = 4f + random.nextFloat() * 72f;
            casters[d + 2] = levels[random.nextInt(levels.length)];
            float angle = random.nextFloat() * 6.2832f;
            casters[d + 3] = Math.round((0.4f + random.nextFloat() * 3f) * 128f) / 128f;
            casters[d + 4] = Math.round((float) Math.cos(angle) * 512f) / 512f;
            casters[d + 5] = Math.round((float) Math.sin(angle) * 512f) / 512f;
            casters[d + 6] = (random.nextBoolean() ? 1f : -1f) * (20 + random.nextInt(200)) / 255f;
            int kind = random.nextInt(5);
            if (kind == 4) {
                casters[d + 7] = -1f;
                casters[d + 8] = Math.round((float) Math.cos(angle * 0.7f) * 128f) / 128f;
                casters[d + 9] = Math.round((float) Math.sin(angle * 0.7f) * 128f) / 128f;
                casters[d + 10] = 0.8f + random.nextFloat();
                casters[d + 11] = 1.5f + random.nextFloat() * 1.5f;
            } else {
                casters[d + 7] = kind == CharShadows.ANIMAL ? 0.3f : 0.2f;
                casters[d + 8] = Math.round((float) Math.cos(angle * 1.3f) * 128f) / 128f;
                casters[d + 9] = Math.round((float) Math.sin(angle * 1.3f) * 128f) / 128f;
                casters[d + 10] = kind;
                casters[d + 11] = Math.round((0.3f + random.nextFloat() * 3f) * 128f) / 128f;
            }
        }
        return new CharShadows.Snapshot(0, 0, count, casters);
    }

    private static byte[] pixels(int texture) {
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, texture);
        int width = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_TEXTURE_WIDTH);
        int height = GL11C.glGetTexLevelParameteri(GL11C.GL_TEXTURE_2D, 0, GL11C.GL_TEXTURE_HEIGHT);
        ByteBuffer buffer = BufferUtils.createByteBuffer(width * height * 2);
        GL11C.glPixelStorei(GL11C.GL_PACK_ALIGNMENT, 1);
        GL11C.glGetTexImage(GL11C.GL_TEXTURE_2D, 0, GL30C.GL_RG, GL11C.GL_UNSIGNED_BYTE, buffer);
        GL11C.glBindTexture(GL11C.GL_TEXTURE_2D, 0);
        byte[] out = new byte[buffer.remaining()];
        buffer.get(out);
        return out;
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
