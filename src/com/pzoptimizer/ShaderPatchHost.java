package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import zombie.core.opengl.ShaderProgram;
import zombie.core.opengl.ShaderUnit;
import zombie.core.opengl.RenderThread;
import zombie.iso.IsoChunk;
import zombie.iso.IsoChunkMap;
import zombie.iso.IsoWorld;
import zombie.iso.fboRenderChunk.FBORenderChunk;

/**
 * Shader source patches sent by other mods (PZO Enhancements) through PZOApi. Each patch names the shader files it
 * edits, a piece of text that has to occur exactly once in that file, and what replaces it. ${NAME} in the
 * replacement is filled from the defines the mod sets, so a slider only changes a define and the shader is rebuilt.
 *
 * Patches run inside ShaderUnit.compile (via ShaderEarlyDepth.load), after the game's own preprocessing. A patched
 * unit is test-compiled first; if the driver rejects it, or the text isn't found because a game update changed the
 * shader, the game's own source is used and the patch reports why.
 *
 * Registrations are staged and only take effect on commit, so a Lua reload (reset, then every mod registers again)
 * doesn't rebuild anything unless the result differs. Programs that loaded a changed file are flagged with the
 * same sourceFilesChanged bit the game's debug file watcher uses, and are refreshed on the render context.
 */
public final class ShaderPatchHost {

    public static final String OFF = "off", WAITING = "waiting", APPLIED = "applied", NO_MATCH = "nomatch",
        COMPILE_FAILED = "compilefailed", CONFLICT = "conflict", UNKNOWN = "unknown", UNSUPPORTED = "unsupported";

    enum AhriModelMaterial { STOCK, PZOE, UNSUPPORTED }

    private static final Set<String> AHRI_MODEL_FILES = Set.of("basiceffect_static.vert", "basiceffect.frag",
        "math.glsl", "hueshift.glsl");
    private static final Set<String> AHRI_PZOE_PATCHES = Set.of(
        "PZOE_MaterialsHead", "PZOE_MoreLightsHead", "PZOE_SnowCharsVHead", "PZOE_SnowCharsVStatic", "PZOE_SnowCharsFHead", "PZOE_SnowChars",
        "PZOE_SnowClipVHead", "PZOE_SnowClipVStatic", "PZOE_SnowClipFHead", "PZOE_SnowClipFCut", "PZOE_SnowClipFBand",
        "PZOE_WetCharsHead", "PZOE_WetChars", "PZOE_WaterlineVHead", "PZOE_WaterlineV", "PZOE_WaterlineFHead", "PZOE_Waterline",
        "PZOE_RimLightHead", "PZOE_RimLight", "PZOE_ModelLookVHead", "PZOE_ModelLookVStatic",
        "PZOE_ModelLightHead", "PZOE_ModelAOHead", "PZOE_WaxySkinHead", "PZOE_ModelLookPost",
        "PZOE_GoreVHeadS", "PZOE_GoreVBodyS", "PZOE_GoreFHead", "PZOE_GoreFBody");
    private static final Set<String> AHRI_SKINNED_FILES = Set.of("basiceffect.vert", "basiceffect.frag",
        "math.glsl", "hueshift.glsl");
    // The static set plus the PZOE patches that only touch the skinned vertex shader
    private static final Set<String> AHRI_PZOE_SKINNED_PATCHES = union(AHRI_PZOE_PATCHES, Set.of(
        "PZOE_SnowClipVSkin", "PZOE_SnowCharsVSkin", "PZOE_GoreVHead", "PZOE_GoreVFacing", "PZOE_GoreVBody",
        "PZOE_ModelLookVSkin"));

    private static Set<String> union(Set<String> first, Set<String> second) {
        var all = new java.util.HashSet<>(first);
        all.addAll(second);
        return Set.copyOf(all);
    }

    private static final class Patch {
        final String id;
        final Set<String> files;
        final String find, replace;
        boolean on;

        Patch(String id, Set<String> files, String find, String replace) {
            this.id = id;
            this.files = files;
            this.find = find;
            this.replace = replace;
        }
    }

