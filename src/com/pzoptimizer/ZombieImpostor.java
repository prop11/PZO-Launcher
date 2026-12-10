package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import zombie.ai.states.PathFindState;
import zombie.ai.states.WalkTowardState;
import zombie.ai.states.ZombieIdleState;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoZombie;
import zombie.core.skinnedmodel.DeadBodyAtlas;
import zombie.core.textures.ColorInfo;
import zombie.core.textures.Texture;
import zombie.iso.IsoCamera;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoUtils;
import zombie.iso.fboRenderChunk.FBORenderCell;
import zombie.iso.sprite.IsoSprite;
import zombie.network.GameServer;

/**
 * JVM_ZombieImpostors. A zombie far from the camera character is drawn as one of the game's own generic zombie pictures
 * from DeadBodyAtlas (2 bodies x 8 directions x 4 walk + 4 idle frames, the ones stock uses as a black silhouette when a
 * zombie has no model slot) instead of its 3D model, lit by its square like a corpse. It skips the model draw on the
 * game thread (camera data, light update, drawModel) and the skinned draw on the render thread. Its outfit isn't shown:
 * exact outfits would need a picture set per zombie (the atlas key has every item's blood level), about 1.8 MB each.
 *
 * Far means more than 30 / zoom tiles away, never under 10: 30 tiles at zoom 1, 15 at 2, 10 at 3 and wider. Only plain
 * walking (walk toward, path find) and idle zombies; anything else (lunging, attacking, thumping, eating, hit, falling,
 * crawling, on the floor, on fire, sprinters, skeletons, outlined, a mod's own zombie class) keeps its model, and so does
 * a zombie whose picture isn't in the atlas yet. Viewpoint's own 3D view always gets models. Shadows are drawn
 * elsewhere and stay. Bones still update, so hits and animation events are unchanged.
 */
public final class ZombieImpostor {
    private static final float REACH = 30f, MIN_REACH = 10f;
    private static final ColorInfo light = new ColorInfo();

    // Game thread only
    static long flat, model;
    public static volatile boolean live = true;
    private static boolean failed;

    private static final class Fields {
        static final VarHandle ANIM_TIME, ANIM_DURATION, ENTRY, READY;

        static {
            try {
                var zl = MethodHandles.privateLookupIn(IsoZombie.class, MethodHandles.lookup());
                ANIM_TIME = zl.findVarHandle(IsoZombie.class, "characterTextureAnimTime", float.class);
                ANIM_DURATION = zl.findVarHandle(IsoZombie.class, "characterTextureAnimDuration", float.class);
                var al = MethodHandles.privateLookupIn(DeadBodyAtlas.class, MethodHandles.lookup());
                Class<?> entry = Class.forName("zombie.core.skinnedmodel.DeadBodyAtlas$AtlasEntry", false, DeadBodyAtlas.class.getClassLoader());
                ENTRY = al.findVarHandle(DeadBodyAtlas.BodyTexture.class, "entry", entry);
                READY = al.findVarHandle(entry, "ready", boolean.class);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private ZombieImpostor() {}

    /** In place of legsSprite.renderActiveModel() in IsoGameCharacter.render. */
    public static void renderModel(IsoSprite legs, IsoGameCharacter chr, float x, float y, float z) {
        if (live && !failed && chr instanceof IsoZombie zombie && zombie.getClass() == IsoZombie.class) {
            try {
                if (drawFlat(zombie, x, y, z)) {
                    flat++;
                    return;
                }
            } catch (Throwable t) {
                failed = true;
                PZOLogger.warn("[ZombieImpostor] Stood down, every zombie keeps its model: " + t);
            }
        }
        model++;
        legs.renderActiveModel();
    }

    private static boolean drawFlat(IsoZombie zombie, float x, float y, float z) {
        if (GameServer.server || ViewpointStanddownGovernor.isOwnViewActive()) return false;
        int p = IsoCamera.frameState.playerIndex;
        float zoom = IsoCamera.frameState.zoom;
        float reach = Math.max(MIN_REACH, REACH / Math.max(zoom, 0.01f));
        float dx = x - IsoCamera.frameState.camCharacterX, dy = y - IsoCamera.frameState.camCharacterY;
        if (dx * dx + dy * dy < reach * reach) return false;

        boolean moving = zombie.isCurrentState(WalkTowardState.instance()) || zombie.isCurrentState(PathFindState.instance());
        if (!moving && !zombie.isCurrentState(ZombieIdleState.instance())) return false;
        if (zombie.isOnFire() || zombie.isCrawling() || zombie.isOnFloor() || zombie.isSkeleton() || zombie.isOutlineHighlight(p)) return false;
        String walk = zombie.getWalkType();
        if (walk != null && walk.startsWith("sprint")) return false;
        float alpha = zombie.getAlpha(p);
        if (alpha <= 0f) return false;

        // Same frame and track time as IsoZombie.renderTextureInsteadOfModel, so stock and PZO share the pictures
        float time = (float) Fields.ANIM_TIME.get(zombie), duration = (float) Fields.ANIM_DURATION.get(zombie);
        int frame = duration > 0f ? (int) (time / duration * 4f) : 0;
        if (frame < 0 || frame > 3) frame = 0;
        float trackTime = (moving ? 0.67f : 1.0f) * (frame / 4f);
        DeadBodyAtlas.BodyTexture tex = DeadBodyAtlas.instance.getBodyTexture(zombie.isFemale(), "zombie",
            moving ? "walktoward" : "idle", zombie.getDir(), frame, trackTime);
        if (!ready(tex)) return false;

        if (IsoSprite.globalOffsetX == -1f) {
            IsoSprite.globalOffsetX = -IsoCamera.frameState.offX;
            IsoSprite.globalOffsetY = -IsoCamera.frameState.offY;
        }
        float sx = IsoUtils.XToScreen(x, y, z, 0) + IsoSprite.globalOffsetX + IsoCamera.cameras[p].fixJigglyModelsX * zoom;
        float sy = IsoUtils.YToScreen(x, y, z, 0) + IsoSprite.globalOffsetY + IsoCamera.cameras[p].fixJigglyModelsY * zoom;
        light.set(1f, 1f, 1f, 1f);
        IsoGridSquare sq = zombie.getCurrentSquare();
        if (sq != null) {
            sq.interpolateLight(light, x - sq.getX(), y - sq.getY());
            if (FBORenderCell.instance.isBlackedOutBuildingSquare(sq)) light.set(0f, 0f, 0f, 1f);
        }
        tex.render(x, y, z, sx, sy, light.r, light.g, light.b, alpha);
        zombie.sx = sx;
        zombie.sy = sy;
        return true;
    }

    // A picture still waiting for its render job would draw nothing for a frame or two
    private static boolean ready(DeadBodyAtlas.BodyTexture tex) {
        if (tex == null) return false;
        Object entry = Fields.ENTRY.get(tex);
        if (entry == null || !(boolean) Fields.READY.get(entry)) return false;
        Texture t = tex.getTexture();
        return t != null && t.isReady();
    }

    public static String report() {
        return "flat " + flat + ", models " + model + (failed ? ", stood down" : "");
    }
}
