package com.pzoptimizer;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Keeps ProjectZomboid64.json launching through PZO: main class, classpath and JVM args.
 *
 * buildTarget is the one place that says what the file should contain for this PC, and the file needs updating exactly
 * when that differs from what's on disk, so the check and the update can't disagree. The user's own args (heap size,
 * Steam flags, other agents) are kept. PZO's legacy pre-touched heap profiles start smaller after migration.
 * Automatic selection uses G1 in compatibility mode.
 */
public final class ZomboidConfigMigrator {

    public static final String TARGET_JSON_NAME = "ProjectZomboid64.json";
    public static final String TARGET_MAIN_CLASS = "com/pzoptimizer/PZOEntrypoint";
    // Windows has no agent arg: PZOEntrypoint loads the agent itself (AgentSelfLoader), and this flag only keeps the
    // JVM from warning about it. Smart App Control can block the unsigned pzo_native64.dll, and as an -agentlib that
    // stops the JVM before PZO runs; -agentlib:instrument / -javaagent can't load through ProjectZomboid64.exe at all
    // (instrument.dll needs jli.dll, which isn't on the exe's DLL path). PZONative loads the DLL later, where a block
    // only costs the native extras
    public static final String WINDOWS_AGENTLIB = "-XX:+EnableDynamicAgentLoading";
    public static final String NATIVE_AGENTLIB = "-agentlib:pzo_native64";
    public static final String TARGET_AGENTLIB =
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? WINDOWS_AGENTLIB : NATIVE_AGENTLIB;

    /** Either way of loading PZO as an agent, so an old one can be swapped for TARGET_AGENTLIB. */
    public static boolean isPzoAgentArg(String arg) {
        return arg != null && arg.startsWith("-agent") && (arg.contains("pzo_native64") || arg.contains("PZOptimEngine.jar"));
    }

    private static final String PRE_TOUCH = "-XX:+AlwaysPreTouch";
    private static final String STOCK_MAX_HEAP = "-Xmx3072m";

    private static final int INITIAL_HEAP_MB = 1024;

    // Added if missing
    private static final String[] PERFORMANCE_ARGS = {
        "-XX:-CreateCoredumpOnCrash",
        "-XX:-OmitStackTraceInFastThrow",
        "-XX:+PerfDisableSharedMem",
        "-XX:+UnlockExperimentalVMOptions",
        "-XX:+UseSuperWord",
        "-XX:MaxInlineLevel=15",
        "-XX:InlineSmallCode=2500",
        "-XX:+UseNUMA",
    };

    // Anything that picks a collector. The game picks one per Windows version (G1 on 6.1, ZGC from 10.0.17134), and two
    // in one launch stop the JVM starting, so every one of them goes and pickGc's choice goes in once at the top level
    private static final java.util.regex.Pattern GC_SELECTOR = java.util.regex.Pattern.compile(
        "-XX:([+-])Use(?:G1|Parallel(?:Old)?|Serial|ParNew|ConcMarkSweep|Z|Shenandoah|Epsilon|Graal)GC");
    // Older PZO versions added it with G1; such a small target makes G1 collect far too often
    private static final String OLD_G1_PAUSE = "-XX:MaxGCPauseMillis=16";
    static final double SHENANDOAH_MIN_RAM_GB = 15.0; // "16 GB" PCs report a bit under 16

    // ZGC-only tuning, carried over when preserving ZGC
    private static final String[] ZGC_ONLY_PREFIXES = {"-XX:+ZGenerational", "-XX:-ZGenerational", "-XX:ZAllocationSpikeTolerance",
        "-XX:ZCollectionInterval", "-XX:+ZUncommit", "-XX:-ZUncommit", "-XX:ZUncommitDelay", "-XX:SoftMaxHeapSize"};

    public static void main(String[] args) {
        File targetDir = args != null && args.length > 0 ? new File(args[0]) : new File(".").getAbsoluteFile();
        checkAndMigrateCurrentInstallation(targetDir);
    }

