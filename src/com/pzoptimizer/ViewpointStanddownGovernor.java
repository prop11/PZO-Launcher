package com.pzoptimizer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Stands PZO's rendering changes down when a mod replaces the 3D projection, camera matrices or weather shaders
 * (3D camera and weather mods). While it's active:
 * - RenderFrustumCuller skips 2D screen-space culling, which would hide 3D-projected objects
 * - RainAndWeatherOptimizer leaves weather masking and puddle settings alone
 */
public final class ViewpointStanddownGovernor {

    public enum Mode {
        AUTO,
        ENABLED,
        DISABLED
    }

    private static volatile Mode currentMode = Mode.AUTO;
    private static volatile boolean modDetected = false;
    private static volatile boolean initialized = false;
    private static volatile long lastCheckTime = 0;
    private static volatile boolean classPathProbed = false;

    static {
        initialize();
    }

    private ViewpointStanddownGovernor() {}

    public static synchronized void initialize() {
        if (initialized) return;
        initialized = true;

        // Saved mode from PZOConfig
        try {
            String savedMode = PZOConfig.getViewpointStanddownMode();
            if (savedMode != null && !savedMode.isEmpty()) {
                currentMode = parseMode(savedMode);
            }
        } catch (Throwable ignored) {}

        // Launch flags and system properties
        checkLaunchParams();

        checkDetection();
    }

    public static void checkLaunchParams() {
        try {
            String prop = System.getProperty("pzo.viewpoint.standdown");
            if (prop == null) prop = System.getProperty("pzo_viewpoint_standdown");
            if (prop != null) {
                currentMode = parseMode(prop);
            }
        } catch (Throwable ignored) {}
    }

    public static Mode parseMode(String str) {
        if (str == null) return Mode.AUTO;
        String s = str.trim().toUpperCase();
        if ("ENABLED".equals(s) || "FORCE_ON".equals(s) || "ON".equals(s) || "TRUE".equals(s) || "1".equals(s)) {
            return Mode.ENABLED;
        }
        if ("DISABLED".equals(s) || "FORCE_OFF".equals(s) || "OFF".equals(s) || "FALSE".equals(s) || "0".equals(s)) {
            return Mode.DISABLED;
        }
        return Mode.AUTO;
    }

