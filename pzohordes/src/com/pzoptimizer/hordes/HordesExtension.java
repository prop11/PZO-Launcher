package com.pzoptimizer.hordes;

import com.pzoptimizer.Extension;
import com.pzoptimizer.PZOLogger;
import java.util.Set;
import se.krka.kahlua.vm.KahluaTable;

public final class HordesExtension implements Extension {
    private boolean failed;
    private final HordeBehavior behavior = new HordeBehavior();

    @Override public int apiVersion() { return API; }
    @Override public String name() { return "PZO Hordes"; }
    @Override public void init() {}
    @Override public Set<String> earlyTargets() { return Set.of(); }
    @Override public byte[] transform(ClassLoader loader, String internalName, byte[] bytes) { return null; }
    @Override public void commit() {}
    // Nothing here reads or writes model draw data, so workers may prepare zombie models
    @Override public boolean permitsWorkerModelPreparation() { return true; }

    @Override
    public void reset() {
        failed = false;
        behavior.clear();
    }

    @Override
    public Object modApi(String op, Object a, Object b, Object c) {
        boolean pulse = "hordes.pulse".equals(op);
        if ("hordes.clearCombat".equals(op)) {
            behavior.clear();
            return Boolean.TRUE;
        }
        if (!pulse && !"hordes.death".equals(op)) return UNHANDLED;
        if (failed) return Boolean.FALSE;
        try {
            if (pulse) {
                HordesRuntime.pulse(HordeSchedule.interval(a), HordeSchedule.maxCount(b),
                        c instanceof KahluaTable options ? options : null, behavior);
            } else {
                HordesRuntime.recordDeath(a, behavior);
            }
            return Boolean.TRUE;
        } catch (RuntimeException | LinkageError e) {
            failed = true;
            PZOLogger.warn("[PZO Hordes] Scheduler disabled until Lua reload: " + e);
            return Boolean.FALSE;
        }
    }
}
