package com.pzoptimizer;

import java.io.StringReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.luaj.compiler.LuaCompiler;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;

/**
 * Offline check of the ModLuaPerformance patches: each applies to its real mod file and compiles, Authentic Z and
 * damnlib behave the same as stock under Lua stubs, and PZOSquareSprite answers right on real game objects.
 * Args: lua dir, then label=path pairs (authz, gaspump, propane, damn).
 */
public final class ModLuaPerfCheck {
    private static int failures;

    private static final String EVENTS_STUB = """
        print = function() end
        Events = setmetatable({}, { __index = function(t, k)
            local e = { list = {} }
            e.Add = function(f) table.insert(e.list, f) end
            e.Remove = function() end
            rawset(t, k, e)
            return e
        end })
        """;

    private static final String AUTHZ_STUB = EVENTS_STUB + """
        ArrayList = { new = function()
            local o = { items = {} }
            function o:contains(k) for _, v in ipairs(self.items) do if v == k then return true end end return false end
            function o:add(k) table.insert(self.items, k) end
            function o:size() return #self.items end
            return o
        end }
        LuaEventManager = { AddEvent = function() end }
        instanceItem = function() return nil end
        isClient = function() return false end
        """;

    private static final String DAMN_STUB = EVENTS_STUB + """
        DAMN = { log = function() end, logArray = function() end }
        isClient = function() return false end
        getScriptManager = function() return { getVehicle = function(self, n) return n ~= "Missing" end } end
        IsoDirections = { S = 1 }
        """;

