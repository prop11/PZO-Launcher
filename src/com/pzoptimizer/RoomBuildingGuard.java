package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.tree.ClassNode;
import java.util.ArrayList;

/**
 * Fixes a vanilla crash in IsoChunk.randomizeBuildingsEtc. A room can have no building, seen on a save whose room IDs
 * no longer matched the map. The game checks for that in the stash code, then uses the building anyway and throws in
 * the middle of the chunk load. It answers that by copying the whole save, which looks like a freeze.
 */
public final class RoomBuildingGuard {

    private static boolean logged;

    private RoomBuildingGuard() {}

    /** Stands in for buildings.add(building). */
    public static boolean add(ArrayList<Object> buildings, Object building) {
        if (building != null) return buildings.add(building);
        if (!logged) {
            logged = true;
            PZOLogger.warn("[RoomBuildingGuard] a loaded room has no building, skipped it (the game would crash here)");
        }
        return false;
    }

    static boolean patchChunk(ClassNode node) {
        var method = AsmSupport.findMethod(node, "randomizeBuildingsEtc", "(Ljava/util/ArrayList;)V");
        return method != null && AsmSupport.redirectCalls(method, "java/util/ArrayList", "add", "(Ljava/lang/Object;)Z",
            "com/pzoptimizer/RoomBuildingGuard", "add", "(Ljava/util/ArrayList;Ljava/lang/Object;)Z") == 1;
    }
}
