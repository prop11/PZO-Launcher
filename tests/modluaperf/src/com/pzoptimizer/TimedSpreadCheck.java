package com.pzoptimizer;

import java.io.StringReader;

import se.krka.kahlua.converter.KahluaConverterManager;
import se.krka.kahlua.integration.LuaCaller;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;

/** Offline check of LuaEventPatches' clock-event spreading: queue, per-frame budget, order, flushes and dropping. */
public final class TimedSpreadCheck {
    private static int failures;

    public static void main(String[] args) throws Exception {
        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread thread = new KahluaThread(platform, env);
        zombie.Lua.LuaManager.thread = thread;
        LuaCaller caller = new LuaCaller(new KahluaConverterManager());
        String src = """
            LOG = {}
            function handler(n)
                return function()
                    local t = os.clock and os.clock() or 0
                    local x = 0
                    for i = 1, 20000 do x = x + i end
                    LOG[#LOG + 1] = n
                end
            end
            """;
        thread.pcall(LuaCompiler.loadis(new StringReader(src), "C:/Steam/workshop/content/108600/1/mods/TestMod/media/lua/client/t.lua", env), new Object[0]);
        LuaClosure maker = (LuaClosure) env.rawget("handler");
        LuaClosure[] handlers = new LuaClosure[40];
        for (int i = 0; i < handlers.length; i++) handlers[i] = (LuaClosure) thread.pcall(maker, new Object[] {(double) i})[1];
        // Offline Kahlua keeps no origin file, which is what isModClosure reads, so its cache is told instead
        java.lang.reflect.Field cache = LuaEventPatches.class.getDeclaredField("modPrototypeCache");
        cache.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<se.krka.kahlua.vm.Prototype, Boolean> mods = (java.util.Map<se.krka.kahlua.vm.Prototype, Boolean>) cache.get(null);
        mods.put(handlers[0].prototype, Boolean.TRUE);
        check(LuaEventPatches.isModClosure(handlers[0]), "the handlers count as a mod's");

        LuaEventPatches.timedSpread = false;
        fire(caller, thread, "EveryOneMinute", handlers, 0, 1);
        check(log(env).equals("0"), "off: runs at once");
        clear(env);

        LuaEventPatches.timedSpread = true;
        fire(caller, thread, "EveryTenMinutes", handlers, 0, 40);
        check(log(env).isEmpty(), "on: nothing runs inside the clock event");
        LuaEventPatches.frameEnd();
        int afterOne = count(env);
        check(afterOne >= 1 && afterOne < 40, "one frame runs part of the queue within its budget (" + afterOne + " of 40)");
        LuaEventPatches.frameEnd();
        check(count(env) > afterOne, "the next frame runs more (" + count(env) + ")");
        fire(caller, thread, "EveryOneMinute", handlers, 0, 1);
        String expect = sequence(0, 40);
        check(log(env).equals(expect), "the next clock event runs the rest first, in order, and queues its own");
        LuaEventPatches.frameEnd();
        check(log(env).equals(expect + ",0"), "its own handler runs on the following frame");
        clear(env);

        fire(caller, thread, "EveryHours", handlers, 0, 3);
        LuaEventPatches.enter("OnSave");
        LuaEventPatches.exit();
        check(log(env).equals("0,1,2"), "a save runs everything still queued");
        clear(env);

        fire(caller, thread, "EveryDays", handlers, 0, 2);
        long dropped = LuaEventPatches.timedDropped;
        zombie.Lua.LuaManager.thread = new KahluaThread(platform, platform.newEnvironment());
        LuaEventPatches.frameEnd();
        check(log(env).isEmpty() && LuaEventPatches.timedDropped == dropped + 2, "handlers from a replaced Lua state are dropped");
        zombie.Lua.LuaManager.thread = thread;

        fire(caller, thread, "OnTick", handlers, 5, 1);
        check(log(env).equals("5"), "other events are not queued");
        finish();
    }

    private static void fire(LuaCaller caller, KahluaThread thread, String event, LuaClosure[] handlers, int from, int n) {
        LuaEventPatches.enter(event);
        try {
            for (int i = from; i < from + n; i++) LuaEventPatches.call(caller, thread, handlers[i], null);
        } finally {
            LuaEventPatches.exit();
        }
    }

    private static String sequence(int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) sb.append(sb.length() > 0 ? "," : "").append(i);
        return sb.toString();
    }

    private static int count(KahluaTable env) {
        return ((KahluaTable) env.rawget("LOG")).len();
    }

    private static String log(KahluaTable env) {
        KahluaTable t = (KahluaTable) env.rawget("LOG");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= t.len(); i++) {
            Object v = t.rawget(i);
            sb.append(sb.length() > 0 ? "," : "").append(v instanceof Double d ? String.valueOf(d.intValue()) : String.valueOf(v));
        }
        return sb.toString();
    }

    private static void clear(KahluaTable env) {
        env.rawset("LOG", J2SEPlatform.getInstance().newTable());
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    private static void finish() {
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
