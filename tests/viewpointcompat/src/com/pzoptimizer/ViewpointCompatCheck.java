package com.pzoptimizer;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runs PZO's transformer over every game class as if the 3D camera mod were loaded from the main menu list, then
 * prints what stands down. args: game jar, mod jar.
 */
public class ViewpointCompatCheck {
    public static void main(String[] args) throws Exception {
        File game = new File(args[0]), mod = new File(args[1]);
        set(IncompatibleModGuard.class, "granted", get(IncompatibleModGuard.class, "CLEARANCE"));
        set(ZombieBuddyCompat.class, "zombieBuddy", true);
        set(ZombieBuddyCompat.class, "scanned", true);
        Method scanJar = ZombieBuddyCompat.class.getDeclaredMethod("scanJar", String.class, File.class);
        scanJar.setAccessible(true);
        scanJar.invoke(null, "Viewpoint", mod);
        SharedPatchTakeover.noteModJar("Viewpoint", "viewpoint", mod);
        @SuppressWarnings("unchecked")
        Set<String> menu = (Set<String>) get(ZombieBuddyCompat.class, "menuMods");
        menu.add("Viewpoint");
        Method noteActive = ZombieBuddyCompat.class.getDeclaredMethod("noteActive", String.class);
        noteActive.setAccessible(true);
        noteActive.invoke(null, "Viewpoint");

        var t = new PZOptimAgent.EngineTransformer(IncompatibleModGuard.clearance());
        ClassLoader loader = ViewpointCompatCheck.class.getClassLoader();
        int seen = 0, changed = 0, failed = 0;
        List<String> patched = new ArrayList<>();
        try (ZipFile zip = new ZipFile(game)) {
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                String n = entry.getName();
                if (!n.endsWith(".class") || !(n.startsWith("zombie/") || n.startsWith("se/krka/") || n.startsWith("fmod/")
                        || n.startsWith("org/lwjglx/"))) continue;
                byte[] b;
                try (InputStream in = zip.getInputStream(entry)) {
                    b = in.readAllBytes();
                }
                String name = n.substring(0, n.length() - 6);
                seen++;
                try {
                    byte[] out = t.transform(loader, name, null, null, b);
                    if (out != null && out != b) {
                        changed++;
                        if (ZombieBuddyCompat.hasTargets(name)) {
                            patched.add(name + " " + AsmSupport.changedMethodNames(b, out));
                        }
                    }
                } catch (Throwable x) {
                    failed++;
                    System.out.println("transform threw on " + name + ": " + x);
                }
            }
        }
        int guarded = 0;
        try (ZipFile zip = new ZipFile(mod)) {
            for (String owner : new String[] {"viewpoint/FixHooks", "viewpoint/Hooks"}) {
                byte[] b;
                try (InputStream in = zip.getInputStream(zip.getEntry(owner + ".class"))) {
                    b = in.readAllBytes();
                }
                byte[] out = SharedPatchTakeover.transformBridges(loader, owner, b);
                if (out == null) {
                    System.out.println("bridges NOT guarded in " + owner);
                    continue;
                }
                var node = new com.pzoptimizer.shaded.asm.tree.ClassNode();
                new com.pzoptimizer.shaded.asm.ClassReader(out).accept(node, 0);
                for (var m : node.methods) {
                    for (var n : m.instructions) {
                        if (n instanceof com.pzoptimizer.shaded.asm.tree.MethodInsnNode mi
                                && mi.owner.equals("com/pzoptimizer/SharedPatchTakeover")) {
                            System.out.println("  guard: " + owner + "." + m.name);
                            guarded++;
                        }
                    }
                }
            }
        }
        System.out.println("bridge guards: " + guarded);
        System.out.println("classes " + seen + ", patched " + changed + ", threw " + failed);
        System.out.println();
        System.out.println("== PZO patches kept on classes the mod also patches (class [changed methods]):");
        for (String p : new TreeSet<>(patched)) System.out.println("  " + p);
        System.out.println();
        System.out.println("== Stand-downs:");
        for (String s : new TreeSet<>(ZombieBuddyCompat.standDownLines())) System.out.println("  " + s);
        System.exit(0);
    }

    private static Object get(Class<?> c, String f) throws Exception {
        Field x = c.getDeclaredField(f);
        x.setAccessible(true);
        return x.get(null);
    }

    private static void set(Class<?> c, String f, Object v) throws Exception {
        Field x = c.getDeclaredField(f);
        x.setAccessible(true);
        x.set(null, v);
    }
}
