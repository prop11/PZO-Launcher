package com.pzoptimizer;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.Shader;
import zombie.core.textures.TextureDraw;
import zombie.iso.fboRenderChunk.FBORenderTrees;
import zombie.viewCone.ChunkRenderShader;

/**
 * Step 3.0 counters for the render thread's command replay: how many runs a frame has and why each one starts, how
 * often chunk draws rebind their shader, and how trees flush. Read-only. Only installed with
 * -Dpzo.ahriWorldDiagnostics=true, so normal play never runs any of it.
 */
public final class AhriWorldStats {
    private static final long LOG_EVERY_NS = 10_000_000_000L;

    // Why a run started, compared with the run before it in the same batch
    static final int BATCH_START = 0, COMMANDS = 1, AFTER_COMMANDS = 2, TEXTURE = 3, TEXTURE_EXTRA = 4, ATTRIB = 5,
        STYLE = 6, OTHER = 7;
    private static final String[] REASONS = {"batch_start", "commands", "after_commands", "texture", "texture_extra",
        "attrib", "style", "other"};

    private static final long[] reasons = new long[REASONS.length];
    // Sized on first use: nothing here may load a game class before the game does
    private static long[] commandTypes;
    private static final Map<String, long[]> drawers = new HashMap<>();
    private static long frames, batches, uiBatches, uiRuns, runs, quads;
    private static long chunkDraws, chunkProgramSwitches, chunkCommandsBetween;
    private static long treeDrawers, trees, treeStencil, treeTransparent, treeFlushes, treeBatchedFlushes;
    private static int lastChunkProgram, lastShaderProgram;
    private static boolean commandSinceChunk;
    private static Object lastState;
    private static long windowStart, windowFrames;
    private static final long[] windowReasons = new long[REASONS.length];
    private static long windowChunkDraws, windowChunkSwitches, windowTrees, windowTreeFlushes, windowTreeBatched;

    private static boolean ready, failed;
    private static Field texture0, texture1, texture2, attrib, style, length, ops, treeList, treeStencilField,
        treeTransparentField;
    private static final HashMap<Integer, Boolean> chunkPrograms = new HashMap<>();

    private AhriWorldStats() {}

    /** Called at the start of RingBuffer.render(), before the runs replay and clear their command lists. */
    public static void runs(Object[] stateRuns, int count) {
        if (failed) return;
        zombie.core.sprite.SpriteRenderState state;
        try {
            state = SpriteRenderer.instance.getRenderingState();
        } catch (Throwable t) {
            failed = true;
            PZOLogger.error("[Ahri] World counters turned off after an error", t);
            return;
        }
        record(stateRuns, count, state, state.stateUi.active);
    }

    static void record(Object[] stateRuns, int count, Object state, boolean ui) {
        if (failed) return;
        try {
            if (!ready) {
                if (count == 0) return;
                prepare(stateRuns[0].getClass());
            }
            countFrame(state);
            // UI is mostly mod drawing and stays stock, so it only gets a total
            if (ui) {
                uiBatches++;
                uiRuns += count;
                return;
            }
            batches++;
            Object previous = null;
            for (int i = 0; i < count; i++) {
                Object run = stateRuns[i];
                List<?> commands = (List<?>) ops.get(run);
                int reason = commands.isEmpty() ? reason(previous, run) : COMMANDS;
                reasons[reason]++;
                windowReasons[reason]++;
                runs++;
                if (commands.isEmpty()) {
                    quads += length.getInt(run) / 4;
                } else {
                    for (int c = 0, n = commands.size(); c < n; c++) command((TextureDraw) commands.get(c));
                }
                previous = run;
            }
            maybeLog();
        } catch (Throwable t) {
            failed = true;
            PZOLogger.error("[Ahri] World counters turned off after an error", t);
        }
    }

    private static int reason(Object previous, Object run) throws IllegalAccessException {
        if (previous == null) return BATCH_START;
        if (!((List<?>) ops.get(previous)).isEmpty()) return AFTER_COMMANDS;
        if (texture0.get(previous) != texture0.get(run)) return TEXTURE;
        if (texture1.get(previous) != texture1.get(run) || texture2.get(previous) != texture2.get(run)) return TEXTURE_EXTRA;
        if (attrib.getByte(previous) != attrib.getByte(run)) return ATTRIB;
        Object a = style.get(previous), b = style.get(run);
        if (a != b && (a == null || b == null
                || ((zombie.core.Styles.Style) a).getStyleID() != ((zombie.core.Styles.Style) b).getStyleID())) return STYLE;
        return OTHER;
    }

