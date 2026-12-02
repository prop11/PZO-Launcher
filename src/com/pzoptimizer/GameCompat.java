package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import zombie.characters.IsoGameCharacter;
import zombie.core.Core;
import zombie.core.PerformanceSettings;
import java.util.List;

/**
 * Game methods whose signature changed between the builds I support. PZO compiles against one build, so a direct call
 * would bake in that exact signature and throw NoSuchMethodError on the other. These get looked up by name on first use
 * instead:
 * - IsoGridSquare.getObjects(): PZArrayList (42.21, itself a java.util.List) -> List (42.22)
 * - ZomboidFileSystem.getModIDs(): ArrayList (42.21) -> List (42.22)
 * - IsoPlayer.teleportTo(x, y, z): z is an int (42.21) -> float (42.22)
 */
public final class GameCompat {

    private GameCompat() {}

    // Lazy, because the lookups load game classes and the agent may still be defining them
    private static final class H {
        static final MethodHandle GET_OBJECTS = find(zombie.iso.IsoGridSquare.class, "getObjects",
            MethodType.methodType(List.class, zombie.iso.IsoGridSquare.class));
        static final MethodHandle GET_MOD_IDS = find(zombie.ZomboidFileSystem.class, "getModIDs",
            MethodType.methodType(List.class, zombie.ZomboidFileSystem.class));
        static final MethodHandle TELEPORT = teleport();

        private static MethodHandle find(Class<?> owner, String name, MethodType erased) {
            try {
                return MethodHandles.publicLookup().unreflect(owner.getMethod(name)).asType(erased);
            } catch (Throwable t) {
                PZOLogger.warn("[GameCompat] " + owner.getSimpleName() + "." + name + "() not found: " + t);
                return null;
            }
        }

        private static MethodHandle teleport() {
            MethodType erased = MethodType.methodType(void.class, zombie.characters.IsoPlayer.class, float.class, float.class, float.class);
            MethodHandles.Lookup l = MethodHandles.publicLookup();
            try {
                return l.findVirtual(zombie.characters.IsoPlayer.class, "teleportTo",
                    MethodType.methodType(void.class, float.class, float.class, float.class));
            } catch (Throwable ignored) {
            }
            try {
                MethodHandle intZ = l.findVirtual(zombie.characters.IsoPlayer.class, "teleportTo",
                    MethodType.methodType(void.class, float.class, float.class, int.class));
                MethodHandle toInt = MethodHandles.lookup().findStatic(GameCompat.class, "floorZ", MethodType.methodType(int.class, float.class));
                return MethodHandles.filterArguments(intZ, 3, toInt).asType(erased);
            } catch (Throwable t) {
                PZOLogger.warn("[GameCompat] IsoPlayer.teleportTo(x, y, z) not found: " + t);
                return null;
            }
        }
    }

    private static final class BuildApi {
        static final MethodHandle CHUNK_RENDERER = staticGetter(PerformanceSettings.class, "fboRenderChunk", boolean.class);
        static final MethodHandle SAVE_WORLD = saveWorldGetter();
        static final MethodHandle GOD_MODE = cheat("setGodMod");
        static final MethodHandle INVISIBLE = cheat("setInvisible");

        private static MethodHandle saveWorldGetter() {
            try {
                return MethodHandles.publicLookup().findStatic(Core.class, "gameSaveWorld", MethodType.methodType(String.class));
            } catch (ReflectiveOperationException e) {
                return staticGetter(Core.class, "gameSaveWorld", String.class);
            }
        }

        private static MethodHandle staticGetter(Class<?> owner, String name, Class<?> type) {
            try {
                return MethodHandles.publicLookup().findStaticGetter(owner, name, type);
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }

        private static MethodHandle cheat(String name) {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            try {
                MethodHandle old = lookup.findVirtual(IsoGameCharacter.class, name,
                    MethodType.methodType(void.class, boolean.class, boolean.class));
                return MethodHandles.insertArguments(old, 2, true);
            } catch (ReflectiveOperationException e) {
                try {
                    return lookup.findVirtual(IsoGameCharacter.class, name, MethodType.methodType(void.class, boolean.class));
                } catch (ReflectiveOperationException missing) {
                    return null;
                }
            }
        }
    }

    public static boolean chunkRendererEnabled() {
        // 42.23 removed the alternate renderer and always uses FBORenderCell.
        if (BuildApi.CHUNK_RENDERER == null) return true;
        try {
            return (boolean) BuildApi.CHUNK_RENDERER.invokeExact();
        } catch (Throwable t) {
            return false;
        }
    }

    static String saveWorld() {
        if (BuildApi.SAVE_WORLD == null) return null;
        try {
            return (String) BuildApi.SAVE_WORLD.invokeExact();
        } catch (Throwable t) {
            return null;
        }
    }

    static void setBenchmarkCheat(IsoGameCharacter player, boolean godMode, boolean enabled) {
        MethodHandle setter = godMode ? BuildApi.GOD_MODE : BuildApi.INVISIBLE;
        if (setter == null) return;
        try {
            setter.invokeExact(player, enabled);
        } catch (Throwable t) {
            PZOLogger.warn("[GameCompat] Benchmark character setting failed: " + t);
        }
    }

    // The 42.21 overload takes a whole level
    private static int floorZ(float z) {
        return (int) Math.floor(z);
    }

    @SuppressWarnings("unchecked")
    public static List<zombie.iso.IsoObject> objects(zombie.iso.IsoGridSquare square) {
        try {
            return (List<zombie.iso.IsoObject>) (List<?>) H.GET_OBJECTS.invokeExact(square);
        } catch (Throwable t) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    public static List<String> modIds() {
        zombie.ZomboidFileSystem fs = zombie.ZomboidFileSystem.instance;
        if (fs == null || H.GET_MOD_IDS == null) return List.of();
        try {
            return (List<String>) (List<?>) H.GET_MOD_IDS.invokeExact(fs);
        } catch (Throwable t) {
            return List.of();
        }
    }

    public static void teleport(zombie.characters.IsoPlayer player, float x, float y, float z) {
        if (H.TELEPORT == null) return;
        try {
            H.TELEPORT.invokeExact(player, x, y, z);
        } catch (Throwable t) {
            PZOLogger.warn("[GameCompat] teleport failed: " + t);
        }
    }
}