    private static final class State {
        final Map<String, Patch> patches;
        final Map<String, String> defines;
        final AhriModelMaterial ahriModelMaterial;
        final AhriModelMaterial ahriSkinnedMaterial;
        final boolean ahriSkinnedVertexPatched;
        // A State never changes once made, so each file's signature is worked out once. Characters ask per draw.
        final java.util.concurrent.ConcurrentHashMap<String, String> signatures = new java.util.concurrent.ConcurrentHashMap<>();

        final boolean defaultSpritePatched;

        State(Map<String, Patch> patches, Map<String, String> defines) {
            this.defaultSpritePatched = patches.values().stream().anyMatch(p -> p.on
                && (p.files.contains("default.vert") || p.files.contains("default.frag")));
            this.patches = patches;
            this.defines = defines;
            this.ahriModelMaterial = classifyAhriModelMaterial(patches, AHRI_MODEL_FILES, AHRI_PZOE_PATCHES);
            this.ahriSkinnedMaterial = classifyAhriModelMaterial(patches, AHRI_SKINNED_FILES, AHRI_PZOE_SKINNED_PATCHES);
            this.ahriSkinnedVertexPatched = patches.values().stream()
                .anyMatch(patch -> patch.on && patch.files.contains("basiceffect.vert"));
        }
    }

    private static volatile State committed = new State(Collections.emptyMap(), Collections.emptyMap());
    // Render thread only, bumped on every shader unit compile
    static volatile int buildGeneration;
    // Game thread only (Lua)
    private static final Map<String, Patch> staged = new LinkedHashMap<>();
    private static final Map<String, String> stagedDefines = new HashMap<>();

    private static final Map<String, String> status = new ConcurrentHashMap<>();
    // Base file name -> programs that compiled it
    private static final Map<String, Map<ShaderProgram, Boolean>> programsByFile = new HashMap<>();
    private static final Set<ShaderProgram> pendingRefresh = new LinkedHashSet<>();
    // Patch ids in each program's current build, and programs that build without patches because a patched build
    // failed to link. A failed program is never rebuilt by the game, so without this whatever it draws is gone.
    private static final Map<ShaderProgram, Set<String>> patchedBuild = new WeakHashMap<>();
    private static final Set<ShaderProgram> paletteDisabled = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<ShaderProgram> palettePrograms = Collections.newSetFromMap(new WeakHashMap<>());
    private static final Set<ShaderProgram> stockOnly = Collections.newSetFromMap(new WeakHashMap<>());

    private static final class H {
        static final MethodHandle PARENT = parentGetter();
        static final MethodHandle CHANGED = changedSetter();
    }

    private ShaderPatchHost() {}

    private static MethodHandle parentGetter() {
        try {
            return MethodHandles.privateLookupIn(ShaderUnit.class, MethodHandles.lookup()).findGetter(ShaderUnit.class, "parentProgram", ShaderProgram.class);
        } catch (Throwable t) {
            PZOLogger.warn("[ShaderPatch] ShaderUnit.parentProgram not found, live rebuilds off: " + t);
            return null;
        }
    }

    private static MethodHandle changedSetter() {
        try {
            return MethodHandles.privateLookupIn(ShaderProgram.class, MethodHandles.lookup()).findSetter(ShaderProgram.class, "sourceFilesChanged", boolean.class);
        } catch (Throwable t) {
            PZOLogger.warn("[ShaderPatch] ShaderProgram.sourceFilesChanged not found, live rebuilds off: " + t);
            return null;
        }
    }

    static String baseName(String fileName) {
        String n = fileName.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        return (slash >= 0 ? n.substring(slash + 1) : n).toLowerCase(Locale.ROOT);
    }

    // ModApi ops, game thread

    static void reset() {
        staged.clear();
        stagedDefines.clear();
    }

