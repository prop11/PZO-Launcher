package com.pzoptimizer;

import java.util.List;

import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaCallFrame;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.sprite.IsoSprite;

/**
 * PZOSquareSprite(square, names) for ModLuaPerformance's patched mod scripts: nil when no object on the square has a
 * sprite whose name is a key of names, true when one does, false when it can't tell (the caller then runs its own
 * loop). One Java call per square instead of three per object from Lua.
 */
final class LuaSquareScan {
    static final String GLOBAL = "PZOSquareSprite";

    private static final JavaFunction FN = (LuaCallFrame frame, int nArgs) -> {
        Object sq = nArgs > 0 ? frame.get(0) : null;
        Object names = nArgs > 1 ? frame.get(1) : null;
        // A metatable could answer names the table doesn't hold
        if (!(sq instanceof IsoGridSquare square) || !(names instanceof KahluaTable table) || table.getMetatable() != null) {
            frame.push(Boolean.FALSE);
            return 1;
        }
        List<IsoObject> objects = square.getObjects();
        for (int i = 0, n = objects.size(); i < n; i++) {
            IsoObject o = objects.get(i);
            if (o == null) continue;
            IsoSprite sprite = o.getSprite();
            String name = sprite == null ? null : sprite.getName();
            if (name == null) continue;
            Object v = table.rawget(name);
            if (v != null && v != Boolean.FALSE) {
                frame.push(Boolean.TRUE);
                return 1;
            }
        }
        return 0;
    };

    private LuaSquareScan() {}

    static void install(KahluaTable env) {
        if (env != null && env.rawget(GLOBAL) == null) env.rawset(GLOBAL, FN);
    }
}
