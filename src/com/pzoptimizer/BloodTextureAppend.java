package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;
import java.util.WeakHashMap;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.characters.IsoPlayer;
import zombie.core.math.PZMath;
import zombie.debug.DebugOptions;
import zombie.iso.IsoCamera;
import zombie.iso.IsoChunk;
import zombie.iso.IsoDirections;
import zombie.iso.IsoFloorBloodSplat;
import zombie.iso.fboRenderChunk.FBORenderCell;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;
import zombie.iso.fboRenderChunk.FBORenderLevels;
import zombie.iso.fboRenderChunk.FBORenderSnow;
import zombie.iso.fboRenderChunk.ObjectRenderLayer;
import zombie.network.GameClient;
import zombie.network.GameServer;

/** Appends the first small blood splat to a previously clean, unobstructed ground-level chunk texture. */
public final class BloodTextureAppend {
    private static final String SELF = "com/pzoptimizer/BloodTextureAppend";
    private static final String LEVELS = "zombie/iso/fboRenderChunk/FBORenderLevels";
    private static final String CHUNK = "Lzombie/iso/IsoChunk;";
    private static final String MANAGER = "Lzombie/iso/fboRenderChunk/FBORenderChunkManager;";
    private static final long BLOOD = FBORenderChunk.DIRTY_BLOOD;
    private static final WeakHashMap<FBORenderChunk, WeakReference<IsoChunk>> clean = new WeakHashMap<>();
    static volatile boolean preservesLists;