    static boolean add(String id, String files, String find, String replace) {
        if (id == null || id.isEmpty() || files == null || find == null || find.isEmpty() || replace == null) return false;
        Set<String> set = new java.util.HashSet<>();
        for (String f : files.split("[;,]")) {
            String t = f.trim();
            if (!t.isEmpty()) set.add(baseName(t));
        }
        if (set.isEmpty()) return false;
        Patch old = staged.get(id);
        Patch p = new Patch(id, set, normalize(find), normalize(replace));
        p.on = old != null && old.on;
        staged.put(id, p);
        return true;
    }

    static boolean setOn(String id, boolean on) {
        Patch p = staged.get(id);
        if (p == null) return false;
        p.on = on;
        return true;
    }

    static void define(String name, String value) {
        if (name == null || name.isEmpty()) return;
        if (value == null) stagedDefines.remove(name);
        else stagedDefines.put(name, value);
    }

    /**
     * Whether a committed, switched-on patch puts s into a shader (a uniform name, say). For engine code that serves
     * many programs at once and can't ask each one; cheap enough for once a second, not per draw.
     */
    public static boolean liveTextContains(String s) {
        if (!anyLive || s == null) return false;
        for (Patch p : committed.patches.values()) {
            if (p.on && p.replace != null && p.replace.contains(s)) return true;
        }
        return false;
    }

    /** Whether any mod has shader patches live; hooks that only serve patched shaders return straight away without. */
    public static boolean anyLive() {
        return anyLive;
    }

    static boolean hasLiveModelPatch() {
        if (!anyLive) return false;
        for (Patch patch : committed.patches.values()) {
            if (!patch.on) continue;
            for (String file : patch.files) {
                if (file.startsWith("basiceffect")) return true;
            }
        }
        return false;
    }

    static AhriModelMaterial ahriModelMaterial() {
        return committed.ahriModelMaterial;
    }

    static boolean ahriSkinnedVertexPatched() {
        return committed.ahriSkinnedVertexPatched;
    }

    static AhriModelMaterial ahriSkinnedMaterial() {
        return committed.ahriSkinnedMaterial;
    }

    private static AhriModelMaterial classifyAhriModelMaterial(Map<String, Patch> patches, Set<String> files,
                                                               Set<String> allowed) {
        AhriModelMaterial material = AhriModelMaterial.STOCK;
        for (Patch patch : patches.values()) {
            if (!patch.on || Collections.disjoint(patch.files, files)) continue;
            if (!allowed.contains(patch.id)) return AhriModelMaterial.UNSUPPORTED;
            material = AhriModelMaterial.PZOE;
        }
        return material;
    }

    // Set on each commit, so the per-draw check is one field read
    private static volatile boolean anyLive;

    // Instanced zombie drawing (ZombieModelBatch). The instanced character program is built from the live patched
    // basicEffect pair (InstancedModelShader), worked out here from the stock preprocessed pair and the committed
    // patches, so it never depends on which program rebuilds first.
    public static volatile boolean generateInstanced;
    private static volatile String stockModelVert, stockModelFrag;
    private static volatile InstancedModelShader.Result instancedBuild;
    private static volatile String instancedSig, failedSig;
    private static volatile boolean instancedLinked;
    private static final Set<ShaderProgram> generatedPrograms = Collections.newSetFromMap(new WeakHashMap<>());
    private static final String MODEL_VERT = "basiceffect.vert", MODEL_FRAG = "basiceffect.frag";
    private static final String INST_VERT = "basiceffect_instanced.vert", INST_FRAG = "basiceffect_instanced.frag";

    private static String modelSignature(State s) {
        String known = s.signatures.get("\u0003model");
        if (known != null) return known;
        String made = signature(s, MODEL_VERT) + '\u0003' + signature(s, MODEL_FRAG);
        s.signatures.putIfAbsent("\u0003model", made);
        return made;
    }

    static boolean defaultSpritePatched() {
        return committed.defaultSpritePatched;
    }

    static boolean hasPatch(String file) {
        State s = committed;
        if (s == null) return false;
        for (Patch p : s.patches.values()) {
            if (p.on && p.files.contains(file)) return true;
        }
        return false;
    }

