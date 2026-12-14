package com.pzoptimizer;

public class StallTest {
    static void busy(long ms) {
        long end = System.nanoTime() + ms * 1_000_000L;
        double x = 0;
        while (System.nanoTime() < end) x += Math.sqrt(x + 1);
        if (x == -1) System.out.println(x);
    }

    public static void main(String[] a) throws Exception {
        try { Class.forName("zombie.core.opengl.RenderThread"); } catch (Throwable t) {}
        StallWatch.setOn(true);
        // Normal 16 ms frames: nothing grabbed
        for (int i = 0; i < 5; i++) {
            long s = System.nanoTime();
            StallWatch.frameStarted(s);
            Thread.sleep(16);
            if (StallWatch.take(s) != null) throw new AssertionError("grabbed a normal frame");
        }
        long s = System.nanoTime();
        StallWatch.frameStarted(s);
        busy(300);
        StallWatch.Verdict[] v = StallWatch.take(StallWatch.currentStart());
        if (v == null) throw new AssertionError("no samples in a 300 ms frame");
        System.out.println(StallWatch.line(v[0]) + " samples=" + v[0].samples);
        for (String f : v[0].stack) System.out.println("  at " + f);
        if (!v[0].where.contains("StallTest.busy")) throw new AssertionError("wrong spot " + v[0].where);
        s = System.nanoTime();
        StallWatch.frameStarted(s);
        Thread.sleep(300);
        v = StallWatch.take(s);
        System.out.println(StallWatch.line(v[0]));
        if (!"waiting".equals(v[0].state)) throw new AssertionError("sleep not seen as waiting");
        StallWatch.setOn(false);
        System.out.println("PASS");
    }
}
