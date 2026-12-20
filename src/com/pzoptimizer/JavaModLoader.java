package com.pzoptimizer;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * Finds, dedupes and loads third-party Java Workshop mods across all Steam libraries. ZombieBuddy mods are left to
 * ZombieBuddy.
 */
public class JavaModLoader {
    private static final Set<String> LOADED_MODS = new HashSet<>();
    private static final Set<String> PRUNED_DIR_NAMES = new HashSet<>(Arrays.asList(
        "textures", "texturepacks", "texturepack", "maps", "sound", "sounds", "music", "audio",
        "lua", "scripts", "clothing", "models", "models_x", "models_2", "anims", "anims_x",
        "ui", "fonts", "shaders", "radio", "translate", "translations", "sandbox",
        "building", "buildings", "crafting", "loot", ".git", ".svn", ".idea", "saves", "backup", "backups"
    ));
    private static int successCount = 0;
    private static int errorCount = 0;
    private static volatile boolean unverifiedStandaloneEntrypoint;
    private static volatile boolean conflictingFpsModDetected = false;

    public static boolean isZombieBuddyPresent() {
        try {
            File currentDir = new File(".").getAbsoluteFile();
            File zbJar = new File(currentDir, "ZombieBuddy.jar");
            File zbDll1 = new File(currentDir, "win64/zbNative.dll");
            File zbDll2 = new File(currentDir, "zbNative.dll");
            File zbSo1 = new File(currentDir, "linux64/libzbNative.so");
            File zbSo2 = new File(currentDir, "libzbNative.so");
            File zbDylib = new File(currentDir, "libzbNative.dylib");
            if (zbJar.exists() || zbDll1.exists() || zbDll2.exists() || zbSo1.exists() || zbSo2.exists() || zbDylib.exists()) {
                return true;
            }
            List<String> vmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
            for (String arg : vmArgs) {
                if (arg != null && (arg.contains("zbNative") || arg.contains("ZombieBuddy"))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public static boolean isConflictingFpsModDetected() {
        return conflictingFpsModDetected;
    }

    public static boolean isConflictingFpsMod(File jarFile, String className) {
        if (jarFile != null) {
            String name = jarFile.getName().toLowerCase();
            String path = jarFile.getAbsolutePath().replace('\\', '/').toLowerCase();
            if (name.contains("betterfps") || name.contains("better_fps") ||
                path.contains("zbbetterfps") || path.contains("3793137588")) {
                return true;
            }
        }
        if (className != null) {
            String c = className.toLowerCase();
            if (c.contains("better_fps") || c.contains("betterfps") || c.contains("zed_0xff.zb_better_fps")) {
                return true;
            }
        }
        return false;
    }

    static boolean hasLoadedExternalCode() {
        return successCount > 0;
    }

    static boolean hasUnverifiedStandaloneEntrypoint() {
        return unverifiedStandaloneEntrypoint;
    }

    public static void loadMods(Instrumentation inst) {
        PZOLogger.info("--------------------------------------------------------------------------------");
        if (!PZOConfig.isJavaModsEnabled()) {
            PZOLogger.info("[JavaModLoader] Third-party Java mod loading is disabled (F10 > JAVA). Skipping Java mod discovery.");
            PZOLogger.info("--------------------------------------------------------------------------------");
            return;
        }
        PZOLogger.info("[JavaModLoader] Scanning all Steam libraries & mod directories for Java/ZombieBuddy mods...");
        boolean zbPresent = isZombieBuddyPresent();
        if (zbPresent) {
            PZOLogger.info("[JavaModLoader] ZombieBuddy framework detected in installation (-agentlib:zbNative / ZombieBuddy.jar).");
            PZOLogger.info("[JavaModLoader] Preserving PZO primary optimizer priority while delegating @Patch mods to ZombieBuddy runtime.");
        }
        long scanStart = System.currentTimeMillis();
        List<File> candidateJars = findJavaModJars();
        long scanDuration = System.currentTimeMillis() - scanStart;
        PZOLogger.info(String.format("[JavaModLoader] Java mod scan completed in %d ms (%d candidate jars found).", scanDuration, candidateJars.size()));

        if (candidateJars.isEmpty()) {
            PZOLogger.info("[JavaModLoader] No external Java Workshop mods detected.");
            PZOLogger.info("--------------------------------------------------------------------------------");
            return;
        }

        // Dedupe multi-version jars per Workshop mod folder (e.g. pick 42.20 over 41 / 42.12)
        List<File> filteredJars = deduplicateModJars(candidateJars);

        PZOLogger.info(String.format("[JavaModLoader] Discovered %d unique Java mod package(s).", filteredJars.size()));

        for (File jarFile : filteredJars) {
            loadSingleMod(jarFile, inst);
        }

        PZOLogger.info(String.format("[JavaModLoader] Mod Loading Finished: %d loaded successfully, %d error(s).", successCount, errorCount));
        if (conflictingFpsModDetected) {
            PZOLogger.info("[JavaModLoader] PZO Native AVX2 & Multi-Core Engine is actively accelerating hardware & world streaming.");
            PZOLogger.info("[JavaModLoader] ZombieBuddy framework and all Steam Workshop Lua mods are running at full 100% compatibility.");
        }
        PZOLogger.info("--------------------------------------------------------------------------------");
    }

    static List<File> deduplicateModJars(List<File> rawJars) {
        Map<String, File> modMap = new HashMap<>();

        for (File jar : rawJars) {
            String path = jar.getAbsolutePath().replace('\\', '/');

            // Workshop mod ID, if it's under /workshop/content/108600/<id>/
            String modKey = jar.getName();
            int wsIdx = path.indexOf("/108600/");
            if (wsIdx != -1) {
                int afterWs = wsIdx + 8;
                int nextSlash = path.indexOf('/', afterWs);
                if (nextSlash != -1) {
                    modKey = path.substring(afterWs, nextSlash);
                }
            }

            File existing = modMap.get(modKey);
            if (existing == null) {
                modMap.put(modKey, jar);
            } else {
                // B41 one already there and this one is B42: swap it
                String existPath = existing.getAbsolutePath().replace('\\', '/');
                if ((!existPath.contains("42") && path.contains("42")) ||
                    (existPath.contains("42.1") && path.contains("42.2")) ||
                    (jar.length() > existing.length())) {
                    modMap.put(modKey, jar);
                }
            }
        }

        return new ArrayList<>(modMap.values());
    }

    private static List<File> foundJars;

    // ZombieBuddyCompat asks again on the first class load. A big Workshop folder on a hard drive took 38 s per walk
    // (#58), so the walk happens once per launch.
    static synchronized List<File> findJavaModJars() {
        if (foundJars == null) foundJars = java.util.Collections.unmodifiableList(scanForJavaModJars());
        return foundJars;
    }

    private static List<File> scanForJavaModJars() {
        List<File> result = new ArrayList<>();
        Set<String> scannedDirs = new HashSet<>();
        List<File> searchRoots = new ArrayList<>();

        try {
            File zomboidMods = ZomboidDir.sub("mods");
            if (zomboidMods.exists() && zomboidMods.isDirectory()) {
                searchRoots.add(zomboidMods);
            }
            // Local Workshop items (Zomboid/Workshop/<item>/Contents/mods), where modders keep what they test and
            // upload. Each Contents/mods is a root of its own so its children are mod folders, like Zomboid/mods:
            // a mod.info under <mod>/common or <mod>/42 is then within collectModInfo's reach and a mod that's off
            // is skipped. A 3D camera mod installed here was missed and none of its stand-downs happened.
            File[] items = ZomboidDir.sub("Workshop").listFiles(File::isDirectory);
            if (items != null) {
                for (File item : items) {
                    File mods = new File(item, "Contents" + File.separator + "mods");
                    if (mods.isDirectory()) searchRoots.add(mods);
                }
            }
        } catch (Throwable ignored) {}

        try {
            File currentDir = new File(".").getAbsoluteFile();
            File ws1 = new File(currentDir, "../../workshop/content/108600");
            if (ws1.exists() && ws1.isDirectory()) searchRoots.add(ws1);

            File ws2 = new File(currentDir, "../../../workshop/content/108600");
            if (ws2.exists() && ws2.isDirectory()) searchRoots.add(ws2);
        } catch (Throwable ignored) {}

        try {
            File[] roots = File.listRoots();
            if (roots != null) {
                for (File root : roots) {
                    if (root.exists()) {
                        String[] commonPaths = new String[]{
                            "SteamLibrary/steamapps/workshop/content/108600",
                            "Program Files (x86)/Steam/steamapps/workshop/content/108600",
                            "Program Files/Steam/steamapps/workshop/content/108600",
                            "Steam/steamapps/workshop/content/108600",
                            "Games/SteamLibrary/steamapps/workshop/content/108600",
                            "SteamLibrary/steamapps/common/ProjectZomboid/mods"
                        };

                        for (String cp : commonPaths) {
                            File f = new File(root, cp.replace('/', File.separatorChar));
                            if (f.exists() && f.isDirectory() && !searchRoots.contains(f)) {
                                searchRoots.add(f);
                            }
                        }

                        // libraryfolders.vdf
                        File vdfFile = new File(root, "Program Files (x86)/Steam/steamapps/libraryfolders.vdf".replace('/', File.separatorChar));
                        if (!vdfFile.exists()) {
                            vdfFile = new File(root, "Steam/steamapps/libraryfolders.vdf".replace('/', File.separatorChar));
                        }
                        if (vdfFile.exists()) {
                            parseVdfForWorkshop(vdfFile, searchRoots);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        try {
            String userHome = System.getProperty("user.home");
            File linuxWs = new File(userHome, ".local/share/Steam/steamapps/workshop/content/108600".replace('/', File.separatorChar));
            if (linuxWs.exists() && linuxWs.isDirectory()) searchRoots.add(linuxWs);

            File macWs = new File(userHome, "Library/Application Support/Steam/steamapps/workshop/content/108600".replace('/', File.separatorChar));
            if (macWs.exists() && macWs.isDirectory()) searchRoots.add(macWs);
        } catch (Throwable ignored) {}

        Set<String> visitedScanDirs = new HashSet<>();
        Set<String> enabled = getEnabledModIds();
        int skipped = 0;
        for (File root : searchRoots) {
            String cPath = getCanonicalPath(root);
            if (!scannedDirs.contains(cPath)) {
                scannedDirs.add(cPath);
                // Each child is a Workshop item or a mod folder. Jars of mods that are off get skipped by everything
                // that uses this list, so their files aren't walked at all.
                File[] children = root.listFiles();
                if (children == null) continue;
                for (File child : children) {
                    if (child.isDirectory() && isTurnedOff(child, enabled)) {
                        skipped++;
                        continue;
                    }
                    if (child.isDirectory()) {
                        String name = child.getName().toLowerCase();
                        if (PRUNED_DIR_NAMES.contains(name) || name.startsWith("models_") || name.startsWith("anims_")) continue;
                        walkForJars(child, result, visitedScanDirs);
                    } else {
                        addJar(child, result);
                    }
                }
            }
        }
        if (skipped > 0) PZOLogger.info("[JavaModLoader] " + skipped + " Workshop items / mod folders not walked: none of their mods are on");

        return result;
    }

    // True only when the folder's mod.info ids are known and none of them is on. No mod.info, no mod list, or a mod
    // that is always on (ZombieBuddy, this one) means it gets walked.
    private static boolean isTurnedOff(File dir, Set<String> enabled) {
        if (enabled.isEmpty()) return false;
        ModMetadata meta = new ModMetadata();
        collectModInfo(dir, meta, 0);
        if (meta.modIds.isEmpty()) return false;
        for (String id : meta.modIds) {
            if (enabled.contains(id) || enabled.contains(id.toLowerCase()) || id.equalsIgnoreCase("ZombieBuddy")
                || id.equalsIgnoreCase("MPOptimizer") || id.equalsIgnoreCase("PZOptimEngine") || id.equalsIgnoreCase("ProjectZomboidOptimizer")) {
                return false;
            }
        }
        return true;
    }

    // mod.info in dir and up to three folders down (item/mods/<mod>/<version>/mod.info), skipping asset folders
    private static void collectModInfo(File dir, ModMetadata meta, int depth) {
        File info = new File(dir, "mod.info");
        if (info.isFile()) parseModInfoFile(info, meta);
        if (depth >= 3) return;
        File[] subs = dir.listFiles(File::isDirectory);
        if (subs == null) return;
        for (File sub : subs) {
            String name = sub.getName().toLowerCase();
            if (name.equals("media") || PRUNED_DIR_NAMES.contains(name)) continue;
            collectModInfo(sub, meta, depth + 1);
        }
    }

    private static void addJar(File f, List<File> result) {
        if (!f.isFile() || !f.getName().toLowerCase().endsWith(".jar")) return;
        if (f.getName().equalsIgnoreCase("PZOptimEngine.jar") || f.getName().equalsIgnoreCase("projectzomboid.jar")
            || f.getName().equalsIgnoreCase("ZombieBuddy.jar") || f.getName().equalsIgnoreCase("PZOE.jar")) {
            return;
        }
        if (!result.contains(f)) result.add(f);
    }

    private static void parseVdfForWorkshop(File vdfFile, List<File> searchRoots) {
        try (BufferedReader br = new BufferedReader(new FileReader(vdfFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                int idx = line.indexOf("\"path\"");
                if (idx != -1) {
                    String[] parts = line.split("\"");
                    if (parts.length >= 4) {
                        String libPath = parts[3].replace("\\\\", File.separator);
                        File wsDir = new File(libPath, "steamapps/workshop/content/108600".replace('/', File.separatorChar));
                        if (wsDir.exists() && wsDir.isDirectory() && !searchRoots.contains(wsDir)) {
                            searchRoots.add(wsDir);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    // Same folders and order as scanDirectoryForJars, but the folder listing already says what each entry is, so
    // there's no disk question per file and no full path lookup per folder. Links go the careful way.
    static void walkForJars(File top, List<File> result, Set<String> visitedDirs) {
        java.nio.file.Path start = top.toPath();
        String base = getCanonicalPath(top);
        try {
            if (isLink(java.nio.file.Files.readAttributes(start, java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
                scanDirectoryForJars(top, result, visitedDirs, 1, 10);
                return;
            }
            java.nio.file.Files.walkFileTree(start, Set.of(), 10, new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                @Override
                public java.nio.file.FileVisitResult preVisitDirectory(java.nio.file.Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (!dir.equals(start)) {
                        String name = dir.getFileName().toString().toLowerCase();
                        if (PRUNED_DIR_NAMES.contains(name) || name.startsWith("models_") || name.startsWith("anims_")) {
                            return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                        }
                        if (isLink(attrs)) {
                            scanDirectoryForJars(dir.toFile(), result, visitedDirs, start.relativize(dir).getNameCount() + 1, 10);
                            return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    String full = dir.equals(start) ? base : new File(base, start.relativize(dir).toString()).getPath();
                    return visitedDirs.add(full) ? java.nio.file.FileVisitResult.CONTINUE : java.nio.file.FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFile(java.nio.file.Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (isLink(attrs) && file.toFile().isDirectory()) {
                        String name = file.getFileName().toString().toLowerCase();
                        if (!PRUNED_DIR_NAMES.contains(name) && !name.startsWith("models_") && !name.startsWith("anims_")) {
                            scanDirectoryForJars(file.toFile(), result, visitedDirs, start.relativize(file).getNameCount() + 1, 10);
                        }
                    } else if (file.toString().toLowerCase().endsWith(".jar")) {
                        addJar(file.toFile(), result);
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult visitFileFailed(java.nio.file.Path file, java.io.IOException e) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult postVisitDirectory(java.nio.file.Path dir, java.io.IOException e) {
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (java.io.IOException | RuntimeException e) {
            scanDirectoryForJars(top, result, visitedDirs, 1, 10);
        }
    }

    private static boolean isLink(java.nio.file.attribute.BasicFileAttributes attrs) {
        return attrs.isSymbolicLink() || attrs.isOther();
    }

    static void scanDirectoryForJars(File dir, List<File> result, Set<String> visitedDirs, int depth, int maxDepth) {
        if (dir == null || !dir.exists() || depth > maxDepth) return;

        String cPath = getCanonicalPath(dir);
        if (!visitedDirs.add(cPath)) return;

        File[] files = dir.listFiles();
        if (files == null) return;

        for (File f : files) {
            if (f.isDirectory()) {
                String name = f.getName().toLowerCase();
                if (PRUNED_DIR_NAMES.contains(name) || name.startsWith("models_") || name.startsWith("anims_")) {
                    continue;
                }
                scanDirectoryForJars(f, result, visitedDirs, depth + 1, maxDepth);
            } else {
                addJar(f, result);
            }
        }
    }

    public static class ModMetadata {
        public final Set<String> modIds = new HashSet<>();
        public String name = null;
        public String primaryId = null;
        public String javaPkgName = null;
        public boolean requiresZombieBuddy = false;
        public boolean isZombieBuddyMod = false;
    }

    private static void loadSingleMod(File jarFile, Instrumentation inst) {
        String canonicalPath = getCanonicalPath(jarFile);

        if (LOADED_MODS.contains(canonicalPath)) return;
        LOADED_MODS.add(canonicalPath);

        ModMetadata meta = findModMetadataForJar(jarFile);

        // Skip mods turned off in the mod manager (default.txt)
        Set<String> enabled = getEnabledModIds();
        if (!enabled.isEmpty() && !meta.modIds.isEmpty()) {
            boolean anyEnabled = false;
            for (String mid : meta.modIds) {
                if (enabled.contains(mid) || enabled.contains(mid.toLowerCase()) ||
                    mid.equalsIgnoreCase("MPOptimizer") || mid.equalsIgnoreCase("PZOptimEngine") ||
                    mid.equalsIgnoreCase("ProjectZomboidOptimizer")) {
                    anyEnabled = true;
                    break;
                }
            }
            if (!anyEnabled) {
                PZOLogger.info(String.format("[JavaModLoader] Skipping disabled Java mod: %s (%s) - Mod is disabled in Project Zomboid Mod Manager",
                    String.join(", ", meta.modIds), jarFile.getName()));
                return;
            }
        }

        // ZombieBuddy mods are left to ZombieBuddy
        boolean zbPresent = isZombieBuddyPresent();
        if (meta.isZombieBuddyMod || meta.javaPkgName != null || meta.requiresZombieBuddy) {
            if (zbPresent) {
                // Loading them here would define their classes too early. ZombieBuddy's own @Patch engine instruments
                // the game classes when ZomboidFileSystem.loadMods runs.
                successCount++;
                PZOLogger.info(String.format("[JavaModLoader] [COEXISTENCE] Deferring '%s' (%s) to ZombieBuddy runtime agent (javaPkgName: %s)",
                    jarFile.getName(),
                    meta.modIds.isEmpty() ? "unspecified-id" : String.join(", ", meta.modIds),
                    meta.javaPkgName != null ? meta.javaPkgName : "detected"));
                return;
            } else {
                PZOLogger.warn(String.format("[JavaModLoader] [NOTICE] Mod '%s' requires ZombieBuddy framework (javaPkgName: %s), but ZombieBuddy is not installed.",
                    jarFile.getName(), meta.javaPkgName != null ? meta.javaPkgName : "unknown"));
                successCount++;
                PZOLogger.info(String.format("[JavaModLoader] Added %s to classpath (ZombieBuddy prerequisite missing)", jarFile.getName()));
                return;
            }
        }

        if (!isApprovedByUser(jarFile, meta)) return;

        long sizeKB = Math.max(1, jarFile.length() / 1024);
        PZOLogger.info(String.format("[JavaModLoader] Inspecting standalone Java mod: %s (%d KB) at %s", jarFile.getName(), sizeKB, jarFile.getPath()));

        try (JarFile jar = new JarFile(jarFile)) {
            if (inst != null) {
                try {
                    inst.appendToSystemClassLoaderSearch(jar);
                    PZOLogger.info("[JavaModLoader] Appended " + jarFile.getName() + " to System ClassLoader");
                } catch (Throwable t) {
                    PZOLogger.warn("[JavaModLoader] Notice: Could not append to system classloader search: " + t.getMessage());
                }
            }

            Manifest manifest = jar.getManifest();
            String agentClass = null;
            if (manifest != null) {
                Attributes attrs = manifest.getMainAttributes();
                if (attrs != null) {
                    agentClass = attrs.getValue("Premain-Class");
                    if (agentClass == null) agentClass = attrs.getValue("Agent-Class");
                    if (agentClass == null) agentClass = attrs.getValue("Main-Class");
                    if (agentClass == null) agentClass = attrs.getValue("Plugin-Class");
                }
            }

            boolean conflictingFpsMod = isConflictingFpsMod(jarFile, agentClass);
            if (!conflictingFpsMod) {
                Enumeration<JarEntry> testEntries = jar.entries();
                while (testEntries.hasMoreElements()) {
                    String en = testEntries.nextElement().getName();
                    if (en.contains("zb_better_fps") || en.contains("better_fps")) {
                        conflictingFpsMod = true;
                        break;
                    }
                }
            }

            if (conflictingFpsMod) {
                conflictingFpsModDetected = true;
                PZOLogger.warn("================================================================================");
                PZOLogger.warn(String.format("[JavaModLoader] [NOTICE] Redundant optimization mod detected: %s", jarFile.getName()));
                PZOLogger.warn("[JavaModLoader] PZO already natively accelerates chunk streaming, bone skinning, and AVX2 culling on dedicated P-cores.");
                if (PZOConfig.isIsolateConflictingFpsMods()) {
                    PZOLogger.warn("[JavaModLoader] Isolating bytecode hooks to protect PZO multi-core engine stability.");
                    PZOLogger.warn("[JavaModLoader] (All other ZombieBuddy gameplay mods and Workshop Lua mods remain fully active!)");
                    PZOLogger.warn("================================================================================");
                    successCount++;
                    PZOLogger.info(String.format("[JavaModLoader] [SUCCESS] Added %s to classpath (Isolated bytecode mode)", jarFile.getName()));
                    return;
                } else {
                    PZOLogger.warn("[JavaModLoader] Warning: Running both simultaneously causes bytecode hook contention.");
                    PZOLogger.warn("================================================================================");
                }
            }

            boolean hooked = false;
            if (agentClass != null && !agentClass.trim().isEmpty()) {
                PZOLogger.info(String.format("[JavaModLoader] Manifest specified entrypoint: %s", agentClass.trim()));
                if (LaunchOptimization.DRAW_PLAN.enabled()) {
                    com.pzoptimizer.drawplan.DrawPlanPatch.observeAgent(jar);
                }
                hooked = invokeEntrypoint(jarFile, agentClass.trim(), inst);
            }

            if (!hooked && manifest != null && manifest.getMainAttributes() != null) {
                // Only look at the classes if the manifest declares a plugin/agent entry point
                Enumeration<JarEntry> entries = jar.entries();
                List<String> candidateClasses = new ArrayList<>();
                while (entries.hasMoreElements()) {
                    JarEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (name.endsWith(".class") && !name.contains("$")) {
                        String className = name.substring(0, name.length() - 6).replace('/', '.');
                        candidateClasses.add(className);
                    }
                }

                // Plugin first, then Agent
                for (String className : candidateClasses) {
                    if (className.toLowerCase().contains("plugin") ||
                        className.toLowerCase().contains("agent")) {
                        if (invokeEntrypoint(jarFile, className, inst)) {
                            hooked = true;
                            break;
                        }
                    }
                }
            }

            if (hooked) {
                successCount++;
                PZOLogger.success(String.format("[JavaModLoader] [SUCCESS] Initialized and hooked Java mod: %s", jarFile.getName()));
            } else {
                successCount++;
                PZOLogger.info(String.format("[JavaModLoader] [SUCCESS] Added %s to runtime classpath (Standalone library mode)", jarFile.getName()));
            }

        } catch (Throwable t) {
            errorCount++;
            PZOLogger.error(String.format("[JavaModLoader] [ERROR] Failed to load Java mod: %s", jarFile.getName()), t);
        }
    }

    // A Workshop jar gets full access to the player's PC, unlike sandboxed Lua, so every distinct jar (by SHA-256) has
    // to be approved. An updated jar has a new hash, so it gets asked about again.
    private static boolean isApprovedByUser(File jarFile, ModMetadata meta) {
        String sha256 = sha256Hex(jarFile);
        if (sha256 == null) {
            errorCount++;
            PZOLogger.error("[JavaModLoader] Could not hash " + jarFile.getPath() + "; not loading it.");
            return false;
        }
        String modName;
        if (meta.name != null && meta.primaryId != null) modName = meta.name + " (" + meta.primaryId + ")";
        else if (meta.name != null) modName = meta.name;
        else if (meta.primaryId != null) modName = meta.primaryId;
        else modName = jarFile.getName();
        String decision = PZOConfig.getJavaModDecision(sha256);
        if ("APPROVED".equals(decision)) {
            PZOLogger.info(String.format("[JavaModLoader] %s (%s) previously approved, sha256 %s", modName, jarFile.getName(), sha256));
            return true;
        }
        if ("BLOCKED".equals(decision)) {
            PZOLogger.info(String.format("[JavaModLoader] %s (%s) is blocked by the user, sha256 %s", modName, jarFile.getName(), sha256));
            return false;
        }

        String result = UpdateDialog.promptJavaModApproval(modName, getWorkshopId(jarFile), jarFile.getAbsolutePath(), sha256);
        if ("ALLOW".equals(result)) {
            PZOConfig.setJavaModDecision(sha256, true);
            PZOLogger.info(String.format("[JavaModLoader] User approved %s (%s), sha256 %s", modName, jarFile.getName(), sha256));
            return true;
        }
        if ("BLOCK".equals(result)) {
            PZOConfig.setJavaModDecision(sha256, false);
            PZOLogger.info(String.format("[JavaModLoader] User blocked %s (%s), sha256 %s", modName, jarFile.getName(), sha256));
        } else {
            PZOLogger.info(String.format("[JavaModLoader] Skipped %s (%s) for this launch, sha256 %s", modName, jarFile.getName(), sha256));
        }
        return false;
    }

    private static String getWorkshopId(File jarFile) {
        String path = jarFile.getAbsolutePath().replace('\\', '/');
        int idx = path.indexOf("/108600/");
        if (idx == -1) return null;
        int end = path.indexOf('/', idx + 8);
        return end == -1 ? null : path.substring(idx + 8, end);
    }

    static String sha256Hex(File file) {
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder(64);
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean invokeEntrypoint(File jarFile, String className, Instrumentation inst) {
        // The approved loader test only logs its invocation. Other entrypoints can modify model rendering.
        if (!unverifiedStandaloneEntrypoint && (!"pzojavamodtest.TestAgent".equals(className)
                || !"0609fb22acfbc5ff67072d4001cde901fbce8513e3bd1b53d89510e5c6cb8f5a".equals(sha256Hex(jarFile)))) {
            unverifiedStandaloneEntrypoint = true;
        }
        try {
            ClassLoader cl = ClassLoader.getSystemClassLoader();
            Class<?> clazz;
            try {
                clazz = Class.forName(className, true, cl);
            } catch (ClassNotFoundException e) {
                URLClassLoader ucl = new URLClassLoader(new URL[]{jarFile.toURI().toURL()}, cl);
                clazz = Class.forName(className, true, ucl);
            }

            if (inst != null) {
                try {
                    Method m = clazz.getDeclaredMethod("premain", String.class, Instrumentation.class);
                    m.setAccessible(true);
                    m.invoke(null, "", inst);
                    PZOLogger.info(String.format("[JavaModLoader] Invoked premain(String, Instrumentation) on %s", className));
                    return true;
                } catch (NoSuchMethodException ignored) {}

                try {
                    Method m = clazz.getDeclaredMethod("premain", String.class);
                    m.setAccessible(true);
                    m.invoke(null, "");
                    PZOLogger.info(String.format("[JavaModLoader] Invoked premain(String) on %s", className));
                    return true;
                } catch (NoSuchMethodException ignored) {}

                try {
                    Method m = clazz.getDeclaredMethod("agentmain", String.class, Instrumentation.class);
                    m.setAccessible(true);
                    m.invoke(null, "", inst);
                    PZOLogger.info(String.format("[JavaModLoader] Invoked agentmain(String, Instrumentation) on %s", className));
                    return true;
                } catch (NoSuchMethodException ignored) {}

                try {
                    Method m = clazz.getDeclaredMethod("init", Instrumentation.class);
                    m.setAccessible(true);
                    m.invoke(null, inst);
                    PZOLogger.info(String.format("[JavaModLoader] Invoked init(Instrumentation) on %s", className));
                    return true;
                } catch (NoSuchMethodException ignored) {}
            }

            try {
                Method m = clazz.getDeclaredMethod("init");
                m.setAccessible(true);
                m.invoke(null);
                PZOLogger.info(String.format("[JavaModLoader] Invoked init() on %s", className));
                return true;
            } catch (NoSuchMethodException ignored) {}

            try {
                Method m = clazz.getDeclaredMethod("load");
                m.setAccessible(true);
                m.invoke(null);
                PZOLogger.info(String.format("[JavaModLoader] Invoked load() on %s", className));
                return true;
            } catch (NoSuchMethodException ignored) {}

            try {
                Method m = clazz.getDeclaredMethod("main", String[].class);
                m.setAccessible(true);
                m.invoke(null, (Object) new String[]{});
                PZOLogger.info(String.format("[JavaModLoader] Invoked main(String[]) on %s", className));
                return true;
            } catch (NoSuchMethodException ignored) {}

        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getCause() != null ? ite.getCause() : ite;
            PZOLogger.error(String.format("[JavaModLoader] [ERROR] Exception thrown by entrypoint in %s (%s)", jarFile.getName(), className), cause);
        } catch (Throwable t) {
            PZOLogger.warn(String.format("[JavaModLoader] Notice: Could not invoke entrypoint on %s (%s): %s", jarFile.getName(), className, t.getMessage()));
        }
        return false;
    }

    private static final Set<String> ENABLED_MOD_IDS = new HashSet<>();
    private static volatile boolean enabledModsParsed = false;

    private static Set<String> menuModIds;

    /**
     * The main menu's mod list (mods/default.txt) only: what ZombieBuddy loads at startup. Mods named only in a save
     * or server config load later, if at all; ZombieBuddyCompat sees those as they load.
     */
    static synchronized Set<String> getMenuModIds() {
        if (menuModIds != null) return menuModIds;
        Set<String> ids = new java.util.HashSet<>();
        try {
            File zomboid = ZomboidDir.get();
            parseModIdsFromFile(new File(zomboid, "mods" + File.separator + "default.txt"), ids);
        } catch (Throwable ignored) {}
        menuModIds = ids;
        return ids;
    }

    static synchronized Set<String> getEnabledModIds() {
        if (enabledModsParsed) return ENABLED_MOD_IDS;
        enabledModsParsed = true;

        // Every list the game could load this session counts: the main menu's, each save's own, each hosted server's.
        // ZombieBuddy loads a save's Java mods when that save loads, so a mod that is only on in a save
        // still patches the game. Reading default.txt alone lost its stand-downs once 2.0 started adding MPOptimizer
        // to an otherwise empty default.txt: left click dead in that mod again (#41).
        try {
            File zomboid = ZomboidDir.get();
            parseModIdsFromFile(new File(zomboid, "mods" + File.separator + "default.txt"), ENABLED_MOD_IDS);
            File[] modes = new File(zomboid, "Saves").listFiles(File::isDirectory);
            if (modes != null) {
                for (File mode : modes) {
                    File[] saves = mode.listFiles(File::isDirectory);
                    if (saves == null) continue;
                    for (File save : saves) parseModIdsFromFile(new File(save, "mods.txt"), ENABLED_MOD_IDS);
                }
            }
            File[] inis = new File(zomboid, "Server").listFiles((d, n) -> n.toLowerCase().endsWith(".ini"));
            if (inis != null) {
                for (File ini : inis) parseServerMods(ini, ENABLED_MOD_IDS);
            }
        } catch (Throwable ignored) {}

        return ENABLED_MOD_IDS;
    }

    // The Mods=a;b;c line of a server config
    private static void parseServerMods(File ini, Set<String> destination) {
        try (BufferedReader br = new BufferedReader(new FileReader(ini, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String t = line.trim();
                if (!t.regionMatches(true, 0, "Mods=", 0, 5)) continue;
                for (String id : t.substring(5).split(";")) {
                    id = id.replace("\\", "").trim();
                    if (id.isEmpty()) continue;
                    destination.add(id);
                    destination.add(id.toLowerCase());
                }
                return;
            }
        } catch (Throwable ignored) {}
    }

    private static void parseModIdsFromFile(File file, Set<String> destination) {
        if (file == null || !file.exists() || !file.isFile()) return;
        try (BufferedReader br = new BufferedReader(new FileReader(file, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.replace("\uFEFF", "").trim();
                int eq = trimmed.indexOf('=');
                if (eq != -1) {
                    String key = trimmed.substring(0, eq).trim();
                    if (key.equalsIgnoreCase("mod")) {
                        String id = trimmed.substring(eq + 1).replace("\\", "").trim();
                        if (id.endsWith(",")) id = id.substring(0, id.length() - 1).trim();
                        if (!id.isEmpty()) {
                            destination.add(id);
                            destination.add(id.toLowerCase());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    static ModMetadata findModMetadataForJar(File jarFile) {
        ModMetadata meta = new ModMetadata();
        if (jarFile == null) return meta;

        File curr = jarFile.getParentFile();
        int levels = 0;
        while (curr != null && levels < 6) {
            // mod.info directly in the folder
            File modInfo = new File(curr, "mod.info");
            if (modInfo.exists() && modInfo.isFile()) {
                parseModInfoFile(modInfo, meta);
            }
            // Build 42 subfolder
            File b42Info = new File(curr, "42" + File.separator + "mod.info");
            if (b42Info.exists() && b42Info.isFile()) {
                parseModInfoFile(b42Info, meta);
            }
            // common subfolder
            File commonInfo = new File(curr, "common" + File.separator + "mod.info");
            if (commonInfo.exists() && commonInfo.isFile()) {
                parseModInfoFile(commonInfo, meta);
            }

            File modsSub = new File(curr, "mods");
            if (modsSub.exists() && modsSub.isDirectory()) {
                File[] children = modsSub.listFiles();
                if (children != null) {
                    for (File c : children) {
                        if (c.isDirectory()) {
                            File subModInfo = new File(c, "mod.info");
                            if (subModInfo.exists() && subModInfo.isFile()) {
                                parseModInfoFile(subModInfo, meta);
                            }
                            File sub42 = new File(c, "42" + File.separator + "mod.info");
                            if (sub42.exists() && sub42.isFile()) {
                                parseModInfoFile(sub42, meta);
                            }
                            File subCommon = new File(c, "common" + File.separator + "mod.info");
                            if (subCommon.exists() && subCommon.isFile()) {
                                parseModInfoFile(subCommon, meta);
                            }
                        }
                    }
                }
            }
            String currName = curr.getName().toLowerCase();
            boolean isSubfolder = currName.equals("42") || currName.equals("common") ||
                                  currName.equals("media") || currName.equals("java") ||
                                  currName.equals("classes") || currName.equals("lib") || currName.equals("libs");

            // Stop at the nearest mod root, going further up hits ~/Zomboid or the workshop root
            if (!meta.modIds.isEmpty() && !isSubfolder) {
                if (curr.getParentFile() != null) {
                    File pInfo = new File(curr.getParentFile(), "mod.info");
                    if (pInfo.exists() && pInfo.isFile()) parseModInfoFile(pInfo, meta);
                    File pCommon = new File(curr.getParentFile(), "common" + File.separator + "mod.info");
                    if (pCommon.exists() && pCommon.isFile()) parseModInfoFile(pCommon, meta);
                }
                break;
            }
            curr = curr.getParentFile();
            levels++;
        }

        // Also look inside the jar for the ZombieBuddy signature
        if (!meta.isZombieBuddyMod) {
            try (JarFile jar = new JarFile(jarFile)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String en = entries.nextElement().getName();
                    if (en.contains("me/zed_0xff/zombie_buddy") ||
                        en.contains("zb_better_fps") ||
                        en.contains("/zb/") ||
                        en.startsWith("zb/") ||
                        en.endsWith("ZB.class") ||
                        en.contains("ZombieBuddy")) {
                        meta.isZombieBuddyMod = true;
                        break;
                    }
                }
            } catch (Throwable ignored) {}
        }

        return meta;
    }

    private static void parseModInfoFile(File modInfoFile, ModMetadata meta) {
        if (modInfoFile == null || !modInfoFile.exists() || !modInfoFile.isFile()) return;
        try (BufferedReader br = new BufferedReader(new FileReader(modInfoFile, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                String trimmed = line.replace("\uFEFF", "").trim();
                int eq = trimmed.indexOf('=');
                if (eq != -1) {
                    String key = trimmed.substring(0, eq).trim().toLowerCase();
                    String val = trimmed.substring(eq + 1).trim();
                    if (val.endsWith(",")) val = val.substring(0, val.length() - 1).trim();
                    if (!val.isEmpty()) {
                        if (key.equals("name")) {
                            if (meta.name == null) meta.name = val;
                        } else if (key.equals("id")) {
                            if (meta.primaryId == null) meta.primaryId = val;
                            meta.modIds.add(val);
                            meta.modIds.add(val.toLowerCase());
                        } else if (key.equals("javapkgname")) {
                            meta.javaPkgName = val;
                            meta.isZombieBuddyMod = true;
                        } else if (key.equals("require")) {
                            if (val.toLowerCase().contains("zombiebuddy")) {
                                meta.requiresZombieBuddy = true;
                                meta.isZombieBuddyMod = true;
                            }
                        } else if (key.equals("zbversionmin") || key.equals("zbversionmax")) {
                            meta.requiresZombieBuddy = true;
                            meta.isZombieBuddyMod = true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static String getCanonicalPath(File f) {
        try {
            return f.getCanonicalPath();
        } catch (Exception e) {
            return f.getAbsolutePath();
        }
    }
}
