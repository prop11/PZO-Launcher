package com.pzoptimizer.alife;

import com.pzoptimizer.PZOLogger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * The A-Life files whose behaviour PZOAmodOptim copies or patches, each pinned to the SHA-256 of one release
 * (LF line endings). A file that doesn't match its pin keeps the original Lua and the features that rely on it stay
 * off, so an A-Life update can only switch parts off, never break them. tools/check_pins.py lists which pins a new
 * A-Life release still matches.
 */
final class SourcePins {
    static final int PERCEPTION = 0, APPROACH = 1, HANDLERS = 2, FENCE = 3, HORDE = 4, SEATS = 5, SPEED = 6,
        SQUARE_LOAD = 7;

    static final String[] FILES = {
        "media/lua/server/projectalife/senses/alifeperception.lua",
        "media/lua/server/projectalife/combat/alifecombatapproach.lua",
        "media/lua/shared/projectalife/core/alifehandlers.lua",
        "media/lua/shared/projectalife/shells/alifeaifence.lua",
        "media/lua/client/projectalife/combat/alifehorderelations.lua",
        "media/lua/shared/projectalife/driving/alifedrivingseats.lua",
        "media/lua/server/projectalife/outposts/alifeoutpostspeed.lua",
        "media/lua/shared/projectalife/core/alifesquareload.lua",
    };

    // A-Life 1.5.4 (the first two are unchanged since 1.5.3)
    static final String[] SHA = {
        "2cb1b00da51023e1bdfbaa22351fdc042b4ea81cf7e9076cd2df8cd2b06cbc13",
        "a9d54cc9f768fb9f06085d02a1372ea2374dac9102a42c91595e825a734315a8",
        "7c4f9d464568204ef07fca1eea9a203dcde599ad18cc91f537d590dbc75e6124",
        "c334575b53f3e0c5f0bc652a0a5de392734bdff8fbd720b43b772991b6ecd936",
        "fdfec7fc1f1315750b8676f48ef0e7171318db9f19a8d5f452136ee815cd8e73",
        "e7dbfdb2a6e93ee110c21cd893a1e4a908d42dbed5299152cdcb6a2cc0a473a9",
        "29479644888e49e08ce364bdfa66c0ec9f72f81e77770d095b6234fbbf225407",
        "a966f3647ad91ab80904946395fd8c01a69039f7f393101d53a2e11a6b62a1bb",
    };

    private static final boolean[] matched = new boolean[FILES.length];

    private SourcePins() {}

    static boolean ok(int file) {
        return matched[file];
    }

    /** Which pinned file this path is, or -1. */
    static int of(String path) {
        if (path == null) return -1;
        String p = path.replace('\\', '/');
        for (int i = 0; i < FILES.length; i++) {
            String file = FILES[i];
            int start = p.length() - file.length();
            if (start >= 0 && (start == 0 || p.charAt(start - 1) == '/') && p.regionMatches(true, start, file, 0, file.length())) {
                return i;
            }
        }
        return -1;
    }

    /** Records whether the loaded source matches its pin. The source must already have LF line endings. */
    static boolean check(int file, String normalized, String path) {
        boolean ok = SHA[file].equals(sha256(normalized));
        if (!ok) PZOLogger.info("[PZOAmodOptim] Using original Lua for changed source: " + path);
        matched[file] = ok;
        return ok;
    }

    static String sha256(String source) {
        try {
            byte[] bytes = source.getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** For tests. */
    static void set(int file, boolean ok) {
        matched[file] = ok;
    }
}
