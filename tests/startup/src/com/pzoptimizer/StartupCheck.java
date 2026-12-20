package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.tree.*;
import java.io.File;
import java.lang.reflect.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;

/** The load-time helpers: disk cache budget and background writes, jar walk, remembered paths, and where the hooks land. */
public final class StartupCheck {
    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("FAIL: " + what);
        System.out.println("PASS: " + what);
    }

    static ClassNode node(String name) throws Exception {
        ClassNode n = new ClassNode();
        try (var in = StartupCheck.class.getResourceAsStream("/" + name + ".class")) {
            new ClassReader(in.readAllBytes()).accept(n, ClassReader.EXPAND_FRAMES);
        }
        return n;
    }

    static int calls(ClassNode n, String method, String owner, String name) {
        int found = 0;
        for (MethodNode m : n.methods) if (m.name.equals(method)) for (AbstractInsnNode i : m.instructions)
            if (i instanceof MethodInsnNode c && c.owner.equals(owner) && c.name.equals(name)) found++;
        return found;
    }

    static void settle(LoadDiskCache cache, Path dir, int expected) throws Exception {
        for (int i = 0; i < 400; i++) {
            try (var files = Files.list(dir)) {
                if (files.filter(p -> p.toString().endsWith(".bin")).count() >= expected) break;
            }
            Thread.sleep(10);
        }
        Thread.sleep(150);
    }

    static Set<String> names(Path dir) throws Exception {
        Set<String> s = new TreeSet<>();
        try (var files = Files.list(dir)) {
            files.forEach(p -> s.add(p.getFileName().toString()));
        }
        return s;
    }

    public static void main(String[] args) throws Exception {
        Path home = Path.of(System.getProperty("user.home"));
        LoadDiskCache cache = new LoadDiskCache("CheckCache", 1000, ".bin");
        Path dir = cache.entry(new byte[] {1}).getParent();
        check(dir.startsWith(home), "the cache folder is inside the test's own home");
        Files.createDirectories(dir);
        FileTime old = FileTime.fromMillis(System.currentTimeMillis() - 3L * 24 * 3600 * 1000);
        Files.write(dir.resolve("pending-1.tmp"), new byte[5]);
        Files.setLastModifiedTime(dir.resolve("pending-1.tmp"), old);
        Files.write(dir.resolve("pending-2.tmp"), new byte[5]);
        Path stale = cache.entry(new byte[] {9});
        Files.write(stale, new byte[400]);
        Files.setLastModifiedTime(stale, old);
        for (int i = 1; i <= 2; i++) {
            byte[] body = new byte[296];
            Arrays.fill(body, (byte) i);
            cache.saveLater(cache.entry(new byte[] {(byte) i}), body.length, o -> o.write(body));
        }
        settle(cache, dir, 3);
        check(names(dir).equals(Set.of("01.bin", "02.bin", "09.bin", "pending-2.tmp")), "writes land, a dead partial file goes, a fresh one stays");
        cache.saveLater(cache.entry(new byte[] {3}), 296, o -> o.write(new byte[296]));
        settle(cache, dir, 3);
        check(names(dir).equals(Set.of("01.bin", "02.bin", "03.bin", "pending-2.tmp")), "an old entry makes room, recent ones stay");
        boolean[] ran = {false};
        cache.saveLater(cache.entry(new byte[] {4}), 296, o -> { ran[0] = true; o.write(new byte[296]); });
        settle(cache, dir, 3);
        check(!ran[0] && names(dir).size() == 4, "a full cache isn't written at all");
        try (var in = cache.open(cache.entry(new byte[] {2}))) {
            byte[] b = in.readNBytes(296);
            in.verify();
            check(b[0] == 2 && b[295] == 2, "an entry reads back");
        }
        Path gone = ZomboidDir.sub("PZO/cache/GoneCache").toPath();
        Files.createDirectories(gone.resolve("inner"));
        Files.write(gone.resolve("a.bin"), new byte[10]);
        LoadDiskCache.dropOldFolders("GoneCache");
        Thread.sleep(400);
        check(Files.isDirectory(gone.resolve("inner")) && !Files.exists(gone.resolve("a.bin")), "old cache files go, folders inside are left alone");

        // The same jars in the same order as the old walk, on the real Workshop folder
        Method oldWalk = JavaModLoader.class.getDeclaredMethod("scanDirectoryForJars", File.class, List.class, Set.class, int.class, int.class);
        oldWalk.setAccessible(true);
        File[] items = new File(args[0]).listFiles(File::isDirectory);
        for (int round = 0; round < 2; round++) {
            List<File> a = new ArrayList<>(), b = new ArrayList<>();
            Set<String> va = new HashSet<>(), vb = new HashSet<>();
            long t = System.nanoTime();
            for (File item : items) oldWalk.invoke(null, item, a, va, 1, 10);
            long t1 = System.nanoTime();
            for (File item : items) JavaModLoader.walkForJars(item, b, vb);
            long t2 = System.nanoTime();
            System.out.printf("TIME %d items, %d jars, %d folders: old walk %.0f ms, new walk %.0f ms%n", items.length, a.size(), va.size(), (t1 - t) / 1e6, (t2 - t1) / 1e6);
            check(a.equals(b) && va.equals(vb), "the new walk finds the same jars and folders");
        }

        Method stock = zombie.ZomboidFileSystem.class.getDeclaredMethod("normalizeToPath", String.class);
        stock.setAccessible(true);
        for (String p : new String[] {"media/lua/a.lua", "C:\\Games\\..\\PZ\\Media", ".", "../x/Y.lua", "K:/a//b/./C", items[0].getPath()})
            for (int i = 0; i < 2; i++) if (!stock.invoke(null, p).equals(RelativePathFast.normalized(p))) throw new AssertionError(p);
        check(true, "remembered paths equal stock's");

        ClassNode fs = node("zombie/ZomboidFileSystem");
        check(RelativePathFastPatch.patchModIds(fs) && calls(fs, "getModIdForFile", "com/pzoptimizer/RelativePathFast", "normalized") == 4
            && calls(fs, "getModIdForFile", "zombie/ZomboidFileSystem", "normalizeToPath") == 0, "getModIdForFile uses the remembered paths");
        ClassNode load = node("zombie/gameStates/GameLoadingState");
        check(ModelShadersAhead.patchLoadingDone(load) && calls(load, "enter", "com/pzoptimizer/ModelShadersAhead", "loadStarted") == 1
            && calls(load, "SendDone", "com/pzoptimizer/ModelShadersAhead", "worldLoaded") == 1, "shader work starts with the loading screen");
        check(!ModelShadersAhead.patchLoadingDone(load), "the loading hooks go in once");
        for (MethodNode m : load.methods) if (m.name.equals("enter")) {
            boolean started = false;
            for (AbstractInsnNode i : m.instructions) {
                if (i instanceof MethodInsnNode c && c.owner.equals("java/lang/Thread") && c.name.equals("start")) started = true;
                if (i instanceof MethodInsnNode c && c.name.equals("loadStarted")) check(started, "it starts after the loading thread");
            }
        }
        // The path that used to return before the shader hook
        Class<?> tf = Class.forName("com.pzoptimizer.PZOptimAgent$EngineTransformer");
        Constructor<?> make = tf.getDeclaredConstructor(Object.class);
        make.setAccessible(true);
        Object transformer = make.newInstance(new Object());
        Method specific = tf.getDeclaredMethod("transformSpecific", ClassLoader.class, String.class, byte[].class);
        specific.setAccessible(true);
        byte[] model;
        try (var in = StartupCheck.class.getResourceAsStream("/zombie/core/skinnedmodel/model/Model.class")) {
            model = in.readAllBytes();
        }
        byte[] out = (byte[]) specific.invoke(transformer, StartupCheck.class.getClassLoader(), "zombie/core/skinnedmodel/model/Model", model);
        ClassNode patched = new ClassNode();
        new ClassReader(out).accept(patched, 0);
        check(LaunchOptimization.ZOMBIE_FRAME_PALETTE.enabled() && ModelShadersAhead.modelHooked
            && calls(patched, "CreateShader", "com/pzoptimizer/ModelShadersAhead", "take") == 1, "Model.CreateShader is hooked with the bone palette on");
        Method contains = tf.getDeclaredMethod("containsAscii", byte[].class, String.class);
        contains.setAccessible(true);
        check((boolean) contains.invoke(null, model, "CreateShader") && !(boolean) contains.invoke(null, model, "NoSuchNameHere")
            && !(boolean) contains.invoke(null, new byte[0], "x"), "the class text search finds what's there");
        System.exit(0);
    }
}
