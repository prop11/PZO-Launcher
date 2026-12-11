package com.pzoptimizer;

import java.io.File;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Texture names that were missing last session go straight into the game's "missing" list (JVM_KnownMissingTextures).
 *
 * When Texture.getSharedTexture can't find a file name in the packs or the mod file map, it checks the disk for it,
 * then remembers the miss in Texture.nullTextures until the list is cleared (a mod change or a Lua reset). Every
 * session pays that disk check again for each missing name, in the frame that first asks for it (a mod's item icon,
 * a clothing texture). Big mod lists ask for hundreds.
 *
 * The names with a file extension from nullTextures go into Zomboid/PZO/missing_textures.txt, kept per mod list. Once
 * a save has loaded, a background thread checks each listed name is still not a file, then on the game thread I check
 * it's still in no pack and not loaded, and only then add it. A name that has since become a file or a pack texture
 * is left out, so the game finds it as before.
 */
public final class KnownMissingTextures {

    public static volatile boolean active = true;

    private static final int MAX_NAMES = 20_000;
    private static final long SAVE_EVERY_MS = 300_000L;

    private static final Set<String> listed = new HashSet<>();
    private static volatile String key;
    private static volatile Thread worker;
    private static volatile int seeded, stale;
    private static Field sharedTable;

    private KnownMissingTextures() {}

    /** Game thread, once a save has loaded. */
    public static void worldLoaded() {
        if (!active || zombie.network.GameServer.server) return;
        try {
            key = modKey();
        } catch (Throwable t) {
            return;
        }
        if (worker != null) return;
        Thread t = new Thread(KnownMissingTextures::run, "PZO-MissingTextures");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        worker = t;
        t.start();
    }

    private static void run() {
        try {
            seed();
            while (true) {
                Thread.sleep(SAVE_EVERY_MS);
                if (active) save();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            PZOLogger.warn("[KnownMissingTextures] stopped: " + t);
        }
    }

    private static void seed() throws Throwable {
        String k = key;
        List<String> names = read(k);
        if (names.isEmpty()) return;
        long t0 = System.nanoTime();
        List<String> gone = new ArrayList<>();
        var fs = zombie.ZomboidFileSystem.instance;
        for (String name : names) {
            if (!active) return;
            // getString hands back the same object when no mod or game file has that name
            String path = fs.getString(name);
            if (path == name && !new File(path).exists()) gone.add(name);
        }
        List<String> confirmed = gone;
        int added = GameThreadQueue.runOnGameThread(() -> add(confirmed));
        seeded = added;
        stale = names.size() - added;
        PZOLogger.info(String.format("[KnownMissingTextures] %d of %d texture names known to be missing, checked in %.0f ms off the game thread",
            added, names.size(), (System.nanoTime() - t0) / 1e6));
    }

    // Game thread: the same lookups the game makes before it goes to the disk
    private static int add(List<String> names) throws Exception {
        if (!key.equals(modKey())) return 0;
        Map<?, ?> shared = sharedTable();
        var nulls = zombie.core.textures.Texture.nullTextures;
        var packs = zombie.GameWindow.texturePackTextures;
        var subs = zombie.core.textures.TexturePackPage.subTextureMap;
        var bucket = zombie.core.bucket.BucketManager.Shared();
        int n = 0;
        for (String name : names) {
            String sub = name.replace("\\", "/");
            if (sub.endsWith(".png")) sub = sub.substring(0, sub.lastIndexOf('.'));
            sub = sub.substring(sub.lastIndexOf('/') + 1);
            if (shared.containsKey(name) || subs.containsKey(sub) || subs.containsKey(name) || packs.containsKey(sub)
                    || packs.containsKey(name) || bucket.HasTexture(name)) continue;
            if (nulls.add(name)) n++;
            synchronized (listed) {
                listed.add(name);
            }
        }
        return n;
    }

    private static Map<?, ?> sharedTable() throws Exception {
        if (sharedTable == null) {
            Field f = zombie.core.textures.Texture.class.getDeclaredField("s_sharedTextureTable");
            f.setAccessible(true);
            sharedTable = f;
        }
        return (Map<?, ?>) sharedTable.get(null);
    }

    private static void save() throws Throwable {
        String k = key;
        if (k == null) return;
        Set<String> now = GameThreadQueue.runOnGameThread(() -> {
            if (!k.equals(modKey())) return null;
            Set<String> out = new TreeSet<>();
            try {
                for (String s : zombie.core.textures.Texture.nullTextures) {
                    if (s.indexOf('.') >= 0 && !s.endsWith(".txt")) out.add(s);
                }
            } catch (ConcurrentModificationException busy) {
                return null;
            }
            return out;
        });
        if (now == null) return;
        TreeSet<String> all = new TreeSet<>(read(k));
        all.addAll(now);
        if (all.isEmpty()) return;
        List<String> lines = new ArrayList<>(Math.min(all.size(), MAX_NAMES) + 1);
        lines.add(stamp(k));
        for (String s : all) {
            if (lines.size() > MAX_NAMES) break;
            lines.add(s);
        }
        File f = file();
        File tmp = new File(f.getPath() + ".tmp");
        Files.write(tmp.toPath(), lines, StandardCharsets.UTF_8);
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static List<String> read(String k) {
        List<String> out = new ArrayList<>();
        try {
            File f = file();
            if (!f.isFile()) return out;
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            if (lines.isEmpty() || !lines.get(0).equals(stamp(k))) return out;
            for (int i = 1; i < lines.size() && out.size() < MAX_NAMES; i++) {
                String s = lines.get(i);
                if (!s.isEmpty() && s.indexOf('.') >= 0) out.add(s);
            }
        } catch (Throwable t) {
            PZOLogger.warn("[KnownMissingTextures] could not read the list: " + t);
        }
        return out;
    }

    private static File file() {
        File dir = ZomboidDir.sub("PZO");
        dir.mkdirs();
        return new File(dir, "missing_textures.txt");
    }

    // A name missing with one mod list can be there with another
    private static String modKey() {
        List<String> ids = zombie.ZomboidFileSystem.instance.getModIDs();
        return Integer.toHexString(String.join("\n", ids).hashCode()) + "-" + ids.size();
    }

    private static String stamp(String k) {
        return "# mods " + k;
    }

    public static String summary() {
        return "seeded=" + seeded + " stale=" + stale;
    }
}
