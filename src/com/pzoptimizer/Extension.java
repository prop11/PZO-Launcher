package com.pzoptimizer;

import java.util.Set;

/**
 * An engine extension shipped in its own jar with a Workshop mod (PZO Enhancements' PZOE.jar), loaded by Extensions
 * at premain. Its class transforms only exist when the jar is loaded, so players without the mod run none of its code.
 * Everything it touches in PZO is public API: AsmSupport, ShaderPatchHost, PZOLogger, FoliageLod hooks, the
 * ModApi ops it answers.
 */
public interface Extension {
    /** Bumped when anything an extension relies on changes; an extension built for another number is not loaded. */
    int API = 1;

    /** ModApi ops an extension doesn't answer return this, so the next one (or PZO's default) gets them. */
    Object UNHANDLED = new Object();

    int apiVersion();

    String name();

    /** Called once after loading, before any game class is transformed. */
    void init();

    /** Dotted names of classes it patches that can already be loaded at premain (retransformed once). */
    Set<String> earlyTargets();

    /**
     * Runs after PZO's own transform of every class, on PZO's result. Return null to leave the bytes alone. Called for
     * every class load, so it has to bail out on the class name first.
     */
    byte[] transform(ClassLoader loader, String internalName, byte[] bytes);

    /** A PZOApi call from Lua that PZO doesn't handle itself, or UNHANDLED. */
    Object modApi(String op, Object a, Object b, Object c);

    /** Whether to inspect a Lua source before compiling or looking it up in the cache. */
    default boolean readsLuaSource(String path) { return false; }

    /** Return the original source when the file is unsupported. */
    default String rewriteLuaSource(String path, String source) { return source; }

    /**
     * Instanced zombie batch, render thread: put the extension's per-character model shader values for this draw into
     * its property block, by uniform name (they become members of the instanced shader's per-instance struct).
     */
    default void instanceProperties(Object renderData, Object properties) {}

    default boolean permitsWorkerModelPreparation() { return false; }

    default void finishWorkerModelPreparation(Object slotData) {}

    /** Instanced zombie batch, render thread, the instanced program bound: set what is the same for the whole batch. */
    default void instancedProgram(int program) {}

    /** Optional PZO Enhancements bridge for Ahri's static character material program. */
    default boolean supportsAhriModelMaterials() { return false; }
    default void bindAhriModelMaterial(int program, Object renderData) {}
    /** Once per Ahri batch, program bound, before its draws: per-frame values such as the light map. */
    default void beginAhriModelBatch(int program) {}
    /**
     * Render thread: Ahri kept this chunk program bound from the chunk just drawn into the next one, with nothing run
     * in between. The next chunk start may skip binds that only depend on the frame.
     */
    default void ahriChunkKept(int program) {}
    default void forgetAhriModelProgram(int program) {}

    /** Lua shaderCommit: PZO committed its shader patches, commit whatever is staged here too. */
    void commit();

    /** Lua state reset (a new Lua state on load): drop everything mods registered. */
    void reset();
}
