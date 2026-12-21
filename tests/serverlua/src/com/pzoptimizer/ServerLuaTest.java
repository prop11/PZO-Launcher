package com.pzoptimizer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaEventManager;
import zombie.Lua.LuaManager;

// GitHub issue #107. Arguments: dedicated, hosted, unknown (a server started without PZO's entry points) or client.
public class ServerLuaTest {
    public static void main(String[] a) {
        try {
            String kind = a[0];
            boolean flagged = kind.equals("dedicated") || kind.equals("hosted");
            expect(GameThreadQueue.onServer() == flagged, "onServer");
            PZOEngineBridge.initialize();
            expect(bridgeThread() != flagged, "bridge thread running: " + bridgeThread());

            // What LuaManager.init has done by the time the hook at its end runs
            LuaManager.platform = new J2SEPlatform();
            LuaManager.env = LuaManager.platform.newEnvironment();
            LuaEventManager.register(LuaManager.platform, LuaManager.env);
            if (!kind.equals("client")) {
                Field server = Class.forName("zombie.network.GameServer").getField("server");
                server.setBoolean(null, true);
            }

            // The bridge thread's own attempt, as the queue's 60 s fallback runs it
            Method attempt = PZOEngineBridge.class.getDeclaredMethod("attemptAttach");
            attempt.setAccessible(true);
            expect(!(Boolean) attempt.invoke(null), "attach off the game thread refused");
            expect(LuaManager.env.rawget("PZOEngine") == null, "Lua untouched by it");
            Field seen = PZOEngineBridge.class.getDeclaredField("serverSeen");
            seen.setAccessible(true);
            expect(seen.getBoolean(null) == !kind.equals("client"), "server noticed");

            PZOEngineBridge.onLuaEnvCreated();
            expect(PZOEngineBridge.isBoundToCurrentEnv(), "init hook bound the globals");
            expect(LuaManager.env.rawget("PZOEngine") instanceof KahluaTable && Boolean.TRUE.equals(LuaManager.env.rawget("PZOEngineActive")), "PZOEngine there");
            System.out.println("OK " + kind);
            System.exit(0);
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    static boolean bridgeThread() {
        return Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals("PZO-Kahlua-Bridge-Hook"));
    }

    static void expect(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