    public static void main(String[] args) throws Exception {
        Path luaDir = Path.of(args[0]);
        for (int i = 1; i < args.length; i++) {
            String[] kv = args[i].split("=", 2);
            Path file = Path.of(kv[1]);
            String original = Files.readString(file, StandardCharsets.UTF_8);
            ModLuaPerformance.Patch patch = patchFor(kv[0]);
            String patched = patch.rewrite(original);
            check(patched != original, kv[0] + ": patch applies to " + file);
            if (patched == original) continue;
            check(compiles(patched, kv[0]), kv[0] + ": patched source compiles");
            String rel = file.toString().replace('\\', '/');
            String sub = rel.substring(rel.indexOf("media/lua/") + "media/lua/".length()).toLowerCase(java.util.Locale.ROOT);
            check(ModLuaPerformance.find("x/" + "media/lua/" + sub, null) == patch, kv[0] + ": found by path " + sub);
            switch (kv[0]) {
                case "authz" -> {
                    String scenario = Files.readString(luaDir.resolve("authz.lua"));
                    items("{ {x=100,y=200,z=0,itemFullType='Base.A'}, {x=100,y=201,z=0,itemFullType='Base.B'}, {x=101,y=200,z=1,itemFullType='Base.C'} }",
                        original, patched, scenario, "numeric coordinates");
                    items("{ {x=100,y=200,z=0,itemFullType='Base.A'}, {x='abc',y=1,z=0,itemFullType='Base.B'}, {x=102,y=203,z=1,itemFullType='Base.C'} }",
                        original, patched, scenario, "a coordinate that isn't a number");
                }
                case "damn" -> {
                    String scenario = Files.readString(luaDir.resolve("damn.lua"));
                    String a = run(DAMN_STUB, original, scenario), b = run(DAMN_STUB, patched, scenario);
                    System.out.println("    stock:   " + a);
                    check(a.equals(b), "damn: same squares, results and spawn checks as stock" + (a.equals(b) ? "" : "\n    patched: " + b));
                }
                default -> { }
            }
        }
        squareHelper();
        System.out.println(failures == 0 ? "ALL PASS" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static ModLuaPerformance.Patch patchFor(String label) {
        return switch (label) {
            case "authz" -> ModLuaPerformance.Patch.AUTHENTIC_Z_GROUND_SPAWNER;
            case "gaspump" -> ModLuaPerformance.Patch.GAS_PUMP_INDICATOR;
            case "propane" -> ModLuaPerformance.Patch.PROPANE_CABINET_SPAWN;
            case "damn" -> ModLuaPerformance.Patch.DAMN_SPAWNS;
            default -> throw new IllegalArgumentException(label);
        };
    }

    // Stock runs the handler twice per square (it's registered twice), the patch once; the squares must match
    private static void items(String items, String original, String patched, String scenario, String what) throws Exception {
        String stub = AUTHZ_STUB + "GroundItemSpawnerItems = " + items + "\n";
        String a = run(stub, original, scenario), b = run(stub, patched, scenario);
        System.out.println("    stock:   " + a);
        System.out.println("    patched: " + b);
        String expect = b.replace("handlers=1", "handlers=2").replace("x1", "x2");
        check(a.equals(expect), "authz (" + what + "): same squares reached, handler once instead of twice");
    }

    private static boolean compiles(String source, String name) {
        try {
            J2SEPlatform platform = J2SEPlatform.getInstance();
            LuaCompiler.loadis(new StringReader(source), name, platform.newEnvironment());
            return true;
        } catch (Throwable t) {
            System.out.println("    " + t);
            return false;
        }
    }

    private static String run(String stub, String mod, String scenario) throws Exception {
        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        KahluaThread thread = new KahluaThread(platform, env);
        for (String[] part : new String[][] {{"stub", stub}, {"mod", mod}, {"scenario", scenario}}) {
            LuaClosure c = LuaCompiler.loadis(new StringReader(part[1]), part[0], env);
            Object[] r = thread.pcall(c, new Object[0]);
            if (r.length > 0 && Boolean.FALSE.equals(r[0])) {
                throw new IllegalStateException(part[0] + " failed: " + (r.length > 1 ? r[1] : "?") + (r.length > 2 ? " " + r[2] : ""));
            }
        }
        return String.valueOf(env.rawget("RESULT"));
    }

    // Game objects built without their constructors, so nothing but the fields the helper reads is set
    private static void squareHelper() throws Exception {
        sun.misc.Unsafe unsafe;
        {
            Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            unsafe = (sun.misc.Unsafe) f.get(null);
        }
        J2SEPlatform platform = J2SEPlatform.getInstance();
        KahluaTable env = platform.newEnvironment();
        LuaSquareScan.install(env);
        JavaFunction fn = (JavaFunction) env.rawget(LuaSquareScan.GLOBAL);
        KahluaThread thread = new KahluaThread(platform, env);
        KahluaTable names = platform.newTable();
        names.rawset("location_shop_fossoil_01_12", 0.0);
        names.rawset("off", Boolean.FALSE);

        Object square = unsafe.allocateInstance(zombie.iso.IsoGridSquare.class);
        List<zombie.iso.IsoObject> objects = new ArrayList<>();
        setField(zombie.iso.IsoGridSquare.class, square, "objects", objects);
        check(call(thread, fn, square, names) == null, "helper: empty square is nil");
        objects.add(null);
        objects.add(object(unsafe, null));
        objects.add(object(unsafe, "floors_01_1"));
        objects.add(object(unsafe, "off"));
        check(call(thread, fn, square, names) == null, "helper: no listed sprite (null object, no sprite, other name, false value) is nil");
        objects.add(object(unsafe, "location_shop_fossoil_01_12"));
        check(Boolean.TRUE.equals(call(thread, fn, square, names)), "helper: a listed sprite (value 0) is true");
        check(Boolean.FALSE.equals(call(thread, fn, "not a square", names)), "helper: something else than a square is false");
        KahluaTable withMeta = platform.newTable();
        withMeta.setMetatable(platform.newTable());
        check(Boolean.FALSE.equals(call(thread, fn, square, withMeta)), "helper: a table with a metatable is false");
    }

    private static Object call(KahluaThread thread, JavaFunction fn, Object a, Object b) {
        Object[] r = thread.pcall(fn, new Object[] {a, b});
        if (r.length > 0 && Boolean.FALSE.equals(r[0])) throw new IllegalStateException("helper failed: " + (r.length > 1 ? r[1] : "?"));
        return r.length > 1 ? r[1] : null;
    }

    private static zombie.iso.IsoObject object(sun.misc.Unsafe unsafe, String spriteName) throws Exception {
        zombie.iso.IsoObject o = (zombie.iso.IsoObject) unsafe.allocateInstance(zombie.iso.IsoObject.class);
        if (spriteName != null) {
            Object sprite = unsafe.allocateInstance(zombie.iso.sprite.IsoSprite.class);
            setField(zombie.iso.sprite.IsoSprite.class, sprite, "name", spriteName);
            setField(zombie.iso.IsoObject.class, o, "sprite", sprite);
        }
        return o;
    }

    private static void setField(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }
}
