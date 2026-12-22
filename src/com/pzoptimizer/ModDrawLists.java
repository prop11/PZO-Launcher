package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import zombie.ZomboidFileSystem;
import zombie.core.SpriteRenderer;
import zombie.core.Styles.Style;
import zombie.core.sprite.GenericSpriteRenderState;
import zombie.core.sprite.SpriteRenderState;
import zombie.core.textures.TextureDraw;

/**
 * Mod drawing lists (JVM_ModDrawLists, live). The places where mods draw into the world (ModDrawListsPatch) record into
 * their own list instead of the world's, and pushFrameDown puts each list back where it was started. The frame the
 * render thread gets is the same as without this, draw for draw. No FPS in it: it's what lets the world be built
 * somewhere else later while mod code stays on the game thread.
 *
 * Draws are moved between the lists, never copied, because the post-render list and the game hold on to the objects.
 *
 * If a mod throws and end() never comes, the list just stays open and takes everything after it too, so the order
 * still holds. begin() inside an open list only counts.
 */
public final class ModDrawLists {
    static final int STATES = 3;
    private static final int CHECK_FRAMES = 600;

    public static volatile boolean active = false;

    // Game thread only, except that worker threads may read it through active()
    private static ModDrawState open;
    private static int depth;
    private static SpriteRenderState owner;
    private static boolean ownerUi;
    private static final ModDrawState[][] pool = new ModDrawState[STATES][8];
    private static int used;
    private static TextureDraw[] spare = new TextureDraw[64];

    private static boolean armed, finishSeen, failed, classic, logged;
    private static int untilCheck;
    private static String[] checkedAgainst;

    private ModDrawLists() {}

    private static final class Fields {
        // What a draw call leaves behind for the next one. It has to follow the drawing in and out of a list
        static final VarHandle[] CARRIED;
        static final VarHandle LIVE;

        static {
            VarHandle[] carried = null;
            VarHandle live = null;
            try {
                MethodHandles.Lookup l = MethodHandles.privateLookupIn(GenericSpriteRenderState.class, MethodHandles.lookup());
                String[] names = {"useVertColorsArray", "texture2Color0", "texture2Color1", "texture2Color2", "texture2Color3",
                    "wallShaderTexRender", "texture1Cutaway", "texture1CutawayX", "texture1CutawayY", "texture1CutawayW",
                    "texture1CutawayH", "texture2Cutaway"};
                VarHandle[] found = new VarHandle[names.length];
                for (int i = 0; i < names.length; i++) found[i] = handle(l, names[i]);
                live = handle(l, "liveSprites");
                carried = found;
            } catch (ReflectiveOperationException | RuntimeException e) {
                PZOLogger.warn("[ModDrawLists] The sprite list has changed in this game version, staying off: " + e);
            }
            CARRIED = carried;
            LIVE = live;
        }

        private static VarHandle handle(MethodHandles.Lookup l, String name) throws ReflectiveOperationException {
            return l.unreflectVarHandle(GenericSpriteRenderState.class.getDeclaredField(name));
        }
    }

    /** SpriteRendererStates.getPopulatingActiveState: the list drawing goes to right now. */
    public static GenericSpriteRenderState active(SpriteRenderState main) {
        ModDrawState s = open;
        // Something that switches to the UI list while a world list is open still gets the UI list
        return s == null || main != owner || main.stateUi.active != ownerUi ? main.getActiveState() : s;
    }

    /** True while a mod drawing stretch is open on the game thread. */
    public static boolean isOpen() {
        return open != null;
    }

    /** Hash of the carried draw state fields that persist across draws in a sprite list. */
    public static long carriedStamp(GenericSpriteRenderState s) {
        if (Fields.CARRIED == null || s == null) return 0L;
        long h = System.identityHashCode(s.defaultStyle) * 0x9E3779B97F4A7C15L;
        for (VarHandle vh : Fields.CARRIED) {
            Object v = vh.get(s);
            h = (h ^ (v == null ? 0 : (v instanceof Number ? v.hashCode() : System.identityHashCode(v)))) * 0x9E3779B97F4A7C15L;
        }
        return h;
    }

    /**
     * Appends draws [from, from + count) from a worker buffer into target by swapping TextureDraw slots in place.
     * Preserves unique ownership of every TextureDraw across all lists and keeps target's liveSprites consistent.
     */
    public static int spliceRange(GenericSpriteRenderState target, GenericSpriteRenderState src, int from, int count) {
        if (count <= 0) return 0;
        if (Fields.LIVE == null) return -1;
        int dst = target.numSprites;
        int end = dst + count;
        if (end > target.sprite.length) {
            int length = end * 3 / 2 + 1;
            target.sprite = Arrays.copyOf(target.sprite, length);
            target.style = Arrays.copyOf(target.style, length);
        }
        TextureDraw[] dstSprites = target.sprite;
        Style[] dstStyles = target.style;
        TextureDraw[] srcSprites = src.sprite;
        Style[] srcStyles = src.style;
        for (int i = 0; i < count; i++) {
            int di = dst + i;
            int si = from + i;
            TextureDraw spareDraw = dstSprites[di];
            dstSprites[di] = srcSprites[si];
            dstStyles[di] = srcStyles[si];
            srcSprites[si] = spareDraw;
            srcStyles[si] = null;
        }
        target.numSprites = end;
        if ((int) Fields.LIVE.get(target) < end) Fields.LIVE.set(target, end);
        return count;
    }