    public static long parseHeapArgMb(String arg) {
        if (arg == null || arg.length() <= 4) return -1;
        try {
            String val = arg.substring(4).trim().toLowerCase(Locale.ROOT);
            long mult = 1;
            if (val.endsWith("g")) {
                mult = 1024;
                val = val.substring(0, val.length() - 1);
            } else if (val.endsWith("m")) {
                val = val.substring(0, val.length() - 1);
            } else if (val.endsWith("k")) {
                return 1;
            }
            return Long.parseLong(val) * mult;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Maximum heap for this PC's memory: 4, 6, 8 or 12 GB. */
    public static int getRecommendedHeapMb() {
        double gb = CompatMode.totalRamGb();
        if (gb <= 0) return 6144;
        if (gb >= 28.0) return 12288;
        if (gb >= 14.0) return 8192;
        if (gb >= 7.0) return 6144;
        return 4096;
    }

    public static int getRecommendedInitialHeapMb(int maxMb) {
        return Math.min(INITIAL_HEAP_MB, maxMb);
    }

    /** Whether the file differs from what buildTarget wants for this PC. */
    public static boolean isMigrationNeeded(File jsonFile) {
        if (jsonFile == null || !jsonFile.exists() || jsonFile.length() == 0) return false;
        try {
            Map<String, Object> current = parseRoot(Files.readString(jsonFile.toPath(), StandardCharsets.UTF_8));
            if (current == null) return false;
            Map<String, Object> target = parseRoot(JsonMini.format(current));
            buildTarget(target, jsonFile.getParentFile());
            return !Objects.equals(current.get("mainClass"), target.get("mainClass"))
                || !Objects.equals(strings(current.get("classpath")), strings(target.get("classpath")))
                || !Objects.equals(JsonMini.format(osBlocks(current)), JsonMini.format(osBlocks(target)))
                || strings(current.get("vmArgs")).stream().filter(arg -> GC_SELECTOR.matcher(arg).matches()).count()
                    != strings(target.get("vmArgs")).stream().filter(arg -> GC_SELECTOR.matcher(arg).matches()).count()
                // JVM arg order doesn't matter, so don't rewrite a hand-edited order
                || !new LinkedHashSet<>(strings(current.get("vmArgs"))).equals(new LinkedHashSet<>(strings(target.get("vmArgs"))));
        } catch (Throwable t) {
            PZOLogger.warn("[ZomboidConfigMigrator] Notice checking " + jsonFile.getName() + ": " + t.getMessage());
            return false;
        }
    }

    /** The file content buildTarget wants, or the input unchanged if it is not a JSON object. */
    public static String migrateJsonContent(String originalJson, File gameDir) {
        Map<String, Object> root = parseRoot(originalJson);
        if (root == null) return originalJson;
        buildTarget(root, gameDir);
        return JsonMini.format(root);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseRoot(String json) {
        Object parsed = JsonMini.parse(json);
        return parsed instanceof Map ? (Map<String, Object>) parsed : null;
    }

    private static List<String> strings(Object listObj) {
        List<String> out = new ArrayList<>();
        if (listObj instanceof List) {
            for (Object item : (List<?>) listObj) {
                if (item != null) out.add(item.toString().trim());
            }
        }
        return out;
    }

    private static void buildTarget(Map<String, Object> root, File gameDir) {
        boolean alreadyUsingPzo = TARGET_MAIN_CLASS.equals(root.get("mainClass"));
        root.put("mainClass", TARGET_MAIN_CLASS);
        root.put("classpath", targetClasspath(strings(root.get("classpath"))));
        List<String> vmArgs = strings(root.get("vmArgs"));
        List<String> gc = PZOConfig.isPreserveGc() ? configuredGc(root, vmArgs) : pickGc();
        root.put("vmArgs", targetVmArgs(vmArgs, gameDir, alreadyUsingPzo, gc));
        stripManagedArgsFromOsBlocks(root);
        fixClassPathPin(root, gameDir);
    }

    static final String CLASS_PATH_ARG = "-Djava.class.path=";

    // Some mods (PZOptPreloader for its AOT cache) add -Djava.class.path=...\projectzomboid.jar. It replaces the whole
    // "classpath" list, so PZOptimEngine.jar never loads and the next launch can't find PZOEntrypoint. The pin stays
    // (that mod wants one) but lists the real class path, once, at the top level
    @SuppressWarnings("unchecked")
    private static void fixClassPathPin(Map<String, Object> root, File gameDir) {
        boolean pinned = false;
        List<String> top = new ArrayList<>();
        for (String arg : strings(root.get("vmArgs"))) {
            if (arg.startsWith(CLASS_PATH_ARG)) pinned = true;
            else top.add(arg);
        }
        for (String k : OS_BLOCKS) {
            if (!(root.get(k) instanceof Map)) continue;
            Map<String, Object> block = (Map<String, Object>) root.get(k);
            for (Object version : block.values()) {
                if (!(version instanceof Map) || !(((Map<String, Object>) version).get("vmArgs") instanceof List)) continue;
                Map<String, Object> options = (Map<String, Object>) version;
                List<String> kept = new ArrayList<>();
                for (String arg : strings(options.get("vmArgs"))) {
                    if (arg.startsWith(CLASS_PATH_ARG)) pinned = true;
                    else kept.add(arg);
                }
                options.put("vmArgs", kept);
            }
        }
        if (!pinned) return;
        List<String> entries = new ArrayList<>();
        for (String entry : strings(root.get("classpath"))) {
            entries.add(gameDir == null ? entry : new File(gameDir, entry).toPath().normalize().toString());
        }
        top.add(CLASS_PATH_ARG + String.join(File.pathSeparator, entries));
        root.put("vmArgs", top);
        // A version left with no args goes, as in stripManagedArgsFromOsBlocks
        for (String k : OS_BLOCKS) {
            if (!(root.get(k) instanceof Map)) continue;
            Map<String, Object> block = (Map<String, Object>) root.get(k);
            block.entrySet().removeIf(e -> e.getValue() instanceof Map<?, ?> m
                && m.get("vmArgs") instanceof List<?> l && l.isEmpty() && m.size() == 1);
            if (block.isEmpty()) root.remove(k);
        }
    }

    /** A class path pin (from another mod) that leaves PZOptimEngine.jar out, which stops the next launch. */
    static boolean hasBrokenClassPathPin(String json) {
        Map<String, Object> root = parseRoot(json);
        if (root == null || !TARGET_MAIN_CLASS.equals(root.get("mainClass"))) return false;
        List<String> args = new ArrayList<>(strings(root.get("vmArgs")));
        for (String k : OS_BLOCKS) {
            if (!(root.get(k) instanceof Map<?, ?> block)) continue;
            for (Object version : block.values()) {
                if (version instanceof Map<?, ?> options) args.addAll(strings(options.get("vmArgs")));
            }
        }
        return args.stream().anyMatch(a -> a.startsWith(CLASS_PATH_ARG) && !a.contains("PZOptimEngine.jar"));
    }

    private static final String[] OS_BLOCKS = {"windows", "linux", "macos", "osx"};

    private static Map<String, Object> osBlocks(Map<String, Object> root) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (String k : OS_BLOCKS) {
            if (root.containsKey(k)) out.put(k, root.get(k));
        }
        return out;
    }

    // The per-OS-version blocks ("windows": {"10.0.17134": {"vmArgs": ["-XX:+UseZGC"]}}) are added to the top-level args
    // by the launcher, so their collector would clash with the one pickGc puts at the top. A version left with no args
    // goes, and so does a block left empty: a file with no "windows" block is known to start, empty lists aren't
    @SuppressWarnings("unchecked")
    private static void stripManagedArgsFromOsBlocks(Map<String, Object> root) {
        for (String k : OS_BLOCKS) {
            if (!(root.get(k) instanceof Map)) continue;
            Map<String, Object> block = (Map<String, Object>) root.get(k);
            block.entrySet().removeIf(e -> {
                if (!(e.getValue() instanceof Map)) return false;
                Map<String, Object> verMap = (Map<String, Object>) e.getValue();
                if (!(verMap.get("vmArgs") instanceof List)) return false;
                List<String> kept = new ArrayList<>();
                for (String a : strings(verMap.get("vmArgs"))) {
                    for (String tok : splitJoinedArgs(a)) {
                        if (!isGcArg(tok) && !PRE_TOUCH.equals(tok)) kept.add(tok);
                    }
                }
                if (kept.isEmpty()) verMap.remove("vmArgs");
                else verMap.put("vmArgs", kept);
                return verMap.isEmpty();
            });
            if (block.isEmpty()) root.remove(k);
        }
    }

    private static List<String> configuredGc(Map<String, Object> root, List<String> vmArgs) {
        List<String> args = vmArgs.stream().flatMap(arg -> splitJoinedArgs(arg).stream()).toList();
        List<String> gc = selectConfiguredGc(args);
        if (!gc.isEmpty()) return gc;
        gc = platformGc(root);
        // ZGC runs Zomboid badly. A ZGC from the game's own per-version block is the game's pick, not the player's, so
        // it isn't kept; one the player put in the top-level args is theirs and stays (above)
        if (!gc.isEmpty() && gc.get(0).equals("-XX:+UseZGC")) {
            PZOLogger.info("[ZomboidConfigMigrator] The game's own ZGC pick isn't kept; using G1 instead");
            return List.of("-XX:+UseG1GC");
        }
        return gc;
    }

    private static List<String> platformGc(Map<String, Object> root) {
        // An older stock config may select its collector only in a platform block.
        List<String> platformArgs = new ArrayList<>();
        for (Object os : osBlocks(root).values()) {
            if (!(os instanceof Map<?, ?> block)) continue;
            for (Object version : block.values()) {
                if (!(version instanceof Map<?, ?> options)) continue;
                for (String arg : strings(options.get("vmArgs"))) platformArgs.addAll(splitJoinedArgs(arg));
            }
        }
        List<String> runningGc = selectConfiguredGc(
            java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments());
        if (!runningGc.isEmpty() && platformArgs.contains(runningGc.get(0))) return runningGc;
        List<String> selectors = platformArgs.stream().filter(ZomboidConfigMigrator::isEnabledCollector).distinct().toList();
        return selectors.size() == 1 ? selectConfiguredGc(platformArgs) : List.of();
    }

    private static boolean isEnabledCollector(String arg) {
        return arg.startsWith("-XX:+") && GC_SELECTOR.matcher(arg).matches();
    }

    private static List<String> selectConfiguredGc(List<String> args) {
        String selector = args.stream().filter(ZomboidConfigMigrator::isEnabledCollector).findFirst().orElse(null);
        if (selector == null) return List.of();
        List<String> gc = new ArrayList<>();
        gc.add(selector);
        if (selector.equals("-XX:+UseShenandoahGC")) {
            args.stream().filter(arg -> arg.startsWith("-XX:ShenandoahGCMode=")).reduce((first, last) -> last)
                .ifPresent(gc::add);
        } else if (selector.equals("-XX:+UseZGC")) {
            args.stream().filter(ZomboidConfigMigrator::isZgcOnly).distinct().forEach(gc::add);
        }
        return gc;
    }

    private static boolean isGcArg(String arg) {
        return GC_SELECTOR.matcher(arg).matches() || arg.startsWith("-XX:ShenandoahGCMode=")
            || arg.equals(OLD_G1_PAUSE) || isZgcOnly(arg);
    }

    private static volatile List<String> pickedGc;

    /**
     * G1 below 16 GB of RAM, when the RAM is unknown and in compatibility mode; generational Shenandoah from 16 GB, if
     * this JVM has it (Java 25+, where generational mode is no longer experimental, and not an Oracle build, which
     * leaves Shenandoah out). The migrator runs in the game's own JVM, so that's the one the next launch uses.
     */
    static List<String> pickGc() {
        List<String> gc = pickedGc;
        if (gc != null) return gc;
        double ram = CompatMode.totalRamGb();
        String why;
        if (CompatMode.isActive()) {
            gc = List.of("-XX:+UseG1GC");
            why = "compatibility mode";
        } else if (ram < SHENANDOAH_MIN_RAM_GB) {
            gc = List.of("-XX:+UseG1GC");
            why = ram > 0 ? String.format(Locale.ROOT, "%.1f GB RAM", ram) : "RAM unknown";
        } else if (!hasGenerationalShenandoah()) {
            gc = List.of("-XX:+UseG1GC");
            why = "this Java has no generational Shenandoah";
        } else {
            gc = List.of("-XX:+UseShenandoahGC", "-XX:ShenandoahGCMode=generational");
            why = String.format(Locale.ROOT, "%.1f GB RAM", ram);
        }
        PZOLogger.info("[ZomboidConfigMigrator] Garbage collector for the next launch: " + String.join(" ", gc) + " (" + why + ")");
        pickedGc = gc;
        return gc;
    }

    private static boolean hasGenerationalShenandoah() {
        try {
            if (Runtime.version().feature() < 25) return false;
            com.sun.management.HotSpotDiagnosticMXBean hs =
                java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
            hs.getVMOption("ShenandoahGCMode"); // throws when the VM was built without Shenandoah
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ".", then PZOptimEngine.jar, ahead of the game's jar
    private static List<String> targetClasspath(List<String> current) {
        List<String> cp = new ArrayList<>();
        for (String s : current) {
            if (!cp.contains(s)) cp.add(s);
        }
        if (!cp.contains(".")) cp.add(0, ".");
        if (!cp.contains("PZOptimEngine.jar")) cp.add(cp.indexOf(".") + 1, "PZOptimEngine.jar");
        if (!cp.contains("projectzomboid.jar")) cp.add("projectzomboid.jar");
        return cp;
    }

    private static boolean isZbAgentArg(String arg) {
        return (arg.startsWith("-agent") && arg.contains("zbNative")) || (arg.startsWith("-javaagent") && arg.contains("ZombieBuddy"));
    }

    // This JVM's ZombieBuddy agents minus the json's own ones. Anything left came from the command line
    private static boolean zbFromLaunchOptions(List<String> rawArgs) {
        List<String> running = new ArrayList<>();
        try {
            for (String a : java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (a != null && isZbAgentArg(a.trim())) running.add(a.trim());
            }
        } catch (Throwable t) {
            return false;
        }
        for (String arg : rawArgs) {
            for (String tok : splitJoinedArgs(arg)) {
                if (isZbAgentArg(tok)) running.remove(tok);
            }
        }
        return !running.isEmpty();
    }

    // Old installers and the migrator wrote these exact pairs together with AlwaysPreTouch.
    private static boolean isLegacyHeapProfile(List<String> args) {
        if (!args.contains(PRE_TOUCH)) return false;
        List<String> heap = args.stream().filter(a -> a.startsWith("-Xms") || a.startsWith("-Xmx")).toList();
        if (heap.size() != 2) return false;
        String pair = heap.get(0).startsWith("-Xms") ? heap.get(0) + " " + heap.get(1) : heap.get(1) + " " + heap.get(0);
        return switch (pair) {
            case "-Xms2048m -Xmx4096m", "-Xms3072m -Xmx6144m", "-Xms4096m -Xmx8192m",
                 "-Xms4096m -Xmx12288m", "-Xms6144m -Xmx12288m", "-Xms8192m -Xmx16384m" -> true;
            default -> false;
        };
    }

    private static List<String> targetVmArgs(List<String> rawArgs, File gameDir, boolean alreadyUsingPzo, List<String> gc) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        boolean isWin = os.contains("win");
        boolean isLinux = os.contains("linux");
        boolean compat = CompatMode.isActive();

        // On Linux and macOS, -agentlib:zbNative with no loadable library stops the game starting (issue #40), and a
        // Windows zbNative.dll left in the folder doesn't count
        // A class path pin names ZombieBuddy.jar without loading ZombieBuddy's agent
        boolean zbInArgs = rawArgs.stream().filter(a -> !a.startsWith(CLASS_PATH_ARG))
            .anyMatch(a -> a.contains("zbNative") || a.contains("ZombieBuddy"));
        boolean zbLibFound = false;
        if (gameDir != null) {
            String lib = isWin ? "zbNative.dll" : isLinux ? "libzbNative.so" : "libzbNative.dylib";
            for (String dir : new String[] {isWin ? "win64" : isLinux ? "linux64" : ".", "natives", "."}) {
                if (new File(new File(gameDir, dir), lib).isFile()) {
                    zbLibFound = true;
                    break;
                }
            }
        }
        boolean zbActive = zbLibFound || (zbInArgs && (isWin || gameDir == null));

        // ZombieBuddy put in the Steam launch options (-agentlib:zbNative=policy=allow-all --) reaches the JVM too. ZB
        // keeps only the first agent's options, and the json's copy loads first, so a copy here would reset its policy
        // to prompt. Then the json gets none; if the launch option goes away, the next launch puts it back
        if (zbActive && zbFromLaunchOptions(rawArgs)) {
            zbActive = false;
            PZOLogger.info("[ZomboidConfigMigrator] ZombieBuddy comes from the launch options; left out of " + TARGET_JSON_NAME + " so its options win");
        }

        boolean legacyHeap = alreadyUsingPzo && isLegacyHeapProfile(rawArgs.stream()
            .flatMap(arg -> splitJoinedArgs(arg).stream()).toList());

        // The user's args minus anything rebuilt below, broken, or outdated
        List<String> user = new ArrayList<>();
        List<String> userLibraryPaths = new ArrayList<>();
        String zbArg = null;
        for (String arg : rawArgs) {
            for (String tok : splitJoinedArgs(arg)) {
                if (tok.isEmpty() || user.contains(tok)) continue;
                if (tok.startsWith("-Djava.awt.headless")) continue; // PZO needs AWT for its dialogs
                if (tok.startsWith("-Djava.library.path=")) {
                    userLibraryPaths.add(tok.substring("-Djava.library.path=".length()));
                    continue;
                }
                if (tok.equals(TARGET_AGENTLIB) || isPzoAgentArg(tok)) continue;
                // Kept whole: ZombieBuddy's policy and other options are written after the name
                if (tok.startsWith("-agent") && tok.contains("zbNative")) {
                    if (zbArg == null) zbArg = tok;
                    continue;
                }
                if (tok.contains("UseCompactObjectHeaders")) continue; // added back below when wanted
                if (tok.equals(PRE_TOUCH)) continue;
                if (isGcArg(tok)) continue;
                user.add(tok);
            }
        }

        List<String> args = new ArrayList<>();
        args.add(TARGET_AGENTLIB);
        if (zbActive) {
            args.add(zbArg != null ? zbArg : "-agentlib:zbNative");
            PZOLogger.info("[ZomboidConfigMigrator] Preserved ZombieBuddy bridge (-agentlib:zbNative)");
        }
        args.add("--enable-native-access=ALL-UNNAMED");
        args.add("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED");
        String libraryPath = isWin ? "win64/;.;natives/" : isLinux ? "linux64/:natives/:."
            : ".:ProjectZomboid.app/Contents/MacOS/:ProjectZomboid.app/Contents/Java/";
        args.add("-Djava.library.path=" + withUserLibraryPaths(libraryPath, userLibraryPaths, isWin));

        // A smaller starting heap lets the collector return memory below the old profile's floor.
        int recMax = getRecommendedHeapMb();
        int recStart = getRecommendedInitialHeapMb(recMax);
        boolean hasXms = false, hasXmx = false;
        long startMb = -1, maxMb = -1;
        for (String arg : user) {
            if (arg.startsWith("-Xms")) {
                hasXms = true;
                long mb = parseHeapArgMb(arg);
                if ((compat || legacyHeap) && mb > recStart) {
                    arg = "-Xms" + recStart + "m";
                    mb = recStart;
                }
                startMb = mb;
            } else if (arg.startsWith("-Xmx")) {
                hasXmx = true;
                if (arg.equals(STOCK_MAX_HEAP) && recMax > 3072) arg = "-Xmx" + recMax + "m";
                maxMb = parseHeapArgMb(arg);
            }
            if (!args.contains(arg)) args.add(arg);
        }
        // The JVM won't start if the starting heap is above the max, so the size I add has to fit the one the user set
        if (!hasXms) args.add("-Xms" + (maxMb > 1 ? Math.min(recStart, maxMb) : recStart) + "m");
        if (!hasXmx) args.add("-Xmx" + (startMb > 1 ? Math.max(recMax, startMb) : recMax) + "m");

        for (String pf : PERFORMANCE_ARGS) {
            if (!args.contains(pf)) args.add(pf);
        }
        if (JvmRuntime.wantCompactHeaders(gameDir)) args.add(JvmRuntime.COMPACT_HEADERS);
        args.addAll(gc);
        return args;
    }

    /** Args someone joined with spaces get split back up; a value that just contains a space (a folder path) stays whole. */
    static List<String> splitJoinedArgs(String arg) {
        List<String> parts = new ArrayList<>();
        for (String tok : arg.trim().split("\\s+")) {
            if (!tok.startsWith("-")) return List.of(arg.trim());
            parts.add(tok);
        }
        return parts;
    }

    // PZO's entries first, then whatever else the user had on the path
    private static String withUserLibraryPaths(String base, List<String> userPaths, boolean isWin) {
        String sep = isWin ? ";" : ":";
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String entry : base.split(sep)) seen.add(normalizeLibraryEntry(entry));
        StringBuilder out = new StringBuilder(base);
        for (String value : userPaths) {
            for (String entry : value.split(sep)) {
                // A Windows path list left in the file on Linux or macOS is one unusable entry
                if (entry.isBlank() || (!isWin && entry.contains(";"))) continue;
                if (seen.add(normalizeLibraryEntry(entry))) out.append(sep).append(entry.trim());
            }
        }
        return out.toString();
    }

    private static String normalizeLibraryEntry(String entry) {
        String e = entry.trim().replace('\\', '/');
        while (e.length() > 1 && e.endsWith("/")) e = e.substring(0, e.length() - 1);
        while (e.length() > 2 && e.startsWith("./")) e = e.substring(2);
        return e;
    }

    private static boolean isZgcOnly(String arg) {
        for (String p : ZGC_ONLY_PREFIXES) {
            if (arg.startsWith(p)) return true;
        }
        return false;
    }

    /** Rewrites the file in place (first run keeps a .bak of the original). */
    public static boolean migrateFileInPlace(File jsonFile) {
        if (jsonFile == null || !jsonFile.exists()) return false;
        try {
            if (!isMigrationNeeded(jsonFile)) return false;
            backupOnce(jsonFile);
            String migrated = migrateJsonContent(Files.readString(jsonFile.toPath(), StandardCharsets.UTF_8), jsonFile.getParentFile());
            writeAtomic(jsonFile, migrated);
            PZOLogger.success("[ZomboidConfigMigrator] Updated " + jsonFile.getName() + " for PZO " + UpdateChecker.CURRENT_VERSION
                + (CompatMode.isActive() ? " (compatibility mode)" : ""));
            return true;
        } catch (Throwable t) {
            PZOLogger.error("[ZomboidConfigMigrator] Error migrating " + jsonFile.getName() + ": " + t.getMessage(), t);
            return false;
        }
    }

    /**
     * For the auto-updater (UpdateDialog): writes the updated file next to the current one as .new, for the updater
     * script to swap in once the game has exited.
     */
    public static boolean prepareStagedUpdate(File gameDir) {
        if (gameDir == null) return false;
        try {
            File jsonFile = new File(gameDir, TARGET_JSON_NAME);
            if (!jsonFile.exists()) {
                File candidate = new File(new File(".").getAbsoluteFile(), TARGET_JSON_NAME);
                if (candidate.exists()) jsonFile = candidate;
            }
            if (!jsonFile.exists() || !isMigrationNeeded(jsonFile)) return false;
            backupOnce(jsonFile);
            String migrated = migrateJsonContent(Files.readString(jsonFile.toPath(), StandardCharsets.UTF_8), gameDir);
            File stagedFile = new File(jsonFile.getParentFile(), TARGET_JSON_NAME + ".new");
            writeAtomic(stagedFile, migrated);
            PZOLogger.success("[ZomboidConfigMigrator] Staged " + stagedFile.getName() + " for replacement on game exit.");
            return true;
        } catch (Throwable t) {
            PZOLogger.warn("[ZomboidConfigMigrator] Notice staging config update: " + t.getMessage());
            return false;
        }
    }

    /**
     * Writes next to the file, then swaps it in, so a crash or a killed game mid-write can't leave the launcher with a
     * cut-off file it can't read (the game then won't start at all).
     */
    public static void writeAtomic(File file, String content) throws java.io.IOException {
        java.nio.file.Path target = file.toPath().toAbsolutePath();
        java.nio.file.Path temp = Files.createTempFile(target.getParent(), ".pzo-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AccessDeniedException e) {
                // The file can't be swapped while something holds it open without delete sharing (seen launching
                // from Steam). Writing over it in place still works then, and the file is small
                Files.writeString(target, content, StandardCharsets.UTF_8);
                PZOLogger.info("[ZomboidConfigMigrator] " + target.getFileName() + " was in use; written in place");
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void backupOnce(File jsonFile) throws java.io.IOException {
        File backup = new File(jsonFile.getAbsolutePath() + ".bak");
        if (!backup.exists()) {
            Files.copy(jsonFile.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
            PZOLogger.info("[ZomboidConfigMigrator] Created configuration backup: " + backup.getAbsolutePath());
        }
    }

    /** Early in PZOEntrypoint: brings the game folder's ProjectZomboid64.json up to date for next launch. */
    public static void checkAndMigrateCurrentInstallation(File gameDir) {
        try {
            // A mod manager started the JVM itself, so this session's args say nothing about the json. Reading them as
            // Steam launch options once took ZombieBuddy out of it and broke the next plain Steam launch
            if (Boolean.getBoolean("pzo.managed")) {
                PZOLogger.info("[ZomboidConfigMigrator] Launched by a mod manager; " + TARGET_JSON_NAME + " left as it is");
                return;
            }
            if (gameDir == null) gameDir = new File(".").getAbsoluteFile();
            File jsonFile = new File(gameDir, TARGET_JSON_NAME);
            if (jsonFile.exists() && isMigrationNeeded(jsonFile)) {
                PZOLogger.info("[ZomboidConfigMigrator] " + TARGET_JSON_NAME + " differs from what PZO " + UpdateChecker.CURRENT_VERSION
                    + " needs on this PC. Updating (applies on the next launch)...");
                migrateFileInPlace(jsonFile);
            }
            watchClassPathPin(jsonFile);
        } catch (Throwable t) {
            PZOLogger.warn("[ZomboidConfigMigrator] Non-fatal notice during startup configuration check: " + t.getMessage());
        }
    }

    private static volatile boolean pinWatch;

    // A mod that pins the class path can do it again mid-session, after the startup check. The next launch would then
    // fail before PZO runs, so this is the last chance to put PZO's jars back in
    private static void watchClassPathPin(File jsonFile) {
        if (pinWatch) return;
        pinWatch = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                if (jsonFile.isFile()
                    && hasBrokenClassPathPin(Files.readString(jsonFile.toPath(), StandardCharsets.UTF_8))) {
                    PZOLogger.info("[ZomboidConfigMigrator] Another mod pinned the class path without PZO during this session; fixing it");
                    migrateFileInPlace(jsonFile);
                }
            } catch (Throwable ignored) {
            }
        }, "PZO-ClassPathPin"));
    }

    /** Minimal recursive JSON parser and serializer. */
    public static class JsonMini {
        public static Object parse(String json) {
            if (json == null) return null;
            json = stripBOM(json).trim();
            int[] pos = new int[]{0};
            return parseValue(json, pos);
        }

        private static String stripBOM(String s) {
            if (s.startsWith("\uFEFF")) return s.substring(1);
            return s;
        }

        private static Object parseValue(String s, int[] pos) {
            skipWhitespace(s, pos);
            if (pos[0] >= s.length()) return null;
            char c = s.charAt(pos[0]);
            if (c == '{') return parseObject(s, pos);
            if (c == '[') return parseArray(s, pos);
            if (c == '"') return parseString(s, pos);
            if (c == 't' || c == 'f') return parseBoolean(s, pos);
            if (c == 'n') return parseNull(s, pos);
            return parseNumber(s, pos);
        }

        private static Map<String, Object> parseObject(String s, int[] pos) {
            Map<String, Object> map = new LinkedHashMap<>();
            pos[0]++; // skip '{'
            while (pos[0] < s.length()) {
                skipWhitespace(s, pos);
                if (pos[0] >= s.length() || s.charAt(pos[0]) == '}') {
                    pos[0]++;
                    break;
                }
                String key = parseString(s, pos);
                skipWhitespace(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == ':') {
                    pos[0]++;
                }
                Object val = parseValue(s, pos);
                map.put(key, val);
                skipWhitespace(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == ',') {
                    pos[0]++;
                }
            }
            return map;
        }

        private static List<Object> parseArray(String s, int[] pos) {
            List<Object> list = new ArrayList<>();
            pos[0]++; // skip '['
            while (pos[0] < s.length()) {
                skipWhitespace(s, pos);
                if (pos[0] >= s.length() || s.charAt(pos[0]) == ']') {
                    pos[0]++;
                    break;
                }
                Object val = parseValue(s, pos);
                list.add(val);
                skipWhitespace(s, pos);
                if (pos[0] < s.length() && s.charAt(pos[0]) == ',') {
                    pos[0]++;
                }
            }
            return list;
        }

        private static String parseString(String s, int[] pos) {
            StringBuilder sb = new StringBuilder();
            pos[0]++; // skip opening '"'
            while (pos[0] < s.length()) {
                char c = s.charAt(pos[0]++);
                if (c == '"') break;
                if (c == '\\' && pos[0] < s.length()) {
                    char esc = s.charAt(pos[0]++);
                    if (esc == '"') sb.append('"');
                    else if (esc == '\\') sb.append('\\');
                    else if (esc == '/') sb.append('/');
                    else if (esc == 'n') sb.append('\n');
                    else if (esc == 'r') sb.append('\r');
                    else if (esc == 't') sb.append('\t');
                    else if (esc == 'b') sb.append('\b');
                    else if (esc == 'f') sb.append('\f');
                    else if (esc == 'u' && pos[0] + 4 <= s.length()) {
                        sb.append((char) Integer.parseInt(s.substring(pos[0], pos[0] + 4), 16));
                        pos[0] += 4;
                    }
                    else sb.append(esc);
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private static Boolean parseBoolean(String s, int[] pos) {
            if (s.startsWith("true", pos[0])) {
                pos[0] += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", pos[0])) {
                pos[0] += 5;
                return Boolean.FALSE;
            }
            return Boolean.FALSE;
        }

        private static Object parseNull(String s, int[] pos) {
            if (s.startsWith("null", pos[0])) pos[0] += 4;
            return null;
        }

        private static Object parseNumber(String s, int[] pos) {
            int start = pos[0];
            while (pos[0] < s.length() && (Character.isDigit(s.charAt(pos[0])) || "+-.eE".indexOf(s.charAt(pos[0])) >= 0)) {
                pos[0]++;
            }
            String num = s.substring(start, pos[0]);
            try {
                if (num.contains(".") || num.contains("e") || num.contains("E")) return Double.parseDouble(num);
                return Long.parseLong(num);
            } catch (Exception e) {
                return num;
            }
        }

        private static void skipWhitespace(String s, int[] pos) {
            while (pos[0] < s.length() && Character.isWhitespace(s.charAt(pos[0]))) {
                pos[0]++;
            }
        }

        public static String format(Object obj) {
            StringBuilder sb = new StringBuilder();
            formatValue(obj, 0, sb);
            sb.append("\n");
            return sb.toString();
        }

        @SuppressWarnings("unchecked")
        private static void formatValue(Object obj, int indent, StringBuilder sb) {
            if (obj == null) {
                sb.append("null");
            } else if (obj instanceof String) {
                sb.append("\"").append(escape((String) obj)).append("\"");
            } else if (obj instanceof Boolean || obj instanceof Number) {
                sb.append(obj.toString());
            } else if (obj instanceof Map) {
                Map<String, Object> map = (Map<String, Object>) obj;
                if (map.isEmpty()) {
                    sb.append("{}");
                    return;
                }
                sb.append("{\n");
                int size = map.size();
                int idx = 0;
                for (Map.Entry<String, Object> e : map.entrySet()) {
                    indent(indent + 4, sb);
                    sb.append("\"").append(escape(e.getKey())).append("\": ");
                    formatValue(e.getValue(), indent + 4, sb);
                    if (++idx < size) sb.append(",");
                    sb.append("\n");
                }
                indent(indent, sb);
                sb.append("}");
            } else if (obj instanceof List) {
                List<?> list = (List<?>) obj;
                if (list.isEmpty()) {
                    sb.append("[]");
                    return;
                }
                sb.append("[\n");
                int size = list.size();
                for (int i = 0; i < size; i++) {
                    indent(indent + 4, sb);
                    formatValue(list.get(i), indent + 4, sb);
                    if (i < size - 1) sb.append(",");
                    sb.append("\n");
                }
                indent(indent, sb);
                sb.append("]");
            }
        }

        private static void indent(int count, StringBuilder sb) {
            for (int i = 0; i < count; i++) sb.append(" ");
        }

        private static String escape(String s) {
            return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
        }
    }
}
