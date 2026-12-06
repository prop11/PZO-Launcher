package com.pzoptimizer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Random;
import java.util.zip.GZIPOutputStream;
import zombie.core.sprite.SpriteRenderStateUI;
import zombie.core.textures.TextureDraw;

/**
 * Writes synthetic frames with FrameCapture.serialize for run.py to diff: two identical, one with a single changed
 * field, one with a draw missing. Also reports whether the SpriteRenderer patch verified.
 */
public final class CaptureCheck {
    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        dir.mkdirs();
        boolean ok = CaptureAgent.failure == null && CaptureAgent.patched;
        System.out.println((ok ? "ok   " : "FAIL ") + "SpriteRenderer.pushFrameDown patched and verified"
            + (CaptureAgent.failure == null ? "" : " (" + CaptureAgent.failure + ")"));
        write(new File(dir, "a.pzof.gz"), frame(-1, -1));
        write(new File(dir, "b.pzof.gz"), frame(-1, -1));
        write(new File(dir, "changed.pzof.gz"), frame(1234, -1));
        write(new File(dir, "missing.pzof.gz"), frame(-1, 777));
        System.exit(ok ? 0 : 1);
    }

    static SpriteRenderStateUI state(int changeAt, int dropAt) {
        SpriteRenderStateUI s = new SpriteRenderStateUI(0);
        Random r = new Random(5);
        int n = 3000;
        s.sprite = new TextureDraw[n];
        s.style = new zombie.core.Styles.Style[n];
        int j = 0;
        TextureDraw.Type[] types = TextureDraw.Type.values();
        for (int i = 0; i < n; i++) {
            TextureDraw d = new TextureDraw();
            d.type = i % 10 == 0 ? types[r.nextInt(types.length)] : TextureDraw.Type.glDraw;
            d.x0 = r.nextFloat() * 1920; d.y0 = r.nextFloat() * 1080; d.x1 = d.x0 + 64; d.y2 = d.y0 + 128;
            d.u1 = 1; d.v2 = 1; d.col0 = r.nextInt(); d.z = r.nextFloat(); d.a = r.nextInt(5);
            if (i % 50 == 0) d.vars = new float[] {r.nextFloat(), r.nextFloat()};
            if (i == changeAt) d.col0 ^= 0x00FF0000;
            if (i == dropAt) continue;
            s.sprite[j++] = d;
        }
        s.numSprites = j;
        return s;
    }

    static byte[] frame(int changeAt, int dropAt) throws Exception {
        return FrameCapture.serialize("test", 0, 0, 1f, state(changeAt, dropAt), new SpriteRenderStateUI(1));
    }

    static void write(File f, byte[] data) throws Exception {
        try (OutputStream out = new GZIPOutputStream(new FileOutputStream(f))) {
            out.write(data);
        }
    }
}