    private static void command(TextureDraw draw) throws IllegalAccessException {
        commandTypes[draw.type.ordinal()]++;
        if (draw.type == TextureDraw.Type.StartShader) {
            int program = draw.a;
            if (program != 0 && isChunkProgram(program)) {
                chunkDraws++;
                windowChunkDraws++;
                if (lastChunkProgram != 0 && lastShaderProgram != program) {
                    chunkProgramSwitches++;
                    windowChunkSwitches++;
                }
                if (commandSinceChunk) chunkCommandsBetween++;
                lastChunkProgram = program;
                commandSinceChunk = false;
            } else if (program != 0) {
                commandSinceChunk = true;
            }
            if (program != 0) lastShaderProgram = program;
            return;
        }
        if (draw.type == TextureDraw.Type.glDraw) return;
        commandSinceChunk = true;
        if (draw.drawer == null) return;
        drawers.computeIfAbsent(draw.drawer.getClass().getName(), k -> new long[1])[0]++;
        if (draw.drawer instanceof FBORenderTrees treeDrawer) trees(treeDrawer);
    }

    private static void trees(FBORenderTrees drawer) throws IllegalAccessException {
        treeDrawers++;
        List<?> list = (List<?>) treeList.get(drawer);
        boolean inPlainRun = false;
        for (int i = 0, n = list.size(); i < n; i++) {
            Object tree = list.get(i);
            boolean stencil = treeStencilField.getBoolean(tree);
            boolean transparent = treeTransparentField.getBoolean(tree);
            trees++;
            windowTrees++;
            if (stencil) treeStencil++;
            if (transparent) treeTransparent++;
            // Stock flushes once per tree, three times with stencil
            int flushes = stencil ? 3 : 1;
            treeFlushes += flushes;
            windowTreeFlushes += flushes;
            // 3.2 would merge a run of plain trees into one flush; stencil and transparent trees keep theirs
            boolean plain = !stencil && !transparent;
            if (!plain) {
                treeBatchedFlushes += flushes;
                windowTreeBatched += flushes;
            } else if (!inPlainRun) {
                treeBatchedFlushes++;
                windowTreeBatched++;
            }
            inPlainRun = plain;
        }
    }

    private static boolean isChunkProgram(int program) {
        Boolean known = chunkPrograms.get(program);
        if (known == null) {
            Shader shader = Shader.ShaderMap.get(program);
            known = shader != null && shader.getClass() == ChunkRenderShader.class;
            // A rebuilt shader can reuse the id, so only remember the answer for a known shader
            if (shader != null) chunkPrograms.put(program, known);
        }
        return known;
    }

    private static void countFrame(Object state) {
        // The game rotates its render states, so a new one means a new frame
        if (state == lastState) return;
        lastState = state;
        frames++;
        windowFrames++;
        lastChunkProgram = 0;
        lastShaderProgram = 0;
        commandSinceChunk = false;
    }

    private static void maybeLog() {
        long now = System.nanoTime();
        if (windowStart == 0) windowStart = now;
        if (now - windowStart < LOG_EVERY_NS || windowFrames == 0) return;
        double f = windowFrames;
        StringBuilder line = new StringBuilder("[Ahri] World per frame over ").append(windowFrames).append(" frames: runs");
        long total = 0;
        for (long r : windowReasons) total += r;
        line.append(' ').append(String.format("%.0f", total / f)).append(" (");
        for (int i = 0; i < REASONS.length; i++) {
            if (i > 0) line.append(", ");
            line.append(REASONS[i]).append(' ').append(String.format("%.0f", windowReasons[i] / f));
        }
        line.append("), chunk draws ").append(String.format("%.0f", windowChunkDraws / f))
            .append(" with ").append(String.format("%.0f", windowChunkSwitches / f)).append(" program switches")
            .append(", trees ").append(String.format("%.0f", windowTrees / f))
            .append(" flushing ").append(String.format("%.0f", windowTreeFlushes / f))
            .append(" times (").append(String.format("%.0f", windowTreeBatched / f)).append(" if batched)");
        PZOLogger.info(line.toString());
        // Without the benchmark there's nowhere else to read the model counters during a play session
        if (AhriOpaqueModelPass.diagnostics) PZOLogger.info("[Ahri] Model counters so far: " + AhriOpaqueModelPass.diagnosticJson());
        if (LaunchOptimization.AHRI_TREE_BATCHING.enabled()) PZOLogger.info("[Ahri] Tree batching so far: " + AhriTreeBatch.diagnosticJson());
        if (LaunchOptimization.AHRI_SHADOW_BATCHING.enabled()) PZOLogger.info("[Ahri] Shadow batching so far: " + AhriShadowBatch.diagnosticJson());
        if (LaunchOptimization.AHRI_VISPOLY.enabled()) PZOLogger.info("[Ahri] Visibility polygon so far: " + AhriVisPoly.diagnosticJson());
        if (LaunchOptimization.AHRI_SPRITE_SHADER.enabled()) PZOLogger.info("[Ahri] World sprite shader so far: " + AhriSpriteShader.diagnosticJson());
        PZOLogger.info("[Ahri] GL state tracker so far: " + AhriGlState.diagnosticJson());
        if (LaunchOptimization.AHRI_GAME.enabled()) {
            PZOLogger.info("[Ahri] Shadow prep so far: " + AhriShadowPrep.diagnosticJson());
            PZOLogger.info("[Ahri] Sim prep so far: " + AhriSimPrep.diagnosticJson());
            if (Boolean.getBoolean("pzo.ahriOverlap")) PZOLogger.info("[Ahri] Frame overlap so far: " + AhriFrameOverlap.diagnosticJson());
        }
        windowStart = now;
        windowFrames = 0;
        java.util.Arrays.fill(windowReasons, 0);
        windowChunkDraws = windowChunkSwitches = windowTrees = windowTreeFlushes = windowTreeBatched = 0;
    }

