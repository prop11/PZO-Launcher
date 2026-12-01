package com.pzoptimizer;

import java.io.StringReader;
import se.krka.kahlua.converter.KahluaConverterManager;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;

/** KahluaThread loaded before PZO: the method lookup cache and the Lua compiler must still engage, with stock results. */
public final class EarlyCheck {
    public static void main(String[] args) {
        try {
            System.exit(run());
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static int run() throws Exception {
        int bad = 0;
        if (EarlyAgent.failure != null) {
            System.out.println("FAIL transformer: " + EarlyAgent.failure);
            bad++;
        }
        System.out.println((EarlyAgent.threadEarly && EarlyAgent.threadPatched ? "ok   " : "FAIL ")
            + "KahluaThread loaded first, retransformed with both hooks");
        if (!EarlyAgent.threadPatched) bad++;
        boolean wantInline = !Boolean.getBoolean("pzo.luajit.callHook");
        System.out.println((LuaJitPatch.inlineHook == wantInline ? "ok   " : "FAIL ") + "luaMainloop hook: "
            + (LuaJitPatch.inlineHook ? "inline check" : "call per instruction"));
        if (LuaJitPatch.inlineHook != wantInline) bad++;

        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread thread = new KahluaThread(platform, env);
        thread.debugOwnerThread = Thread.currentThread();
        KahluaConverterManager manager = new KahluaConverterManager();
        zombie.Lua.KahluaNumberConverter.install(manager);
        zombie.Lua.LuaManager.Exposer exposer = new zombie.Lua.LuaManager.Exposer(manager, platform, env);
        exposer.setExposed(java.util.ArrayList.class);
        exposer.setExposed(Object.class);
        exposer.exposeLikeJavaRecursively(java.util.ArrayList.class, env);
        java.util.ArrayList<Object> list = new java.util.ArrayList<>(java.util.List.of(1, 2, 3));
        env.rawset("list", list);

        LuaJit.active = true;
        LuaJitHot.target = thread;
        String source = "local function hot(o) local s = 0 for i = 1, 200 do s = s + o:size() end return s end\n"
            + "local total = 0 for k = 1, 400 do total = total + hot(list) end return total";
        Object chunk = LuaCompiler.loadis(new StringReader(source), "early", env);
        double expected = 400.0 * 200 * 3;
        // Rounds until the hot-function sampler (short windows from run.py) has had the loop compiled, then a few more
        int extra = -1;
        for (int round = 0; round < 4000 && extra != 0; round++) {
            if (extra > 0) extra--;
            else if (LuaJit.compiled.sum() > 0) extra = 20;
            Object[] r = thread.pcall(chunk, new Object[0]);
            if (!Boolean.TRUE.equals(r[0]) || !(r[1] instanceof Double d) || d != expected) {
                System.out.println("FAIL round " + round + ": " + java.util.Arrays.toString(r));
                return 1;
            }
        }
        System.out.println("ok   results equal stock (" + expected + ")");

        String cache = LuaLookupCache.report();
        boolean hits = cache.startsWith("hits ") && !cache.startsWith("hits 0,");
        System.out.println((hits ? "ok   " : "FAIL ") + "method lookup cache: " + cache);
        if (!hits) bad++;
        long compiled = LuaJit.compiled.sum();
        System.out.println((compiled > 0 ? "ok   " : "FAIL ") + "Lua compiler: compiled " + compiled
            + ", failed " + LuaJit.failed.sum() + ", entries " + LuaJit.entries.sum());
        if (compiled == 0) bad++;

        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        return bad == 0 ? 0 : 1;
    }
}
