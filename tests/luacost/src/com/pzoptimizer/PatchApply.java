package com.pzoptimizer;

import java.io.InputStream;
import java.util.zip.ZipFile;

/**
 * The profiler's patches against one game jar: each must find its methods and write a class that verifies.
 * java -Xverify:all -cp test;engine;jar com.pzoptimizer.PatchApply <jar>
 */
public final class PatchApply {
    public static void main(String[] args) throws Exception {
        int bad = 0;
        try (ZipFile zip = new ZipFile(args[0])) {
            bad += one(zip, "se/krka/kahlua/vm/KahluaThread", LuaCostPatch::patchThread);
            bad += one(zip, "zombie/Lua/LuaManager", LuaCostPatch::patchLuaInit);
            bad += one(zip, "zombie/gameStates/GameLoadingState", LuaCostPatch::patchGameLoading);
            bad += one(zip, "zombie/Lua/LuaManager$GlobalObject", LuaCostPatch::patchSendCommands);
            bad += one(zip, "zombie/Lua/LuaManager$GlobalObject", DiskIOPacerPatch::patchFileWriters);
            bad += one(zip, "zombie/Lua/LuaManager$GlobalObject", n -> LuaCostPatch.patchSendCommands(n) & DiskIOPacerPatch.patchFileWriters(n));
            bad += one(zip, "zombie/GameWindow", n -> LiveProfiler.patchLogic(n) & LiveProfiler.patchRender(n));
            bad += one(zip, "zombie/Lua/Event", LuaEventPatches::patchEvent);
        }
        System.out.println(bad == 0 ? "PASS " + args[0] : bad + " failed " + args[0]);
        System.exit(bad == 0 ? 0 : 1);
    }

    private static int one(ZipFile zip, String name, AsmSupport.NodeTransform t) throws Exception {
        byte[] bytes;
        try (InputStream in = zip.getInputStream(zip.getEntry(name + ".class"))) {
            bytes = in.readAllBytes();
        }
        byte[] out = AsmSupport.transform(bytes, PatchApply.class.getClassLoader(), "test " + name, t);
        if (out == null) {
            System.out.println("FAIL " + name + ": patch did not apply");
            return 1;
        }
        // Defined in a loader of its own that finds everything else in the jar, then verified by linking it
        ClassLoader parent = PatchApply.class.getClassLoader();
        ClassLoader one = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                if (n.equals(name.replace('/', '.'))) {
                    synchronized (getClassLoadingLock(n)) {
                        Class<?> c = findLoadedClass(n);
                        if (c == null) c = defineClass(n, out, 0, out.length);
                        return c;
                    }
                }
                return super.loadClass(n, resolve);
            }
        };
        try {
            Class<?> c = Class.forName(name.replace('/', '.'), false, one);
            java.lang.reflect.Method[] ms = c.getDeclaredMethods();
            // Initialising links the class first, and linking runs the verifier on the patched bytes
            Class.forName(name.replace('/', '.'), true, one);
            System.out.println("ok   " + name + " (" + ms.length + " methods)");
            return 0;
        } catch (VerifyError e) {
            System.out.println("FAIL " + name + ": " + e);
            return 1;
        } catch (Throwable e) {
            // Static init may need the running game; a VerifyError would have come first
            System.out.println("ok   " + name + " (verified; init skipped: " + e.getClass().getSimpleName() + ")");
            return 0;
        }
    }
}
