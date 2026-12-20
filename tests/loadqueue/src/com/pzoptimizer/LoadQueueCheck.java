package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import zombie.iso.worldgen.zombie.ClosestSelectionType;
import zombie.iso.worldgen.zombie.Coord;

/**
 * "patch <stock dir> <out dir>" patches the classes, "noise" prints a digest of getClosest answers,
 * "queue" checks how many file tasks one updateAsyncTransactions starts.
 */
public final class LoadQueueCheck {
    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "patch" -> patch(Path.of(args[1]), Path.of(args[2]));
            case "noise" -> noise();
            case "queue" -> queue(Integer.parseInt(args[1]));
            default -> throw new AssertionError(args[0]);
        }
    }

    static void patch(Path in, Path out) throws Exception {
        for (int k = 1; k <= 3; k++) write(in, out, "zombie/iso/worldgen/zombie/ClosestSelectionType$" + k + ".class", VoronoiFast::patch);
        write(in, out, "zombie/fileSystem/FileSystemImpl.class", TextureHandoff::patchFileSystem);
        ClassNode loader = write(in, out, "zombie/gameStates/GameLoadingState$1.class", ModelShadersAhead::patchAssetsWait);
        MethodNode run = loader.methods.stream().filter(m -> m.name.equals("runInner")).findFirst().orElseThrow();
        int calls = 0;
        for (AbstractInsnNode i = run.instructions.getFirst(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode mi && mi.name.equals("assetsWait")) {
                calls++;
                if (!(i.getPrevious() instanceof FieldInsnNode f && f.getOpcode() == Opcodes.PUTFIELD && f.name.equals("waitForAssetLoadingToFinish2")))
                    throw new AssertionError("assetsWait isn't right after the flag is set");
                AbstractInsnNode n = i.getNext();
                while (n != null && !(n instanceof MethodInsnNode mw && mw.name.equals("wait"))) n = n.getNext();
                if (n == null) throw new AssertionError("no assetLock2.wait after assetsWait");
            }
        }
        if (calls != 1) throw new AssertionError("assetsWait calls: " + calls);
        ClassNode again = read(out.resolve("zombie/gameStates/GameLoadingState$1.class"));
        if (ModelShadersAhead.patchAssetsWait(again)) throw new AssertionError("patched twice");
        System.out.println("patched: 3 noise classes, FileSystemImpl, GameLoadingState$1 (hook right before the asset wait)");
    }

    static ClassNode read(Path p) throws Exception {
        ClassNode node = new ClassNode();
        new ClassReader(Files.readAllBytes(p)).accept(node, ClassReader.SKIP_FRAMES);
        return node;
    }

    static ClassNode write(Path in, Path out, String name, Predicate<ClassNode> t) throws Exception {
        ClassNode node = read(in.resolve(name));
        if (!t.test(node)) throw new AssertionError(name + " not patched");
        ClassWriter w = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
            @Override
            protected String getCommonSuperClass(String a, String b) {
                return "java/lang/Object";
            }
        };
        node.accept(w);
        Path p = out.resolve(name);
        Files.createDirectories(p.getParent());
        Files.write(p, w.toByteArray());
        return node;
    }

    // Exact answers over made-up point sets, with ties, repeats, points on the sample and the game's own layout
    static void noise() throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        Random r = new Random(11);
        List<Coord> pts = new ArrayList<>();
        long t0 = System.nanoTime();
        int n = 0;
        for (int round = 0; round < 60_000; round++) {
            pts.clear();
            int count = 2 + r.nextInt(round % 7 == 0 ? 4 : 60);
            double x = r.nextDouble() * 40, y = r.nextDouble() * 40;
            for (int i = 0; i < count; i++) {
                switch (r.nextInt(6)) {
                    case 0 -> pts.add(new Coord(x, y));
                    case 1 -> pts.add(pts.isEmpty() ? new Coord(x + 1, y) : pts.get(r.nextInt(pts.size())));
                    case 2 -> pts.add(new Coord(2 * x - (pts.isEmpty() ? x + 1 : pts.get(0).x()), pts.isEmpty() ? y : pts.get(0).y()));
                    default -> pts.add(new Coord(Math.floor(x) + r.nextInt(3) - 1 + r.nextDouble(), Math.floor(y) + r.nextInt(3) - 1 + r.nextDouble()));
                }
            }
            Collections.shuffle(pts, r);
            for (ClosestSelectionType k : ClosestSelectionType.values()) {
                double v = k.getClosest(x, y, pts);
                long bits = Double.doubleToRawLongBits(v);
                for (int s = 0; s < 64; s += 8) md.update((byte) (bits >>> s));
                n++;
            }
        }
        for (ClosestSelectionType k : ClosestSelectionType.values()) {
            for (List<Coord> small : List.of(List.<Coord>of(), List.of(new Coord(1, 1)))) {
                String got;
                try {
                    got = String.valueOf(k.getClosest(0, 0, small));
                } catch (RuntimeException e) {
                    // 42.23's FIRST uses getFirst, 42.22's get(0): the exception type differs, never reached in game
                    got = "throws";
                }
                md.update(got.getBytes());
                System.out.println("small " + k + " " + small.size() + " -> " + got);
            }
        }
        System.out.printf("%d answers in %d ms%n", n, (System.nanoTime() - t0) / 1_000_000);
        System.out.println("DIGEST " + HexFormat.of().formatHex(md.digest()));
    }

    static void queue(int expected) throws Exception {
        zombie.fileSystem.FileSystemImpl fs = new zombie.fileSystem.FileSystemImpl();
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger finished = new AtomicInteger(), handled = new AtomicInteger();
        int total = 100;
        for (int i = 0; i < total; i++) {
            fs.runAsync(new zombie.fileSystem.FileTask(fs) {
                @Override
                public Object call() throws Exception {
                    go.await();
                    finished.incrementAndGet();
                    return this;
                }

                @Override
                public void handleResult(Object result) {
                    handled.incrementAndGet();
                }

                @Override
                public void done() {}
            });
        }
        fs.updateAsyncTransactions();
        Field f = zombie.fileSystem.FileSystemImpl.class.getDeclaredField("inProgress");
        f.setAccessible(true);
        int inFlight = ((List<?>) f.get(fs)).size();
        System.out.println("in flight after one update: " + inFlight + " (tasksInFlight says " + TextureHandoff.tasksInFlight() + ")");
        if (inFlight != expected) throw new AssertionError("expected " + expected);
        go.countDown();
        long end = System.nanoTime() + 10_000_000_000L;
        while (fs.hasWork() && System.nanoTime() < end) {
            fs.updateAsyncTransactions();
            Thread.sleep(1);
        }
        if (finished.get() != total || handled.get() != total) throw new AssertionError("finished " + finished + " handled " + handled);
        System.out.println("all " + total + " tasks finished and handled once");
        System.exit(0);
    }
}
