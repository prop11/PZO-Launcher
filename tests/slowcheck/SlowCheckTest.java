package com.pzoptimizer;

import java.util.LinkedHashMap;
import java.util.Map;

/** Run with one mode per JVM, since the launch state is read once per process. See run.py. */
public final class SlowCheckTest {

    private static int failures;

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "write" -> {
                Map<String, String> s = new LinkedHashMap<>();
                s.put("step", args[1]);
                s.put("ahri", "true");
                if (!SlowCheckState.write(s)) fail("could not write the state file");
            }
            case "launch" -> System.out.println("STEP=" + SlowCheckState.launchStep() + " ticking=" + SlowCheckState.ticking
                + " stock=" + SlowCheckState.stockLaunch() + " noahri=" + SlowCheckState.ahriOffLaunch());
            case "ahri" -> System.out.println("AHRI=" + LaunchOptimization.AHRI_RENDERER.enabled()
                + " GAME=" + LaunchOptimization.AHRI_GAME.enabled());
            case "report" -> report();
            case "workers" -> workers();
            default -> fail("unknown mode " + args[0]);
        }
        if (failures > 0) {
            System.out.println(failures + " FAILED");
            System.exit(1);
        }
    }

    private static void report() {
        Map<String, String> s = base();
        s.put("seg.pzo", "50.0,30.0,19.80,1000,0");
        s.put("seg.workers", "47.0,28.0,21.00,940,3");
        s.put("seg.pzo2", "51.0,31.0,19.60,1020,0");
        s.put("seg.noahri", "56.0,35.0,17.80,1120,0");
        s.put("seg.stock", "60.0,38.0,16.60,1200,0");
        String r = SlowCheckReport.build(s);
        System.out.println(r);
        expect(r, "PZO is 16% SLOWER than with its engine off");
        expect(r, "With Ahri Renderer off it ran 11% faster");
        expect(r, "With worker threads off it ran 7% slower, so that part helps here.");
        expect(r, "(3 paused or unfocused frames left out)");

        // Noisy PZO runs raise the bar: a 6% change is noise when the two PZO runs differ by 10%
        s = base();
        s.put("seg.pzo", "50.0,30.0,20.0,1000,0");
        s.put("seg.pzo2", "55.0,33.0,18.2,1100,0");
        s.put("seg.workers", "55.7,33.0,18.0,1110,0");
        s.put("seg.stock", "52.5,31.0,19.0,1050,0");
        r = SlowCheckReport.build(s);
        System.out.println(r);
        expect(r, "PZO ran about the same as with its engine off");
        expect(r, "The two PZO runs differed by 10%");
        if (r.contains("worker threads off it ran")) fail("noise was reported as an effect");

        // Capped at 60 and hitting it; Ahri was off so there's no noahri row
        s = base();
        s.put("cap", "60");
        s.put("seg.pzo", "59.8,55.0,16.7,1196,0");
        s.put("seg.pzo2", "59.9,55.0,16.7,1198,0");
        s.put("seg.stock", "59.9,54.0,16.7,1198,0");
        r = SlowCheckReport.build(s);
        expect(r, "FPS reached your 60 FPS cap");
        if (!r.matches("(?s).*PZO with Ahri off \\(own launch\\) +not run.*")) fail("no 'not run' row for Ahri off");

        // Too few frames everywhere
        s = base();
        s.put("seg.pzo", "5.0,3.0,200.0,12,0");
        r = SlowCheckReport.build(s);
        expect(r, "Not enough frames were measured");
    }

    private static Map<String, String> base() {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("started", "2026-12-20 23:00");
        s.put("version", "5.0");
        s.put("hw", "cpu=Test CPU;cores=6;threads=12");
        s.put("gl", "Test GPU | 4.6");
        s.put("cap", "uncapped");
        return s;
    }

    private static void workers() throws Exception {
        Thread caller = Thread.currentThread();
        boolean[] seen = new boolean[8];
        boolean[] offThread = {false};
        FrameWorkers.callerOnly = true;
        Throwable t = FrameWorkers.run(8, i -> {
            seen[i] = true;
            if (Thread.currentThread() != caller) offThread[0] = true;
            if (i == 3) throw new IllegalStateException("three");
        });
        FrameWorkers.callerOnly = false;
        for (int i = 0; i < 8; i++) if (!seen[i]) fail("caller-only run skipped index " + i);
        if (offThread[0]) fail("caller-only run used another thread");
        if (!(t instanceof IllegalStateException)) fail("caller-only run lost the failure: " + t);
        System.out.println("workers ok");
    }

    private static void expect(String text, String part) {
        if (!text.contains(part)) fail("report is missing: " + part);
    }

    private static void fail(String why) {
        failures++;
        System.out.println("FAIL: " + why);
    }
}
