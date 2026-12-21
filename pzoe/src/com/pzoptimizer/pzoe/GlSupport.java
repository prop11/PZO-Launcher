package com.pzoptimizer.pzoe;

import com.pzoptimizer.PZOLogger;
import org.lwjglx.opengl.Display;

/**
 * Whether PZOE's own drawing passes can run. macOS gives the game an OpenGL 2.1 context, where LWJGL never loads the
 * GL 3 functions and calling one ends the whole process, so no catch block helps. Every pass that calls them has to
 * ask here first (tests/glguard checks that). Same rule as the game's Core.getUseOpenGL21. Any thread.
 */
final class GlSupport {

    private static volatile boolean told;

    private GlSupport() {}

    static boolean modern() {
        var caps = Display.capabilities;
        if (caps == null) return false;
        if (caps.OpenGL33) return true;
        if (!told) {
            told = true;
            PZOLogger.info("[PZOE] this graphics driver has no OpenGL 3.3, effects that need their own drawing passes stay off");
        }
        return false;
    }
}
