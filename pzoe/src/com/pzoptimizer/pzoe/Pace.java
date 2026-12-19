package com.pzoptimizer.pzoe;

/**
 * Holds a "redo a slice of the map every frame" job to 60 slices a second when Ahri owns the game thread. These jobs
 * were sized for 60 FPS, so at 300 they went round the map five times as often for nothing. At 60 FPS or below every
 * frame still gets its slice, and without Ahri nothing changes.
 */
final class Pace {

    static final long STEP = 1_000_000_000L / 60;

    // An engine from before Ahri's game half doesn't have the class
    static final boolean AHRI = ahri();

    private final boolean on;
    private long credit, last;

    /** phase 0..1 sets which frame a job starts on, so at high FPS the jobs take turns instead of sharing a frame. */
    Pace(float phase) {
        this(phase, AHRI);
    }

    Pace(float phase, boolean on) {
        this.on = on;
        credit = (long) (STEP * phase);
    }

    private static boolean ahri() {
        try {
            return com.pzoptimizer.AhriGame.on();
        } catch (LinkageError e) {
            return false;
        }
    }

    /** Once a frame, with the frame's System.nanoTime(). */
    boolean due(long now) {
        if (!on) return true;
        if (last != 0L) credit += now - last;
        last = now;
        // A little slack, so a game capped at 60 doesn't skip a slice when a frame comes in slightly early
        if (credit < STEP - STEP / 16) return false;
        // Below 60 FPS the leftover would pile up and then run several frames in a row after a speed-up
        credit = Math.min(credit - STEP, STEP / 2);
        return true;
    }
}