    /** The instanced character program holds the generated copy of the live basicEffect, linked. */
    public static boolean instancedReady() {
        String sig = instancedSig;
        if (!instancedLinked || sig == null || sig.equals(failedSig) || !sig.equals(modelSignature(committed))) return false;
        for (Patch p : committed.patches.values()) {
            if (p.on && (p.files.contains(MODEL_VERT) || p.files.contains(MODEL_FRAG)) && COMPILE_FAILED.equals(status.get(p.id))) return false;
        }
        return true;
    }

    /** The per-instance members of the generated program (empty before it's built). */
    public static java.util.List<InstancedModelShader.Member> instancedMembers() {
        InstancedModelShader.Result r = instancedBuild;
        return r == null ? java.util.List.of() : r.members;
    }

    private static volatile String retriedSig;

    /**
     * The instanced program was built before the basicEffect pair was known (or by the game's own copy): rebuild it
     * once per patch mix so it gets the generated pair. Render thread.
     */
    public static void retryInstanced(ShaderProgram prog) {
        if (!generateInstanced || prog == null || instancedLinked || stockModelVert == null || stockModelFrag == null) return;
        String sig = modelSignature(committed);
        if (sig.equals(failedSig) || sig.equals(retriedSig)) return;
        retriedSig = sig;
        rebuild(prog);
    }

    private static String instancedSource(ShaderUnit unit, ShaderProgram prog, String base, String code) {
        String v = stockModelVert, f = stockModelFrag;
        if (!generateInstanced || v == null || f == null) return code;
        State s = committed;
        String sig = modelSignature(s);
        if (sig.equals(failedSig)) return code;
        InstancedModelShader.Result r = instancedBuild;
        if (r == null || !sig.equals(instancedSig)) {
            List<Patch> ignored = new ArrayList<>();
            String vertex = patch(s, MODEL_VERT, v, ignored);
            if (LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled() && !ZombiePaletteShader.compatible(vertex)) return code;
            r = InstancedModelShader.generate(vertex, patch(s, MODEL_FRAG, f, ignored),
                LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled());
            if (r.failure != null) {
                failedSig = sig;
                PZOLogger.warn("[ShaderPatch] instanced characters keep the game's shader: " + r.failure);
                return code;
            }
            instancedBuild = r;
            instancedSig = sig;
        }
        String out = base.equals(INST_VERT) ? r.vert : r.frag;
        String err = testCompile(unit, out);
        if (err != null) {
            failedSig = sig;
            PZOLogger.warn("[ShaderPatch] generated " + base + " didn't compile, instanced characters keep the game's shader: " + err.trim());
            return code;
        }
        instancedLinked = false;
        if (prog != null) {
            synchronized (stockOnly) {
                generatedPrograms.add(prog);
            }
        }
        PZOLogger.info("[ShaderPatch] " + base + ": generated from the live basicEffect (" + r.members.size() + " instance values)");
        return out;
    }

    static String statusOf(String id) {
        if (id == null) return UNKNOWN;
        Patch p = committed.patches.get(id);
        if (p == null) return UNKNOWN;
        if (!p.on) return OFF;
        return status.getOrDefault(id, WAITING);
    }

