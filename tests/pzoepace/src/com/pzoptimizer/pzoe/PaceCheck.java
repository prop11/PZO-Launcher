package com.pzoptimizer.pzoe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import sun.misc.Unsafe;
import zombie.characters.IsoZombie;
import zombie.iso.IsoCell;
import zombie.iso.IsoMovingObject;

/** PZOE's paced map refreshes, and the fog's short list of nearby movers against a walk of every object. */
public final class PaceCheck {

    private static Unsafe unsafe;

    public static void main(String[] args) throws Exception {
        boolean ahri = Boolean.getBoolean("pzo.ahriGame");
        check(Pace.AHRI == ahri, "PZOE sees Ahri " + Pace.AHRI + ", launched with " + ahri);
        if (ahri) {
            rates();
            turns();
        }
        movers(ahri);
        System.out.println("PASS pzoepace, Ahri " + (ahri ? "on" : "off"));
    }

    private static void rates() {
        for (int fps : new int[] {20, 30, 45, 60, 61, 75, 144, 240, 311, 600}) {
            for (boolean jitter : new boolean[] {false, true}) {
                Random r = new Random(fps);
                Pace p = new Pace(0f), off = new Pace(0f, false);
                long now = 1L;
                int due = 0, frames = fps * 60, offDue = 0, longest = 0, gap = 0;
                for (int i = 0; i < frames; i++) {
                    now += (long) (1e9 / fps * (jitter ? 0.7 + 0.6 * r.nextDouble() : 1.0));
                    if (off.due(now)) offDue++;
                    if (p.due(now)) {
                        due++;
                        gap = 0;
                    } else longest = Math.max(longest, ++gap);
                }
                double rate = due * 1e9 / now;
                System.out.printf("fps %d%s: %.1f a second, longest wait %d frames%n", fps, jitter ? " uneven" : "", rate, longest);
                check(offDue == frames, "Ahri off must run every frame");
                if (fps < 60 && !jitter) check(due >= frames - 1, "every frame below 60");
                check(rate >= Math.min(fps, 60) * 0.9 && rate <= 62, "rate " + rate + " at " + fps);
            }
        }
        // A long stall must not be followed by a burst
        Pace p = new Pace(0f);
        long now = 1L;
        p.due(now);
        p.due(now += 5_000_000_000L);
        int burst = 0;
        for (int i = 0; i < 16; i++) if (p.due(now += 1_000_000L)) burst++;
        check(burst <= 2, "burst of " + burst + " after a stall");
    }

    // The four jobs as PixelLight and FogField start them
    private static void turns() {
        Pace[] jobs = {new Pace(0f), new Pace(0.25f), new Pace(0.5f), new Pace(0.75f)};
        long now = 1L;
        int shared = 0, frames = 18000;
        for (int i = 0; i < frames; i++) {
            now += 1_000_000_000L / 300;
            int n = 0;
            for (Pace j : jobs) if (j.due(now)) n++;
            if (n > 1) shared++;
        }
        System.out.println("300 FPS: " + shared + " of " + frames + " frames ran more than one job");
        check(shared < frames / 100, "jobs share frames: " + shared);
    }

    private static void movers(boolean ahri) throws Exception {
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        unsafe = (Unsafe) f.get(null);
        IsoCell cell = (IsoCell) unsafe.allocateInstance(IsoCell.class);
        Set<IsoMovingObject> list = new HashSet<>();
        set(IsoCell.class, cell, "objectList", list);
        for (Field v : IsoCell.class.getDeclaredFields()) {
            if (v.getName().equals("vehicles")) set(IsoCell.class, cell, "vehicles", new HashSet<>());
        }
        Method gather = FogField.class.getDeclaredMethod("gatherMovers", IsoCell.class, int.class, int.class, float.class, float[].class);
        gather.setAccessible(true);
        Random r = new Random(7);
        List<IsoMovingObject> all = new ArrayList<>();
        // Sparse, so the 32-mover cap never decides who is in
        for (int i = 0; i < 1200; i++) all.add(zombie(r, i));
        list.addAll(all);
        float px = 500f, py = 500f, dt = 1f / 30f;
        int compared = 0, most = 0, removed = 0;
        for (int step = 0; step < 3000; step++) {
            px += 0.25f;
            py += 0.1f;
            for (IsoMovingObject o : all) {
                // Up to 9 squares a second each way, faster than a sprinter
                x(o, o.getX() + (r.nextFloat() - 0.5f) * 0.6f);
                y(o, o.getY() + (r.nextFloat() - 0.5f) * 0.6f);
            }
            if (step % 5 == 0) {
                IsoMovingObject gone = all.get(r.nextInt(all.size()));
                list.remove(gone);
                all.remove(gone);
                removed++;
                IsoMovingObject fresh = zombie(r, 1000 + step);
                // New ones start well outside the window, as they do in game
                x(fresh, px + 150f);
                all.add(fresh);
                list.add(fresh);
            }
            int ox = (int) Math.floor(px) - FogField.TILES / 2, oy = (int) Math.floor(py) - FogField.TILES / 2;
            float[] ent = new float[FogField.MAX_ENT * 8];
            int n = (int) gather.invoke(null, cell, ox, oy, dt, ent);
            Set<String> got = new TreeSet<>(), want = new TreeSet<>();
            for (int i = 0; i < n; i++) got.add(ent[i * 8 + 2] + "," + ent[i * 8 + 3]);
            float cx = ox + FogField.TILES * 0.5f, cy = oy + FogField.TILES * 0.5f, half = FogField.TILES * 0.5f + 2f;
            for (IsoMovingObject o : list) {
                if (Math.abs(o.getX() - cx) <= half && Math.abs(o.getY() - cy) <= half) want.add(o.getX() + "," + o.getY());
            }
            check(want.size() < FogField.MAX_ENT, "test crowd hit the cap");
            check(got.equals(want), "step " + step + ": got " + got.size() + " want " + want.size());
            most = Math.max(most, n);
            compared += n;
        }
        check(compared > 10000 && removed > 500, "test saw too little: " + compared);
        System.out.println("movers: 3000 steps match a full walk, " + compared + " movers, at most " + most + " at once");
    }

    private static IsoMovingObject zombie(Random r, int id) throws Exception {
        IsoZombie z = (IsoZombie) unsafe.allocateInstance(IsoZombie.class);
        set(IsoMovingObject.class, z, "id", id);
        x(z, 200f + r.nextFloat() * 1300f);
        y(z, 350f + r.nextFloat() * 600f);
        return z;
    }

    private static void x(IsoMovingObject o, float v) throws ReflectiveOperationException {
        set(IsoMovingObject.class, o, "x", v);
    }

    private static void y(IsoMovingObject o, float v) throws ReflectiveOperationException {
        set(IsoMovingObject.class, o, "y", v);
    }

    private static void set(Class<?> type, Object o, String name, Object value) throws ReflectiveOperationException {
        Field f = type.getDeclaredField(name);
        long at = unsafe.objectFieldOffset(f);
        if (value instanceof Float v) unsafe.putFloat(o, at, v);
        else if (value instanceof Integer v) unsafe.putInt(o, at, v);
        else unsafe.putObject(o, at, value);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