    private static final class GameMethods {
        static final VarHandle CACHING;
        static final MethodHandle DRAW;
        static {
            VarHandle caching = null;
            MethodHandle draw = null;
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                caching = MethodHandles.privateLookupIn(FBORenderChunkManager.class, lookup)
                    .findVarHandle(FBORenderChunkManager.class, "caching", boolean.class);
                draw = MethodHandles.privateLookupIn(FBORenderCell.class, lookup)
                    .findVirtual(FBORenderCell.class, "renderOneLevel_Blood", MethodType.methodType(void.class,
                        IsoChunk.class, int.class, int.class, int.class, int.class, int.class));
            } catch (ReflectiveOperationException e) {
                PZOLogger.warn("[BloodTextureAppend] Chunk bake methods unavailable: " + e);
            }
            CACHING = caching;
            DRAW = draw;
        }
    }

    private BloodTextureAppend() {}

    private static boolean available() {
        return GameMethods.DRAW != null && !Core.debug && !GameClient.client && !GameServer.server
            && IsoPlayer.numPlayers == 1 && !"loaded".equals(Extensions.pzoeStatus())
            && !ShaderPatchHost.anyLive() && !ViewpointStanddownGovernor.isOwnViewActive()
            && (!FBORenderLevels.clearCachedSquares || preservesLists && !ChunkBakeBudget.clearOnInvalidate(BLOOD))
            && DebugOptions.instance.terrain.renderTiles.bloodDecals.getValue()
            && Core.getInstance().getOptionBloodDecals() == IsoChunk.renderByIndex.length;
    }

    public static void baked(FBORenderChunkManager manager, IsoChunk chunk, int level, boolean clearDirty) {
        FBORenderChunk texture = manager.renderChunk;
        if (!clearDirty || texture == null || !manager.isCaching() || !texture.isTopLevel(level)) return;
        clean.remove(texture);
        if (level == 0 && texture.getMinLevel() == 0 && chunk.floorBloodSplats.size() == 0
            && chunk.floorBloodSplatsFade.isEmpty() && available()) {
            clean.put(texture, new WeakReference<>(chunk));
        }
    }

    public static boolean needsBake(FBORenderLevels levels, int level, float zoom, FBORenderChunkManager manager) {
        if (!levels.isDirty(level, zoom)) return false;
        FBORenderChunk texture = manager.renderChunk;
        if (texture == null) return true;
        WeakReference<IsoChunk> snapshot = clean.remove(texture);
        IsoChunk chunk = texture.chunk;
        if (snapshot == null || snapshot.get() != chunk || level != 0 || texture.getTopLevel() != 0
            || !levels.isDirty(level, BLOOD, zoom) || levels.isDirty(level, ~BLOOD, zoom)
            || !available() || IsoCamera.frameState.camCharacterZ < 0f || FBORenderSnow.getInstance().isSnowAnywhere()
            || !chunk.floorBloodSplatsFade.isEmpty() || chunk.floorBloodSplats.size() != 1
            || !eligible(chunk, chunk.floorBloodSplats.get(0), levels.getPlayerIndex())) return true;

        SpriteRenderer renderer = SpriteRenderer.instance;
        renderer.glDoEndFrame();
        renderer.glDoStartFrameFlipY(texture.w, texture.h, texture.highRes ? 1f : 0f, levels.getPlayerIndex());
        texture.beginMainThread(false);
        GameMethods.CACHING.set(manager, true);
        try {
            int x = chunk.wx * 8, y = chunk.wy * 8;
            GameMethods.DRAW.invokeExact(FBORenderCell.instance, chunk, level, x, y, x + 8, y + 8);
            levels.clearDirty(level, zoom);
            return false;
        } catch (Throwable e) {
            PZOLogger.warn("[BloodTextureAppend] Retrying as a full chunk bake: " + e);
            return true;
        } finally {
            manager.endCaching();
        }
    }

    private static boolean eligible(IsoChunk chunk, IsoFloorBloodSplat splat, int player) {
        int x = PZMath.fastfloor(splat.x), y = PZMath.fastfloor(splat.y);
        if (x < 3 || x > 4 || y < 3 || y > 4 || PZMath.fastfloor(splat.z) != 0
            || splat.type < 0 || splat.type >= IsoFloorBloodSplat.FLOOR_BLOOD_TYPES.length) return false;
        var sprite = IsoFloorBloodSplat.spriteMap.get(IsoFloorBloodSplat.FLOOR_BLOOD_TYPES[splat.type]);
        var image = sprite == null ? null : sprite.getTextureForCurrentFrame(IsoDirections.N);
        if (image == null || !image.isReady() || image.getWidth() > 64 || image.getHeight() > 64) return false;
        var cutaways = chunk.getCutawayDataForLevel(0);
        for (int yy = y - 2; yy <= y + 2; yy++) {
            for (int xx = x - 2; xx <= x + 2; xx++) {
                var square = chunk.getGridSquare(xx, yy, 0);
                if (square == null || !square.isOutside() || square.getFloor() == null
                    || square.getObjects().size() != 1 || !square.getStaticMovingObjects().isEmpty()
                    || square.getFloor().getRenderInfo(player).layer != ObjectRenderLayer.Floor
                    || !cutaways.shouldRenderSquare(player, square)) return false;
            }
        }
        return true;
    }

    static boolean patch(ClassNode node) {
        MethodNode begin = AsmSupport.findMethod(node, "beginRenderChunkLevel", "(" + CHUNK + "IFZZ)Z");
        MethodNode end = AsmSupport.findMethod(node, "endRenderChunkLevel", "(" + CHUNK + "IFZ)V");
        if (begin == null || end == null) return false;
        int found = 0;
        for (var instruction : begin.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(LEVELS)
                && call.name.equals("isDirty") && call.desc.equals("(IF)Z")) {
                begin.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
                begin.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "needsBake",
                    "(L" + LEVELS + ";IF" + MANAGER + ")Z", false));
                found++;
            }
        }
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
        hook.add(new VarInsnNode(Opcodes.ALOAD, 1));
        hook.add(new VarInsnNode(Opcodes.ILOAD, 2));
        hook.add(new VarInsnNode(Opcodes.ILOAD, 4));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "baked", "(" + MANAGER + CHUNK + "IZ)V", false));
        end.instructions.insert(hook);
        return found == 1;
    }
}