    /** Makes the staged patches live and flags the programs whose source changes. Returns how many were flagged. */
    public static int commit() {
        Map<String, Patch> copy = new LinkedHashMap<>();
        for (Patch p : staged.values()) {
            Patch c = new Patch(p.id, p.files, p.find, p.replace);
            c.on = p.on;
            copy.put(c.id, c);
        }
        State next = new State(Collections.unmodifiableMap(copy), Collections.unmodifiableMap(new HashMap<>(stagedDefines)));
        State prev = committed;

        Set<String> changedFiles = new java.util.HashSet<>();
        Set<String> files = new java.util.HashSet<>();
        for (Patch p : prev.patches.values()) files.addAll(p.files);
        for (Patch p : next.patches.values()) files.addAll(p.files);
        for (String f : files) {
            if (!signature(prev, f).equals(signature(next, f))) changedFiles.add(f);
        }
        committed = next;
        if (!changedFiles.isEmpty()) {
            // A new mix of patches gets another try
            synchronized (stockOnly) {
                stockOnly.clear();
                if (changedFiles.contains(MODEL_VERT) || changedFiles.contains(MODEL_FRAG)) paletteDisabled.clear();
            }
        }
        boolean live = false;
        for (Patch p : next.patches.values()) live |= p.on;
        anyLive = live;
        for (Patch p : next.patches.values()) {
            if (!p.on || !Collections.disjoint(p.files, changedFiles)) status.remove(p.id);
        }
        if (changedFiles.isEmpty()) return 0;
        if (changedFiles.contains(MODEL_VERT) || changedFiles.contains(MODEL_FRAG)) {
            instancedLinked = false;
            changedFiles.add(INST_VERT);
            changedFiles.add(INST_FRAG);
        }
        int n = flagPrograms(changedFiles);
        if (n > 0 && (changedFiles.contains("tilewithdepth.frag") || changedFiles.contains("seamfix2.frag")
                || changedFiles.contains("opaquewithdepth.frag"))) redrawChunks();
        PZOLogger.info("[ShaderPatch] " + changedFiles + " changed, " + n + " shader program(s) will rebuild");
        return n;
    }

    // What a file's patched source depends on: the live patches touching it with their filled-in text
    private static String signature(State s, String file) {
        String known = s.signatures.get(file);
        if (known != null) return known;
        StringBuilder sb = new StringBuilder();
        for (Patch p : s.patches.values()) {
            if (p.on && p.files.contains(file)) sb.append(p.id).append('\u0001').append(p.find).append('\u0001').append(fill(p.replace, s.defines)).append('\u0002');
        }
        String made = sb.toString();
        s.signatures.putIfAbsent(file, made);
        return made;
    }

    private static int flagPrograms(Set<String> files) {
        if (H.CHANGED == null) return 0;
        Set<ShaderProgram> list = new LinkedHashSet<>();
        synchronized (programsByFile) {
            for (String f : files) {
                Map<ShaderProgram, Boolean> m = programsByFile.get(f);
                if (m != null) list.addAll(m.keySet());
            }
        }
        list.remove(null);
        list.removeIf(program -> {
            try {
                H.CHANGED.invokeExact(program, true);
                return false;
            } catch (Throwable t) {
                PZOLogger.warn("[ShaderPatch] couldn't flag " + program.getName() + ": " + t);
                return true;
            }
        });
        if (list.isEmpty()) return 0;
        boolean queue;
        synchronized (pendingRefresh) {
            queue = pendingRefresh.isEmpty();
            pendingRefresh.addAll(list);
        }
        if (queue) RenderThread.queueInvokeOnRenderContext(ShaderPatchHost::refreshPrograms);
        return list.size();
    }

    private static void refreshPrograms() {
        List<ShaderProgram> pending;
        synchronized (pendingRefresh) {
            pending = new ArrayList<>(pendingRefresh);
            pendingRefresh.clear();
        }
        for (ShaderProgram program : pending) {
            try {
                program.getShaderID();
            } catch (Throwable t) {
                PZOLogger.warn("[ShaderPatch] couldn't refresh " + program.getName() + ": " + t);
            }
        }
    }

    private static void redrawChunks() {
        var cell = IsoWorld.instance == null ? null : IsoWorld.instance.currentCell;
        if (cell == null) return;
        Set<IsoChunk> dirty = new LinkedHashSet<>();
        int width = IsoChunkMap.chunkGridWidth;
        for (int player = 0; player < 4; player++) {
            IsoChunkMap map = cell.getChunkMap(player);
            if (map == null) continue;
            for (int y = 0; y < width; y++) {
                for (int x = 0; x < width; x++) {
                    IsoChunk chunk = map.getChunk(x, y);
                    if (chunk != null && dirty.add(chunk)) chunk.invalidateRenderChunkLevels(FBORenderChunk.DIRTY_REDRAW);
                }
            }
        }
    }

    // Render thread, from ShaderUnit.compile

