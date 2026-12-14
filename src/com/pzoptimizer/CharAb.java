package com.pzoptimizer;

final class CharAb {
    private static final int INTERVAL = 2048;
    private static int passes, candidates, adopted, fellBack;
    private static long waitNs;

    private CharAb() {}

    static void sample(int candidatesThisPass, int adoptedThisPass, int fellBackThisPass, long waitThisPass) {
        candidates += candidatesThisPass;
        adopted += adoptedThisPass;
        fellBack += fellBackThisPass;
        waitNs += waitThisPass;
        if (++passes < INTERVAL) return;
        PZOLogger.info("[CharDrawPrep] " + INTERVAL + " passes: candidates=" + candidates
            + " adopted=" + adopted + " fellBack=" + fellBack + " safetyWaitUs=" + waitNs / 1000);
        passes = candidates = adopted = fellBack = 0;
        waitNs = 0;
    }
}
