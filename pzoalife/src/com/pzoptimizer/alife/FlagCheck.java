package com.pzoptimizer.alife;

import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.LuaCallFrame;

/**
 * A-Life asks Experiments.enabled(name) thousands of times a frame and every answer takes up to five Lua calls.
 * For an ordinary row the answer is just the row's enabled field, so I read that here. Animation rows, test scopes
 * and anything replaced at runtime still go through A-Life's own function.
 */
final class FlagCheck implements JavaFunction {
    private final KahluaTable bridge, experiments, test;
    private final Object stock, allows, base, blocked;

    private FlagCheck(KahluaTable bridge, KahluaTable experiments, KahluaTable test) {
        this.bridge = bridge;
        this.experiments = experiments;
        this.test = test;
        stock = experiments.rawget("enabled");
        allows = test.rawget("allows");
        base = experiments.rawget("animTestBase");
        blocked = experiments.rawget("animBlocked");
    }

    /** Swaps Experiments.enabled, but only while it is still the function the pinned A-Life files put there. */
    static boolean install(KahluaTable bridge, KahluaTable pa) {
        if (!SourcePins.ok(SourcePins.EXPERIMENTS) || !SourcePins.ok(SourcePins.ANIM_TEST)) return false;
        KahluaTable experiments = ALifeGate.table(pa, "Experiments"), test = ALifeGate.table(pa, "AnimTest");
        if (experiments == null || test == null) return false;
        Object enabled = experiments.rawget("enabled");
        if (enabled == null || enabled != test.rawget("pzoAmodEnabled")) return false;
        FlagCheck check = new FlagCheck(bridge, experiments, test);
        if (check.allows == null || check.base == null || check.blocked == null) return false;
        experiments.rawset("enabled", check);
        return true;
    }

    @Override
    public int call(LuaCallFrame frame, int n) {
        Object name = n > 0 ? frame.get(0) : null;
        if (name instanceof String && plain(name)
                && experiments.rawget("features") instanceof KahluaTable features && features.getMetatable() == null) {
            return frame.push(features.rawget(name) instanceof KahluaTable row && row.rawget("enabled") == Boolean.TRUE);
        }
        return frame.push(frame.getThread().call(stock, name, null, null));
    }

    private boolean plain(Object name) {
        return test.rawget("scope") == null
            && absent(experiments, "customAnimRows", name)
            && absent(experiments, "deathAnimRows", name)
            && absent(ALifeGate.table(test, "data"), "global", name)
            && test.rawget("allows") == allows
            && experiments.rawget("animTestBase") == base
            && experiments.rawget("animBlocked") == blocked
            && bridge.rawget("disableFlags") == null;
    }

    private static boolean absent(KahluaTable owner, String list, Object name) {
        KahluaTable rows = ALifeGate.table(owner, list);
        return rows != null && rows.rawget(name) == null;
    }
}
