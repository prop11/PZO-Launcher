package com.pzoptimizer;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Stack;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;

/** LampLightCheck answers exactly as Stack.contains; both patched classes verify; patched Lua still runs. */
public final class LampCheck {
    public static void main(String[] args) {
        try {
            System.exit(run());
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    // A light whose class overrides equals must still go the stock way
    static final class EqualsLight {
        final int id;
        EqualsLight(int id) { this.id = id; }
        @Override public boolean equals(Object o) { return o instanceof EqualsLight e && e.id == id; }
        @Override public int hashCode() { return id; }
    }

    private static int run() throws Exception {
        int bad = 0;
        if (LampAgent.failure != null) {
            System.out.println("FAIL transformer: " + LampAgent.failure);
            bad++;
        }
        System.out.println((LampAgent.lampPatched ? "ok   " : "FAIL ") + "LightingJNI.checkLights patched and verified");
        System.out.println((LampAgent.breakpointPatched ? "ok   " : "FAIL ") + "KahluaThread.luaMainloop breakpoint skip patched and verified");
        if (!LampAgent.lampPatched) bad++;
        if (!LampAgent.breakpointPatched) bad++;

        Random rnd = new Random(42);
        long checks = 0, mismatches = 0;
        Stack<Object> lamps = new Stack<>();
        Stack<Object> other = new Stack<>();
        List<Object> pool = new ArrayList<>();
        for (int i = 0; i < 3000; i++) pool.add(i % 50 == 0 ? new EqualsLight(i % 7) : new Object());
        for (int tick = 0; tick < 4000; tick++) {
            // Between ticks the cell adds and drops lights, as the first loop of checkLights does
            int changes = rnd.nextInt(20);
            for (int c = 0; c < changes; c++) {
                if (!lamps.isEmpty() && rnd.nextBoolean()) lamps.remove(rnd.nextInt(lamps.size()));
                else lamps.add(pool.get(rnd.nextInt(pool.size())));
            }
            if (rnd.nextInt(10) == 0) {
                other.clear();
                for (int c = rnd.nextInt(30); c > 0; c--) other.add(pool.get(rnd.nextInt(pool.size())));
            }
            LampLightCheck.active = rnd.nextInt(20) != 0;
            LampLightCheck.begin();
            int asks = rnd.nextInt(400);
            for (int a = 0; a < asks; a++) {
                Stack<Object> list = rnd.nextInt(50) == 0 ? other : lamps;
                Object o = switch (rnd.nextInt(40)) {
                    case 0 -> null;
                    case 1 -> new EqualsLight(rnd.nextInt(7));
                    default -> pool.get(rnd.nextInt(pool.size()));
                };
                checks++;
                if (LampLightCheck.contains(list, o) != list.contains(o)) mismatches++;
            }
        }
        LampLightCheck.active = true;
        System.out.println((mismatches == 0 ? "ok   " : "FAIL ") + checks + " lamp checks, " + mismatches + " different from Stack.contains");
        if (mismatches != 0) bad++;

        // 600 lamp lights, every one asked once per tick, like the end of checkLights
        Stack<Object> big = new Stack<>();
        for (int i = 0; i < 600; i++) big.add(new Object());
        List<Object> asked = new ArrayList<>(big);
        long stock = time(() -> { int n = 0; for (Object o : asked) if (big.contains(o)) n++; return n; });
        long fast = time(() -> { LampLightCheck.begin(); int n = 0; for (Object o : asked) if (LampLightCheck.contains(big, o)) n++; return n; });
        System.out.printf("info 600 lights per tick: stock %.1f us, set %.1f us%n", stock / 1000.0, fast / 1000.0);

        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread thread = new KahluaThread(platform, env);
        String source = "local t = {} for i = 1, 1000 do t[i] = i * 2 end local s = 0 for i = 1, #t do s = s + t[i] end return s";
        Object chunk = LuaCompiler.loadis(new StringReader(source), "lamp", env);
        Object[] r = thread.pcall(chunk, new Object[0]);
        boolean luaOk = Boolean.TRUE.equals(r[0]) && r[1] instanceof Double d && d == 1001000.0;
        System.out.println((luaOk ? "ok   " : "FAIL ") + "Lua runs on the patched interpreter: " + java.util.Arrays.toString(r));
        if (!luaOk) bad++;

        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        return bad == 0 ? 0 : 1;
    }

    private interface Work { int run(); }

    private static long time(Work w) {
        int sink = 0;
        for (int i = 0; i < 2000; i++) sink += w.run();
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 20; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < 100; i++) sink += w.run();
            best = Math.min(best, (System.nanoTime() - t0) / 100);
        }
        if (sink == 42) System.out.print("");
        return best;
    }
}
