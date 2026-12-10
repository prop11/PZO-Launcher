package com.pzoptimizer.pzoe;

import com.pzoptimizer.PZOLogger;
import java.nio.ByteBuffer;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import zombie.core.Core;

/**
 * HDR Rendering (PZO Enhancements, H1): the world image becomes a half-float texture, so light that adds up past white
 * (fires and lamps over lit ground, muzzle flashes, overlapping glows, PZOE's light bursts) keeps its brightness until
 * the final screen pass rolls it off (screen.frag's pzoHdrTone, or AgX when that card is on). Bloom and eye adaptation
 * read the same image, so they see the real brightness too.
 *
 * The game makes the world image as RGBA8 (TextureFBO.initInternal) and makes it again on a resize; the texture id or
 * size changing is how a new one is found. Its storage is swapped in place, so the framebuffer, the game's Texture
 * object and every id other code holds stay valid. Going back to the card off restores RGBA8. A swap clears the image,
 * so the frame it happens on shows black for one frame.
 *
 * Render thread only, from ScreenPass.render.
 */
final class HdrBuffer {

    static volatile boolean wanted;

    private static int texId, texW, texH;
    private static boolean isFloat, failed;
    private static long swaps;

    private HdrBuffer() {}

    /** True while the world image is half float. */
    static boolean live() {
        return isFloat;
    }

    static boolean failed() {
        return failed;
    }

    static void frame() {
        if (!wanted && !isFloat) return;
        var fbo = Core.getInstance().getOffscreenBuffer();
        var tex = fbo == null ? null : fbo.getTexture();
        if (tex == null) return;
        int id = tex.getID(), w = tex.getWidthHW(), h = tex.getHeightHW();
        if (id <= 0 || w <= 0 || h <= 0) return;
        boolean same = id == texId && w == texW && h == texH;
        // A new image from the game starts as RGBA8 again
        if (!same) isFloat = false;
        boolean want = wanted && !failed;
        if (same && want == isFloat) return;
        if (!want && !isFloat) {
            texId = id;
            texW = w;
            texH = h;
            return;
        }
        int bound = GlGet.integer(GL11.GL_TEXTURE_BINDING_2D);
        try {
            while (GL11.glGetError() != GL11.GL_NO_ERROR) {
                // clear errors left by others so the check below is ours
            }
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            if (want) {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA16F, w, h, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (ByteBuffer) null);
            } else {
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, w, h, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            }
            int err = GL11.glGetError();
            if (err != GL11.GL_NO_ERROR && want) {
                // The driver won't do it: put the game's format back and stop trying
                failed = true;
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, w, h, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
                isFloat = false;
                PZOLogger.warn("[PZOE hdr] half-float world image refused (GL error " + err + "), HDR Rendering off");
            } else {
                isFloat = want;
                swaps++;
                if (swaps <= 4) PZOLogger.info("[PZOE hdr] world image " + w + "x" + h + " now " + (want ? "RGBA16F" : "RGBA8"));
            }
            texId = id;
            texW = w;
            texH = h;
        } finally {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, bound);
        }
    }

    static String stateText() {
        return "hdrWanted=" + (wanted ? 1 : 0) + ";hdrFloat=" + (isFloat ? 1 : 0) + ";hdrFailed=" + (failed ? 1 : 0) + ";hdrSwaps=" + swaps;
    }
}
