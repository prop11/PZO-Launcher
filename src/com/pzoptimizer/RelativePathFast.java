package com.pzoptimizer;

import java.io.File;
import java.util.Locale;

/**
 * ZomboidFileSystem.getRelativeFile(String) without the disk (JVM_FastRelativePaths).
 *
 * Stock makes the name absolute, lowercases it, turns it into a file URI and relativizes that against the game folder.
 * File.toURI asks the disk whether the path is a folder, once per name. getString and isKnownFile call it for every
 * file name they haven't seen yet, so a big mod list pays thousands of these while it loads.
 *
 * For a plain relative file name (no drive, no leading slash, a dot in the last part) the answer is just the name
 * lowercased, with "." and ".." folded away, which is what the URI route gives too when the game runs from its own
 * folder. Anything else, a ".." above the folder, or the game started from another folder goes the stock way.
 */
public final class RelativePathFast {

    public static volatile boolean active = true;

    // 0 unknown, 1 the working folder is the game folder, -1 it isn't
    private static volatile int home;

    private RelativePathFast() {}

    /** Start of getRelativeFile(String): the answer, or null for the stock way. */
    public static String relative(Object fs, String name) {
        if (!active || name == null || name.isEmpty()) return null;
        char first = name.charAt(0);
        if (first == '/' || first == '\\' || name.indexOf(':') >= 0) return null;
        int cut = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String last = name.substring(cut + 1);
        if (last.indexOf('.') < 0 || last.chars().allMatch(c -> c == '.')) return null;
        if (!atHome(fs)) return null;
        String[] parts = name.toLowerCase(Locale.ENGLISH).replace('\\', '/').split("/");
        String[] kept = new String[parts.length];
        int n = 0;
        for (String p : parts) {
            if (p.isEmpty() || p.equals(".")) continue;
            if (p.equals("..")) {
                if (n == 0) return null;
                n--;
            } else {
                kept[n++] = p;
            }
        }
        if (n == 0) return null;
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append('/');
            sb.append(kept[i]);
        }
        return sb.toString();
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, java.nio.file.Path> NORMALIZED = new java.util.concurrent.ConcurrentHashMap<>();

    /** ZomboidFileSystem.normalizeToPath, remembered: the answer only depends on the text (and the working folder). */
    public static java.nio.file.Path normalized(String path) {
        java.nio.file.Path known = NORMALIZED.get(path);
        if (known != null) return known;
        java.nio.file.Path p = java.nio.file.Path.of(java.nio.file.Path.of(path).normalize().toAbsolutePath().normalize().toString().toLowerCase());
        if (NORMALIZED.size() > 20000) NORMALIZED.clear();
        NORMALIZED.put(path, p);
        return p;
    }

    private static boolean atHome(Object fs) {
        int h = home;
        if (h != 0) return h > 0;
        synchronized (RelativePathFast.class) {
            if (home == 0) {
                try {
                    java.net.URI base = ((zombie.ZomboidFileSystem) fs).base.lowercaseUri;
                    if (base == null) return false;
                    java.net.URI here = new File(new File("").getAbsolutePath().toLowerCase(Locale.ENGLISH)).toURI();
                    home = base.equals(here) ? 1 : -1;
                    if (home < 0) PZOLogger.info("[RelativePathFast] the game runs from " + here + ", not " + base + "; file names are resolved the stock way");
                } catch (Throwable t) {
                    home = -1;
                    PZOLogger.warn("[RelativePathFast] off, stock file name lookups: " + t);
                }
            }
            return home > 0;
        }
    }
}
