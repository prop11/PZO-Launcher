package com.pzoptimizer;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPOutputStream;
import zombie.core.SpriteRenderer;
import zombie.core.sprite.GenericSpriteRenderState;
import zombie.core.sprite.SpriteRenderState;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureDraw;

/**
 * Writes a frame's draw list to Zomboid/pzo_frames/<label>_<n>.pzof.gz so two frames can be compared
 * (tests/framecapture/framediff.py). Armed by FrameCapturePatch.
 *
 * The list is copied on the game thread, because the TextureDraw slots are reused for the next frame, and written on a
 * background thread. Format (big-endian, DataOutputStream): "PZOF", version, label, frame number, player, zoom, the
 * draw type names (count, then each), then two sections (world list, then the UI list), each a count followed by one record per TextureDraw. Strings go through a
 * table: an index, or -1 followed by the new string (which takes the next index).
 */
public final class FrameCapture {

    static final int VERSION = 1;

    private static final ExecutorService WRITER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PZO-FrameCapture");
        t.setDaemon(true);
        return t;
    });
    private static int seq;

    private FrameCapture() {}

    public static void capture(Object rendererObj) {
        int left = FrameCapturePatch.framesLeft;
        FrameCapturePatch.framesLeft = Math.max(0, left - 1);
        try {
            SpriteRenderState state = ((SpriteRenderer) rendererObj).states.getPopulating();
            if (state == null) return;
            String label = FrameCapturePatch.label;
            int n = seq++;
            byte[] data = serialize(label, n, state.playerIndex, state.zoomLevel[Math.max(0, Math.min(3, state.playerIndex))], state, state.stateUi);
            File dir = ZomboidDir.sub("pzo_frames");
            WRITER.execute(() -> write(new File(dir, String.format("%s_%04d.pzof.gz", label, n)), data));
            if (left == 1) PZOLogger.info("[FrameCapture] done, files in " + dir);
        } catch (Throwable t) {
            FrameCapturePatch.framesLeft = 0;
            PZOLogger.warn("[FrameCapture] capture failed, stopped: " + t);
        }
    }

    private static void write(File f, byte[] data) {
        try {
            f.getParentFile().mkdirs();
            try (OutputStream out = new GZIPOutputStream(new FileOutputStream(f), 1 << 16)) {
                out.write(data);
            }
        } catch (IOException e) {
            PZOLogger.warn("[FrameCapture] couldn't write " + f + ": " + e);
        }
    }

    static byte[] serialize(String label, int frame, int player, float zoom, GenericSpriteRenderState world, GenericSpriteRenderState ui)
            throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1 << 20);
        DataOutputStream out = new DataOutputStream(bytes);
        Map<String, Integer> strings = new HashMap<>();
        out.writeBytes("PZOF");
        out.writeInt(VERSION);
        out.writeUTF(label);
        out.writeInt(frame);
        out.writeInt(player);
        out.writeFloat(zoom);
        TextureDraw.Type[] types = TextureDraw.Type.values();
        out.writeShort(types.length);
        for (TextureDraw.Type t : types) out.writeUTF(t.name());
        section(out, strings, world);
        section(out, strings, ui);
        out.flush();
        return bytes.toByteArray();
    }

    private static void section(DataOutputStream out, Map<String, Integer> strings, GenericSpriteRenderState s) throws IOException {
        if (s == null) {
            out.writeInt(0);
            return;
        }
        int n = Math.min(s.numSprites, Math.min(s.sprite.length, s.style.length));
        out.writeInt(n);
        for (int i = 0; i < n; i++) {
            TextureDraw d = s.sprite[i];
            if (d == null) {
                out.writeByte(-1);
                continue;
            }
            record(out, strings, d, s.style[i]);
        }
    }

    static void record(DataOutputStream out, Map<String, Integer> strings, TextureDraw d, Object style) throws IOException {
        out.writeByte(d.type == null ? -2 : d.type.ordinal());
        out.writeByte((d.flipped ? 1 : 0) | (d.singleCol ? 2 : 0));
        out.writeInt(d.a);
        out.writeInt(d.b);
        out.writeInt(d.c);
        out.writeInt(d.d);
        out.writeFloat(d.f1);
        out.writeInt(d.col0);
        out.writeInt(d.col1);
        out.writeInt(d.col2);
        out.writeInt(d.col3);
        float[] f = {d.x0, d.x1, d.x2, d.x3, d.y0, d.y1, d.y2, d.y3, d.u0, d.u1, d.u2, d.u3, d.v0, d.v1, d.v2, d.v3, d.z, d.chunkDepth,
            d.tex1U0, d.tex1U1, d.tex1U2, d.tex1U3, d.tex1V0, d.tex1V1, d.tex1V2, d.tex1V3,
            d.tex2U0, d.tex2U1, d.tex2U2, d.tex2U3, d.tex2V0, d.tex2V1, d.tex2V2, d.tex2V3};
        for (float v : f) out.writeFloat(v);
        out.writeInt(d.tex1Col0);
        out.writeInt(d.tex1Col1);
        out.writeInt(d.tex1Col2);
        out.writeInt(d.tex1Col3);
        out.writeByte(d.useAttribArray);
        str(out, strings, texName(d.tex));
        str(out, strings, texName(d.tex1));
        str(out, strings, texName(d.tex2));
        float[] vars = d.vars;
        out.writeShort(vars == null ? -1 : Math.min(vars.length, Short.MAX_VALUE));
        if (vars != null) for (int i = 0; i < Math.min(vars.length, Short.MAX_VALUE); i++) out.writeFloat(vars[i]);
        str(out, strings, d.drawer == null ? null : d.drawer.getClass().getName());
        str(out, strings, style == null ? null : style.getClass().getName());
    }

    private static String texName(Texture t) {
        if (t == null) return null;
        String name = t.getName();
        return name != null ? name : "#" + t.getID();
    }

    private static void str(DataOutputStream out, Map<String, Integer> strings, String s) throws IOException {
        if (s == null) {
            out.writeInt(-2);
            return;
        }
        Integer id = strings.get(s);
        if (id != null) {
            out.writeInt(id);
            return;
        }
        strings.put(s, strings.size());
        out.writeInt(-1);
        out.writeUTF(s.length() > 20000 ? s.substring(0, 20000) : s);
    }
}
