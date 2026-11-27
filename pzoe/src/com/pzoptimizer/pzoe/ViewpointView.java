package com.pzoptimizer.pzoe;

import com.pzoptimizer.ClassSightings;
import com.pzoptimizer.ViewpointStanddownGovernor;

/**
 * Whether the 3D camera mod is drawing its own 3D view. Its frame lands in the game's offscreen buffer and the screen pass
 * still runs on it, so full-screen effects carry over, but anything placed with the isometric camera lands in the
 * wrong spot there.
 *
 * Without the 3D camera mod this is one null check: the loader is only set once one of its classes has loaded. The
 * governor's own check says true when it can't tell, so it is never asked before that.
 */
final class ViewpointView {
    // An older PZO without these members: treat as if the mod isn't there
    private static boolean unavailable;

    private ViewpointView() {}

    static boolean own() {
        if (unavailable) return false;
        try {
            return ClassSightings.viewpointLoader != null && ViewpointStanddownGovernor.isOwnViewActive();
        } catch (LinkageError e) {
            unavailable = true;
            return false;
        }
    }
}
