package com.pzoptimizer.alife;

import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaManager;
import zombie.characters.IsoZombie;

public final class NativeFootsteps {
    private static final String HUMAN_FOOTSTEPS = "HumanFootstepsCombined";
    private static boolean broken;

    private NativeFootsteps() {}

    public static boolean overlaps(IsoZombie shell) {
        if (broken || !SourcePins.ok(SourcePins.FOOTSTEPS) || shell == null) return false;
        try {
            if (!shell.hasModData()) return false;
            KahluaTable marks = shell.getModData();
            if (marks.rawget("ProjectALifeOwned") != Boolean.TRUE || shell.isDead()) return false;
            if (!humanStep(LuaManager.env, shell, marks)) return false;

            // Only suppress a native footstep while an A-Life step is still playing.
            var emitter = shell.getEmitter();
            return emitter != null && emitter.isPlaying(HUMAN_FOOTSTEPS);
        } catch (RuntimeException | LinkageError e) {
            broken = true;
            com.pzoptimizer.PZOLogger.warn("[PZOAmodOptim] native footstep guard off for this session: " + e);
            return false;
        }
    }

    static boolean humanStep(KahluaTable env, Object shell, KahluaTable marks) {
        Object uid = marks.rawget("ProjectALifeUID");
        if (!(uid instanceof String) || !(marks.rawget("ProjectALifeGeneration") instanceof Double generation)) return false;
        KahluaTable bridge = ALifeGate.table(env, "PZOAmodOptimBridge");
        if (bridge == null || bridge.rawget("disableFootstepGuard") == Boolean.TRUE) return false;
        KahluaTable pa = ALifeGate.table(env, "ProjectALife");
        KahluaTable owned = ALifeGate.table(ALifeGate.table(pa, "AIFence"), "owned");
        if (owned == null || owned.rawget(shell) != Boolean.TRUE) return false;
        KahluaTable byUid = ALifeGate.table(ALifeGate.table(pa, "NpcFootsteps"), "byUid");
        if (byUid == null || !(byUid.rawget(uid) instanceof KahluaTable record)) return false;
        return record.rawget("shell") == shell && record.rawget("marks") == marks
            && generation.equals(record.rawget("generation")) && record.rawget("human") == Boolean.TRUE;
    }
}
