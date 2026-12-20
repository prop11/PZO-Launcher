package com.pzoptimizer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import zombie.core.textures.MipMapLevel;
import zombie.debug.DebugOptions;

/**
 * ImageData's mipmap building and alpha multiply, a row at a time.
 *
 * Stock reads and writes every colour byte through its own bounds-checked ByteBuffer call, which was two thirds of the
 * file workers' time while a save loads. I read whole rows as ints and do the same sums, so the pixels come out the
 * same. Always on. False hands the call back to stock.
 */
public final class FastMips {
    private static final class Scratch {
        int[] top = new int[0], bottom, out;

        void size(int width) {
            if (top.length >= width) return;
            top = new int[width];
            bottom = new int[width];
            out = new int[width];
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    // alpha << 8 | colour -> stock's (int)(colour * alpha / 255.0F)
    private static final byte[] MULTIPLIED = new byte[65536];

    static {
        for (int a = 0; a < 256; a++) for (int c = 0; c < 256; c++) MULTIPLIED[a << 8 | c] = (byte) (int) (c * a / 255.0F);
    }

    private FastMips() {}

    private static IntBuffer pixels(MipMapLevel level) {
        ByteBuffer b = level.getBuffer();
        if (b == null || level.width < 1 || level.height < 1 || b.limit() < level.width * level.height * 4) return null;
        return b.duplicate().position(0).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
    }

    /** scaleMipLevelMaxAlpha: the average of the 2x2 pixels that aren't fully transparent. */
    public static boolean maxAlpha(MipMapLevel parent, MipMapLevel sub, boolean keepTransparent) {
        return scale(parent, sub, true, keepTransparent);
    }

    /** scaleMipLevelAverage: the average of all 2x2 pixels. */
    public static boolean average(MipMapLevel parent, MipMapLevel sub) {
        return scale(parent, sub, false, true);
    }

    private static boolean scale(MipMapLevel parent, MipMapLevel sub, boolean skipClear, boolean keepFirst) {
        int pw = parent.width, ph = parent.height, w = sub.width, h = sub.height;
        if (w != Math.max(1, pw >> 1) || h != Math.max(1, ph >> 1)
                || DebugOptions.instance.isoSprite.worldMipmapColors.getValue()) return false;
        IntBuffer in = pixels(parent), out = pixels(sub);
        if (in == null || out == null) return false;
        Scratch s = SCRATCH.get();
        s.size(pw);
        int[] top = s.top, bottom = s.bottom, row = s.out;
        boolean right = pw > 1, below = ph > 1;
        for (int y = 0; y < h; y++) {
            in.get(y * 2 * pw, top, 0, pw);
            if (below) in.get((y * 2 + 1) * pw, bottom, 0, pw);
            for (int x = 0; x < w; x++) {
                int a = top[x * 2], b = right ? top[x * 2 + 1] : 0;
                int c = below ? bottom[x * 2] : 0, d = right && below ? bottom[x * 2 + 1] : 0;
                int n;
                if (skipClear) {
                    // Two colours fit in one int, 16 bits each
                    n = 0;
                    if (keepFirst || a >>> 24 != 0) n++;
                    else a = 0;
                    if (b >>> 24 != 0) n++;
                    else b = 0;
                    if (c >>> 24 != 0) n++;
                    else c = 0;
                    if (d >>> 24 != 0) n++;
                    else d = 0;
                    if (n == 0) {
                        row[x] = 0;
                        continue;
                    }
                } else {
                    n = (right ? 2 : 1) * (below ? 2 : 1);
                }
                int rb = (a & 0xFF00FF) + (b & 0xFF00FF) + (c & 0xFF00FF) + (d & 0xFF00FF);
                int ga = (a >>> 8 & 0xFF00FF) + (b >>> 8 & 0xFF00FF) + (c >>> 8 & 0xFF00FF) + (d >>> 8 & 0xFF00FF);
                if (n == 4) {
                    row[x] = rb >>> 2 & 0xFF00FF | (ga >>> 2 & 0xFF00FF) << 8;
                } else if (n == 1) {
                    row[x] = rb | ga << 8;
                } else {
                    row[x] = (rb & 0xFFFF) / n | (ga & 0xFFFF) / n << 8 | (rb >>> 16) / n << 16 | (ga >>> 16) / n << 24;
                }
            }
            out.put(y * w, row, 0, w);
        }
        sub.rewind();
        return true;
    }

    /** performPreMultipliedAlpha for one level. */
    public static boolean multiplyAlpha(MipMapLevel level) {
        IntBuffer pixels = pixels(level);
        if (pixels == null) return false;
        int w = level.width;
        Scratch s = SCRATCH.get();
        s.size(w);
        int[] row = s.top;
        byte[] table = MULTIPLIED;
        for (int y = 0; y < level.height; y++) {
            pixels.get(y * w, row, 0, w);
            boolean changed = false;
            for (int x = 0; x < w; x++) {
                int p = row[x], a = p >>> 24;
                if (a == 255 || p == 0) continue;
                int t = a << 8;
                row[x] = table[t | p & 255] & 255 | (table[t | p >>> 8 & 255] & 255) << 8 | (table[t | p >>> 16 & 255] & 255) << 16 | a << 24;
                changed = true;
            }
            if (changed) pixels.put(y * w, row, 0, w);
        }
        return true;
    }
}