    private static void prepare(Class<?> runClass) throws ReflectiveOperationException {
        texture0 = field(runClass, "texture0");
        texture1 = field(runClass, "texture1");
        texture2 = field(runClass, "texture2");
        attrib = field(runClass, "useAttribArray");
        style = field(runClass, "style");
        length = field(runClass, "length");
        ops = field(runClass, "ops");
        commandTypes = new long[TextureDraw.Type.values().length];
        treeList = field(FBORenderTrees.class, "trees");
        Class<?> tree = Class.forName("zombie.iso.fboRenderChunk.FBORenderTrees$Tree", false, FBORenderTrees.class.getClassLoader());
        treeStencilField = field(tree, "useStencil");
        treeTransparentField = field(tree, "transparent");
        ready = true;
        PZOLogger.info("[Ahri] World counters on (pzo.ahriWorldDiagnostics)");
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    static String diagnosticJson() {
        double f = Math.max(1, frames);
        if (commandTypes == null) return "{\"frames\":0,\"failed\":" + failed + "}";
        StringBuilder json = new StringBuilder("{\"frames\":").append(frames).append(",\"batches\":").append(batches)
            .append(",\"ui_batches\":").append(uiBatches).append(",\"ui_runs_per_frame\":").append(round(uiRuns / f))
            .append(",\"runs_per_frame\":").append(round(runs / f)).append(",\"sprite_quads_per_frame\":").append(round(quads / f))
            .append(",\"run_reasons_per_frame\":{");
        for (int i = 0; i < REASONS.length; i++) {
            if (i > 0) json.append(',');
            json.append('"').append(REASONS[i]).append("\":").append(round(reasons[i] / f));
        }
        json.append("},\"commands_per_frame\":{");
        boolean first = true;
        TextureDraw.Type[] types = TextureDraw.Type.values();
        for (int i = 0; i < types.length; i++) {
            if (commandTypes[i] == 0) continue;
            if (!first) json.append(',');
            first = false;
            json.append('"').append(types[i].name()).append("\":").append(round(commandTypes[i] / f));
        }
        json.append("},\"drawers_per_frame\":{");
        first = true;
        List<Map.Entry<String, long[]>> sorted = new ArrayList<>(drawers.entrySet());
        sorted.sort((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]));
        for (var e : sorted) {
            if (!first) json.append(',');
            first = false;
            json.append('"').append(e.getKey()).append("\":").append(round(e.getValue()[0] / f));
        }
        json.append("},\"chunk_draws_per_frame\":").append(round(chunkDraws / f))
            .append(",\"chunk_program_switches_per_frame\":").append(round(chunkProgramSwitches / f))
            .append(",\"chunk_draws_after_other_commands_per_frame\":").append(round(chunkCommandsBetween / f))
            .append(",\"tree_drawers_per_frame\":").append(round(treeDrawers / f))
            .append(",\"trees_per_frame\":").append(round(trees / f))
            .append(",\"stencil_trees_per_frame\":").append(round(treeStencil / f))
            .append(",\"transparent_trees_per_frame\":").append(round(treeTransparent / f))
            .append(",\"tree_flushes_per_frame\":").append(round(treeFlushes / f))
            .append(",\"tree_flushes_if_batched_per_frame\":").append(round(treeBatchedFlushes / f))
            .append(",\"failed\":").append(failed).append('}');
        return json.toString();
    }

    private static String round(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }
}