    static String apply(ShaderUnit unit, String fileName, String code) {
        // Anything caching uniform locations re-queries after a rebuild; drivers can hand the same program id back
        buildGeneration++;
        if (code == null || fileName == null) return code;
        String base = baseName(fileName);
        ShaderProgram prog = remember(unit, base);
        if (modelFile(base) && zombie.core.Core.getInstance().getUseOpenGL21()) {
            for (Patch p : committed.patches.values()) {
                if (p.on && p.files.contains(base)) status.put(p.id, UNSUPPORTED);
            }
            return code;
        }
        if (base.equals(MODEL_VERT)) stockModelVert = code;
        else if (base.equals(MODEL_FRAG)) stockModelFrag = code;
        else if (base.equals(INST_VERT) || base.equals(INST_FRAG)) return instancedSource(unit, prog, base, code);
        State s = committed;
        if (prog != null) {
            synchronized (stockOnly) {
                if (stockOnly.contains(prog)) return code;
            }
        }

        List<Patch> applied = new ArrayList<>(2);
        String out = s.patches.isEmpty() ? code : patch(s, base, code, applied);
        if (!applied.isEmpty()) {
            String err = testCompile(unit, out);
            if (err != null) {
                for (Patch p : applied) status.put(p.id, COMPILE_FAILED);
                PZOLogger.warn("[ShaderPatch] " + base + " didn't compile with " + ids(applied) + ", using the game's shader: " + err.trim());
                return code;
            }
        }
        for (Patch p : applied) status.put(p.id, APPLIED);
        if (prog != null && !applied.isEmpty()) {
            synchronized (stockOnly) {
                Set<String> set = patchedBuild.computeIfAbsent(prog, k -> new LinkedHashSet<>());
                for (Patch p : applied) set.add(p.id);
            }
        }
        if (!applied.isEmpty()) PZOLogger.info("[ShaderPatch] " + base + ": " + ids(applied));

        if (prog == null || !base.equals(MODEL_VERT) || !LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()
                || !ZombieFramePalettePatch.installed) return out;
        synchronized (stockOnly) {
            if (paletteDisabled.contains(prog)) return out;
        }
        String paletteSource = ZombieFramePalette.shaderSource(out, ZombieFramePalette.storageAvailable());
        if (!paletteSource.equals(out) && testCompile(unit, paletteSource) == null) {
            synchronized (stockOnly) {
                palettePrograms.add(prog);
            }
            return paletteSource;
        }
        return out;
    }

    /** Render thread, after ShaderProgram.compile's link. A patched program that didn't link is rebuilt stock. */
    static void linked(Object owner, boolean ok) {
        if (!(owner instanceof ShaderProgram prog)) return;
        if (LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled()) ZombieFramePalette.invalidateProgram(prog);
        boolean generated, retryPalette;
        synchronized (stockOnly) {
            generated = generatedPrograms.remove(prog);
            retryPalette = palettePrograms.remove(prog) && !ok && paletteDisabled.add(prog);
            if (retryPalette) patchedBuild.remove(prog);
        }
        if (retryPalette) {
            PZOLogger.warn("[ZombieFramePalette] Program link failed, retrying the character shader with its patches");
            rebuild(prog);
            return;
        }
        if (generated) {
            if (ok) {
                instancedLinked = true;
                return;
            }
            failedSig = instancedSig;
            PZOLogger.warn("[ShaderPatch] generated instanced character program didn't link, rebuilding it with the game's shader");
            rebuild(prog);
            return;
        }
        Set<String> ids;
        synchronized (stockOnly) {
            ids = patchedBuild.remove(prog);
            if (ok || ids == null || ids.isEmpty() || !stockOnly.add(prog)) return;
        }
        for (String id : ids) status.put(id, COMPILE_FAILED);
        PZOLogger.warn("[ShaderPatch] " + prog.getName() + " didn't link with " + String.join(", ", ids)
            + ", rebuilding it with the game's shader");
        rebuild(prog);
    }

