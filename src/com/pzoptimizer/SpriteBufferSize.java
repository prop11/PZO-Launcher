package com.pzoptimizer;

/**
 * Size of one Ahri sprite buffer (JVM_AhriSpriteBuffer, 0 = Auto). The ring has 128 of them plus their index buffers:
 * about 9 MB at 64 KB, 17 MB at 128 KB and 35 MB at 256 KB. S.AhriSpriteBufferFor in MPOptim_SettingsRegistry.lua
 * shows the same choice on the settings screen.
 */
final class SpriteBufferSize {

    private SpriteBufferSize() {}

    // Cards report a bit more or less than the number on the box, so the limits sit between the sizes sold
    static int auto(long vramMb, boolean integrated) {
        if (integrated) return 64;
        if (vramMb <= 0) return 128;
        return vramMb <= 4500 ? 64 : vramMb <= 6500 ? 128 : 256;
    }

    /** A saved value, or Auto for anything the setting doesn't offer. */
    static int valid(long kb) {
        return kb == 64 || kb == 128 || kb == 256 ? (int) kb : 0;
    }

    static long vramMb(String summary) {
        for (String part : summary == null ? new String[0] : summary.split(";")) {
            if (!part.startsWith("vramMb=")) continue;
            try {
                return Long.parseLong(part.substring(7).trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }
}