    /** Whether a 3D camera / weather mod is around. */
    public static boolean checkDetection() {
        long now = System.currentTimeMillis();
        // Negative results are throttled too, otherwise without such a mod every per-frame caller re-ran the whole class
        // and mod-list scan
        if (lastCheckTime != 0 && now - lastCheckTime < 3000L) {
            return modDetected;
        }
        lastCheckTime = now;

        // Known 3D camera / weather mod classes. With the agent, the transformer reports them as they load
        // from any loader. Without it, probe the class path once only: each miss throws ClassNotFoundException, and
        // this runs every 3 s on the game thread while driving.
        boolean detected = ClassSightings.viewpointLoaded;
        if (!detected && !classPathProbed) {
            classPathProbed = true;
            String[] modClasses = new String[] {
                "viewpoint.Viewpoint",
                "viewpoint.Camera3D",
                "viewpoint.TrueWeathers",
                "viewpoint.ModEntry",
                "com.viewpoint.ViewpointMain",
                "com.trueweathers.TrueWeathers",
                "viewpoint.TrueWeather"
            };
            for (String cName : modClasses) {
                try {
                    Class.forName(cName, false, ViewpointStanddownGovernor.class.getClassLoader());
                    detected = true;
                    break;
                } catch (Throwable ignored) {}
            }
        }

        // The game's ActiveMods list
        if (!detected) {
            try {
                Class<?> activeModsClass = Class.forName("zombie.modding.ActiveMods");
                Method getByIdMethod = activeModsClass.getMethod("getById", String.class);
                Object defaultMods = getByIdMethod.invoke(null, "default");
                if (defaultMods != null) {
                    Method getModsMethod = defaultMods.getClass().getMethod("getMods");
                    @SuppressWarnings("unchecked")
                    List<String> list = (List<String>) getModsMethod.invoke(defaultMods);
                    if (list != null) {
                        for (String modId : list) {
                            if (isViewpointModId(modId)) {
                                detected = true;
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        // ZomboidFileSystem's active mods
        if (!detected) {
            try {
                Class<?> zfsClass = Class.forName("zombie.ZomboidFileSystem");
                Field instField = zfsClass.getField("instance");
                Object zfs = instField.get(null);
                if (zfs != null) {
                    Method getModIDsMethod = zfsClass.getMethod("getModIDs");
                    @SuppressWarnings("unchecked")
                    List<String> ids = (List<String>) getModIDsMethod.invoke(zfs);
                    if (ids != null) {
                        for (String id : ids) {
                            if (isViewpointModId(id)) {
                                detected = true;
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (detected != modDetected) {
            modDetected = detected;
            if (detected) {
                PZOLogger.info("[ViewpointStanddownGovernor] Project Viewpoint / 3D camera mod detected! Standdown safeguard active: " + isStanddownActive());
            }
        }

        return modDetected;
    }

    public static boolean isViewpointModId(String modId) {
        if (modId == null) return false;
        String m = modId.toLowerCase();
        return m.contains("viewpoint") || 
               m.contains("trueweathers") || 
               m.contains("true_weathers") || 
               m.contains("projectviewpoint") || 
               m.contains("pz3d") ||
               m.contains("isoviewpoint") ||
               m.contains("3dcamera");
    }

    public static boolean isStanddownActive() {
        if (!initialized) initialize();
        if (currentMode == Mode.ENABLED) return true;
        if (currentMode == Mode.DISABLED) return false;
        // AUTO mode:
        return modDetected || checkDetection();
    }

    private static volatile Field viewEnabled;
    private static volatile boolean viewLookupFailed;

    /**
     * Whether the mod is drawing its own 3D view (first or third person) rather than the game's isometric one. When
     * I can't tell (class not seen yet, or a version without the view flag) this says
     * true, so callers keep the full stand-down.
     */
    /**
     * True only while a detected 3D camera mod draws its own view. isOwnViewActive alone also says true without the
     * mod (it's meant to narrow isStanddownActive), which kept features gated on it off for everyone else.
     */
    public static boolean ownViewNow() {
        return isStanddownActive() && isOwnViewActive();
    }

    public static boolean isOwnViewActive() {
        if (viewLookupFailed) return true;
        Field f = viewEnabled;
        if (f == null) {
            ClassLoader loader = ClassSightings.viewpointLoader;
            if (loader == null) return true;
            try {
                f = Class.forName("viewpoint.core.View", false, loader).getField("enabled");
                if (f.getType() != boolean.class || !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    throw new NoSuchFieldException("enabled is not a static boolean");
                }
                viewEnabled = f;
            } catch (Throwable t) {
                viewLookupFailed = true;
                PZOLogger.info("[ViewpointStanddownGovernor] Viewpoint's view flag not found (" + t + "), treating its view as always on");
                return true;
            }
        }
        try {
            return f.getBoolean(null);
        } catch (Throwable t) {
            viewLookupFailed = true;
            return true;
        }
    }

    private static volatile java.lang.invoke.MethodHandle fixedTickRunning;
    private static volatile boolean fixedTickLookupFailed;

    /**
     * Whether the mod's fixed simulation tick runs right now (single player, its own view). While it does, it hands
     * out its tick rate as the game's FPS lock. When I can't tell this says true, so callers keep the full stand-down.
     */
    public static boolean isFixedTickRunning() {
        if (fixedTickLookupFailed) return true;
        java.lang.invoke.MethodHandle h = fixedTickRunning;
        if (h == null) {
            ClassLoader loader = ClassSightings.viewpointLoader;
            if (loader == null) return true;
            try {
                Class<?> c = Class.forName("viewpoint.game.FixedTick", false, loader);
                h = java.lang.invoke.MethodHandles.publicLookup().findStatic(c, "running",
                    java.lang.invoke.MethodType.methodType(boolean.class));
                fixedTickRunning = h;
            } catch (Throwable t) {
                fixedTickLookupFailed = true;
                PZOLogger.info("[ViewpointStanddownGovernor] fixed tick flag not found (" + t + "), frame pacer stays stood down");
                return true;
            }
        }
        try {
            return (boolean) h.invokeExact();
        } catch (Throwable t) {
            fixedTickLookupFailed = true;
            return true;
        }
    }

    public static boolean isViewpointDetected() {
        return modDetected || checkDetection();
    }

    public static void setViewpointDetected(boolean detected) {
        modDetected = detected;
    }

    public static Mode getMode() {
        return currentMode;
    }

    public static String getStanddownModeString() {
        return currentMode.name();
    }

    public static void setStanddownMode(String modeStr) {
        currentMode = parseMode(modeStr);
        PZOConfig.setViewpointStanddownMode(currentMode.name());
        PZOLogger.info("[ViewpointStanddownGovernor] Standdown mode updated to: " + currentMode.name() + " (Active: " + isStanddownActive() + ")");
    }

    public static void toggleStanddown() {
        if (currentMode == Mode.AUTO) {
            setStanddownMode("ENABLED");
        } else if (currentMode == Mode.ENABLED) {
            setStanddownMode("DISABLED");
        } else {
            setStanddownMode("AUTO");
        }
    }
}