    private static void rebuild(ShaderProgram prog) {
        if (H.CHANGED == null) return;
        try {
            // compile() clears this flag before it starts, so set now it marks the next getShaderID for a rebuild
            H.CHANGED.invokeExact(prog, true);
        } catch (Throwable t) {
            PZOLogger.warn("[ShaderPatch] couldn't flag " + prog.getName() + " for a rebuild: " + t);
            return;
        }
        boolean queue;
        synchronized (pendingRefresh) {
            queue = pendingRefresh.isEmpty();
            pendingRefresh.add(prog);
        }
        if (queue) RenderThread.queueInvokeOnRenderContext(ShaderPatchHost::refreshPrograms);
    }

    // On OpenGL 2.1 (macOS) the game rewrites its shaders to GLSL 1.20 before patches go in. The character and
    // vehicle patches are written for 3.30 and span both stages, so one stage failing broke the whole program's link.
    static boolean modelFile(String base) {
        return base.startsWith("basiceffect") || base.startsWith("animaleffect") || base.startsWith("vehicle");
    }

    // The live patches for this file applied to code; the ones that matched go into applied. Every patch is matched
    // against the game's text, not another patch's output. Two that edit overlapping text can't both be right, so
    // the one registered first wins and the other reports CONFLICT.
    private static String patch(State s, String base, String code, List<Patch> applied) {
        String src = null;
        List<int[]> spans = new ArrayList<>(2);
        List<Patch> chosen = new ArrayList<>(2);
        for (Patch p : s.patches.values()) {
            if (!p.on || !p.files.contains(base)) continue;
            if (src == null) src = normalize(code);
            int at = src.indexOf(p.find);
            if (at < 0 || src.indexOf(p.find, at + 1) >= 0) {
                // Missing here can still match another of its files; only report when no file had it
                status.putIfAbsent(p.id, NO_MATCH);
                PZOLogger.warn("[ShaderPatch] " + p.id + ": text not found exactly once in " + base + ", left as the game has it");
                continue;
            }
            int end = at + p.find.length();
            Patch clash = null;
            for (int i = 0; i < spans.size(); i++) {
                if (at < spans.get(i)[1] && spans.get(i)[0] < end) clash = chosen.get(i);
            }
            if (clash != null) {
                status.put(p.id, CONFLICT);
                PZOLogger.warn("[ShaderPatch] " + p.id + " edits the same part of " + base + " as " + clash.id + ", left off");
                continue;
            }
            spans.add(new int[] {at, end});
            chosen.add(p);
        }
        if (chosen.isEmpty()) return code;
        // Last position first, so earlier offsets still hold
        Integer[] order = new Integer[chosen.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> Integer.compare(spans.get(b)[0], spans.get(a)[0]));
        StringBuilder out = new StringBuilder(src);
        for (int i : order) out.replace(spans.get(i)[0], spans.get(i)[1], fill(chosen.get(i).replace, s.defines));
        applied.addAll(chosen);
        return out.toString();
    }

    /** Offline checks: the committed patches applied to an already preprocessed file, no GL involved. */
    static String patchForTest(String fileName, String code, List<String> appliedIds) {
        List<Patch> applied = new ArrayList<>();
        String out = patch(committed, baseName(fileName), code, applied);
        for (Patch p : applied) appliedIds.add(p.id);
        return out;
    }

