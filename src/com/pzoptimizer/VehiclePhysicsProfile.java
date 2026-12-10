package com.pzoptimizer;

import zombie.iso.IsoWorld;
import zombie.vehicles.BaseVehicle;

public final class VehiclePhysicsProfile {
    private enum Activity {
        NO_VEHICLES("no vehicles"), PARKED("parked vehicles only"), ACTIVE("active vehicles"), UNKNOWN("unclassified");

        final String label;

        Activity(String label) {
            this.label = label;
        }
    }

    private static final Activity[] ACTIVITIES = Activity.values();
    private static final long[] calls = new long[ACTIVITIES.length], steps = new long[ACTIVITIES.length];
    private static final long[] nanos = new long[ACTIVITIES.length], worst = new long[ACTIVITIES.length];

    private VehiclePhysicsProfile() {}

    public static long begin() {
        return LiveProfiler.recording ? System.nanoTime() : 0;
    }

    public static void end(long start, int substeps) {
        if (start == 0 || substeps <= 0) return;
        long elapsed = System.nanoTime() - start;
        int category = classify().ordinal();
        calls[category]++;
        steps[category] += substeps;
        nanos[category] += elapsed;
        worst[category] = Math.max(worst[category], elapsed);
    }

    private static Activity classify() {
        try {
            if (IsoWorld.instance == null || IsoWorld.instance.currentCell == null) return Activity.UNKNOWN;
            var vehicles = IsoWorld.instance.currentCell.getVehicles();
            if (vehicles.isEmpty()) return Activity.NO_VEHICLES;
            for (BaseVehicle vehicle : vehicles) {
                if (vehicle.getDriver() != null || vehicle.isEngineRunning() || !vehicle.isAtRest()
                    || vehicle.getVehicleTowing() != null || vehicle.getVehicleTowedBy() != null) return Activity.ACTIVE;
            }
            return Activity.PARKED;
        } catch (RuntimeException | LinkageError e) {
            return Activity.UNKNOWN;
        }
    }

    static void reset() {
        java.util.Arrays.fill(calls, 0);
        java.util.Arrays.fill(steps, 0);
        java.util.Arrays.fill(nanos, 0);
        java.util.Arrays.fill(worst, 0);
    }

    static void reportRows(StringBuilder out) {
        for (Activity activity : ACTIVITIES) {
            int i = activity.ordinal();
            if (calls[i] == 0) continue;
            out.append("VP\t").append(activity.label).append('\t').append(calls[i]).append('\t').append(steps[i])
                .append('\t').append(LiveProfiler.fmt(nanos[i] / 1e6))
                .append('\t').append(LiveProfiler.fmt(nanos[i] / 1e6 / calls[i]))
                .append('\t').append(LiveProfiler.fmt(worst[i] / 1e6)).append('\n');
        }
    }
}