    /** Head of SpriteRenderer.prePopulating. */
    public static void frameStart(Object renderer) {
        // A frame that was started but never handed over still has to give its lists back before the clear
        if (used > 0) finish(renderer);
        // Without the pushFrameDown hook nothing would put the lists back, so it has to have run since the last frame
        armed = finishSeen;
        finishSeen = false;
        if (!armed || !active || failed) {
            armed = false;
            return;
        }
        if (--untilCheck <= 0 || checkedAgainst != RemoteCompatList.classicRenderer()) {
            untilCheck = CHECK_FRAMES;
            checkedAgainst = RemoteCompatList.classicRenderer();
            classic = classicModLoaded(checkedAgainst);
        }
        if (classic || ViewpointStanddownGovernor.ownViewNow() || Fields.CARRIED == null) armed = false;
    }

    public static void begin() {
        if (open != null) {
            depth++;
            return;
        }
        if (!armed) return;
        SpriteRenderState main = SpriteRenderer.instance.states.getPopulating();
        if (main.stateUi.active || main.index < 0 || main.index >= STATES || (owner != null && owner != main)) return;
        ModDrawState[] lists = pool[main.index];
        if (used == lists.length) pool[main.index] = lists = Arrays.copyOf(lists, used * 2);
        ModDrawState s = lists[used];
        if (s == null) s = lists[used] = new ModDrawState(main.index);
        s.at = main.numSprites;
        s.postAt = main.postRender.size();
        carry(main, s);
        used++;
        owner = main;
        ownerUi = false;
        depth = 1;
        open = s;
    }

    public static void end() {
        ModDrawState s = open;
        if (s == null || --depth > 0) return;
        close(s);
    }

    private static void close(ModDrawState s) {
        open = null;
        depth = 0;
        carry(s, owner);
        if (s.numSprites == 0 && s.postRender.isEmpty()) used--;
    }

    private static void carry(GenericSpriteRenderState from, GenericSpriteRenderState to) {
        to.defaultStyle = from.defaultStyle;
        for (VarHandle h : Fields.CARRIED) h.set(to, h.get(from));
    }

    /** Head of SpriteRenderer.pushFrameDown, before the frame capture reads the list. */
    public static void finish(Object renderer) {
        finishSeen = true;
        if (used == 0) return;
        SpriteRenderState main = owner;
        int lists = used, draws = 0;
        try {
            if (open != null) close(open);
            lists = used;
            if (main != ((SpriteRenderer) renderer).states.getPopulating()) {
                throw new IllegalStateException("the frame changed hands while its lists were waiting");
            }
            draws = merge(main, pool[main.index], lists);
        } catch (RuntimeException e) {
            failed = true;
            if (main != null) for (int i = 0; i < lists; i++) pool[main.index][i].clear();
            PZOLogger.warn("[ModDrawLists] Couldn't put the lists back, off until the next launch: " + e);
        } finally {
            used = 0;
            owner = null;
            open = null;
            depth = 0;
        }
        if (!logged && draws > 0) {
            logged = true;
            PZOLogger.info("[ModDrawLists] Recording mod drawing: " + lists + " list(s), " + draws + " draws in the first frame");
        }
    }

    /** Opens a gap in the world list for every recorded list and moves its draws in. Works from the back, in place. */
    static int merge(GenericSpriteRenderState main, ModDrawState[] lists, int count) {
        int total = 0, last = 0;
        for (int i = 0; i < count; i++) {
            if (lists[i].at < last || lists[i].at > main.numSprites) throw new IllegalStateException("list " + i + " starts at " + lists[i].at);
            last = lists[i].at;
            total += lists[i].numSprites;
        }
        int end = main.numSprites + total;
        if (end > main.sprite.length) {
            int length = end * 3 / 2 + 1;
            main.sprite = Arrays.copyOf(main.sprite, length);
            main.style = Arrays.copyOf(main.style, length);
        }
        TextureDraw[] sprite = main.sprite;
        Style[] style = main.style;
        // The unused draws past the end go to the recorded lists, so neither side has to make new ones next frame
        if (spare.length < total) spare = new TextureDraw[total * 2];
        System.arraycopy(sprite, main.numSprites, spare, 0, total);

        int src = main.numSprites, dst = end, left = total;
        for (int i = count - 1; i >= 0; i--) {
            ModDrawState s = lists[i];
            int moved = src - s.at, n = s.numSprites;
            src -= moved;
            dst -= moved;
            System.arraycopy(sprite, src, sprite, dst, moved);
            System.arraycopy(style, src, style, dst, moved);
            dst -= n;
            System.arraycopy(s.sprite, 0, sprite, dst, n);
            System.arraycopy(s.style, 0, style, dst, n);
            left -= n;
            System.arraycopy(spare, left, s.sprite, 0, n);
            if (!s.postRender.isEmpty()) {
                main.postRender.addAll(Math.min(s.postAt, main.postRender.size()), s.postRender);
                s.postRender.clear();
            }
            s.clear();
        }
        Arrays.fill(spare, 0, total, null);
        main.numSprites = end;
        if ((int) Fields.LIVE.get(main) < end) Fields.LIVE.set(main, end);
        return total;
    }

    private static boolean classicModLoaded(String[] entries) {
        if (entries.length == 0) return false;
        try {
            ZomboidFileSystem fs = ZomboidFileSystem.instance;
            List<String> ids = GameCompat.modIds();
            for (String id : ids) {
                String dir = fs.getModDir(id);
                if (dir == null) continue;
                String path = dir.replace('\\', '/').toLowerCase(Locale.ROOT) + "/";
                for (String e : entries) {
                    if (!path.contains(e)) continue;
                    if (!classic) PZOLogger.info("[ModDrawLists] Off: " + id + " is on the online list of mods that need the usual drawing");
                    return true;
                }
            }
        } catch (RuntimeException e) {
            PZOLogger.warn("[ModDrawLists] Couldn't read the mod list: " + e);
        }
        return false;
    }
}