    private static ShaderProgram remember(ShaderUnit unit, String base) {
        if (H.PARENT == null || unit == null) return null;
        try {
            ShaderProgram prog = (ShaderProgram) H.PARENT.invokeExact(unit);
            if (prog == null) return null;
            synchronized (programsByFile) {
                programsByFile.computeIfAbsent(base, k -> new WeakHashMap<>()).put(prog, Boolean.TRUE);
            }
            return prog;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // Compiles the patched source on its own and returns the driver's log on failure, null when it compiled. Every
    // unit compiles standalone in this game (ShaderUnit.combineShaderSources is never set).
    // The test compile doubled every patched compile (the chunk shader is ~100 KB, so a card flip cost two long
    // compiles on the render thread). Sources this driver already compiled fine are remembered, in memory and in
    // pzo_shader_ok.txt next to the log, keyed by renderer, driver version and source, so they skip straight to the
    // game's own compile. Failures are never remembered: they're rare and get tested again.
    private static final Set<String> compiledOk = ConcurrentHashMap.newKeySet();
    private static volatile String driverKey;
    private static java.io.File okFile;
    private static boolean okLoaded;

    private static String testCompile(ShaderUnit unit, String src) {
        try {
            int type = unit.getType() == ShaderUnit.Type.Vert ? 0x8B31 : 0x8B30;
            String key = verdictKey(type, src);
            if (key != null && compiledOk.contains(key)) return null;
            int s = org.lwjgl.opengl.GL20.glCreateShader(type);
            if (s == 0) return null;
            try {
                org.lwjgl.opengl.GL20.glShaderSource(s, src);
                org.lwjgl.opengl.GL20.glCompileShader(s);
                if (org.lwjgl.opengl.GL20.glGetShaderi(s, 0x8B81) != 0) {
                    if (key != null && compiledOk.add(key)) saveVerdict(key);
                    return null;
                }
                String log = org.lwjgl.opengl.GL20.glGetShaderInfoLog(s, 4096);
                return log == null || log.isEmpty() ? "compile failed" : log;
            } finally {
                org.lwjgl.opengl.GL20.glDeleteShader(s);
            }
        } catch (Throwable t) {
            return "test compile threw " + t;
        }
    }

    // Render thread (GL context current)
    private static String verdictKey(int type, String src) {
        try {
            if (driverKey == null) {
                driverKey = org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_RENDERER) + "|"
                    + org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_VERSION);
                loadVerdicts();
            }
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(driverKey.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            md.update((byte) (type & 0xFF));
            md.update(src.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(md.digest());
        } catch (Throwable t) {
            return null;
        }
    }

    private static void loadVerdicts() {
        if (okLoaded) return;
        okLoaded = true;
        try {
            okFile = new java.io.File(ZomboidDir.sub("Lua"), "pzo_shader_ok.txt");
            if (!okFile.isFile()) return;
            List<String> lines = java.nio.file.Files.readAllLines(okFile.toPath());
            // Old entries from other shader versions pile up; start over past a few thousand
            if (lines.size() > 4000) {
                java.nio.file.Files.delete(okFile.toPath());
                return;
            }
            for (String l : lines) {
                String t = l.trim();
                if (t.length() == 64) compiledOk.add(t);
            }
        } catch (Throwable t) {
            PZOLogger.warn("[ShaderPatch] couldn't read compile verdicts: " + t);
        }
    }

    private static void saveVerdict(String key) {
        if (okFile == null) return;
        try {
            java.nio.file.Files.writeString(okFile.toPath(), key + "\n", java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
        }
    }

    /** ${NAME} filled from the committed defines, for bake passes. */
    public static String fillCommitted(String text) {
        return fill(text == null ? "" : text, committed.defines);
    }

    private static String fill(String text, Map<String, String> defines) {
        if (text.indexOf("${") < 0) return text;
        StringBuilder sb = new StringBuilder(text.length() + 16);
        int i = 0;
        while (i < text.length()) {
            int start = text.indexOf("${", i);
            if (start < 0) break;
            int end = text.indexOf('}', start + 2);
            if (end < 0) break;
            sb.append(text, i, start);
            String v = defines.get(text.substring(start + 2, end));
            sb.append(v != null ? v : "0.0");
            i = end + 1;
        }
        sb.append(text, i, text.length());
        return sb.toString();
    }

    // The game's shader files use CRLF; patches are matched and written with plain \n
    private static String normalize(String s) {
        return s.indexOf('\r') < 0 ? s : s.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String ids(List<Patch> list) {
        StringBuilder sb = new StringBuilder();
        for (Patch p : list) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(p.id);
        }
        return sb.toString();
    }

    public static String summary() {
        State s = committed;
        int on = 0;
        for (Patch p : s.patches.values()) if (p.on) on++;
        StringBuilder sb = new StringBuilder("Shader patches from mods: " + s.patches.size() + " registered, " + on + " on");
        for (Patch p : s.patches.values()) {
            if (p.on) sb.append("; ").append(p.id).append('=').append(statusOf(p.id));
        }
        return sb.toString();
    }
}
