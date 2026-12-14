package com.pzoptimizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import zombie.core.SpriteRenderer;
import zombie.core.Styles.AdditiveStyle;
import zombie.core.Styles.TransparentStyle;
import zombie.core.sprite.GenericSpriteRenderState;
import zombie.core.sprite.SpriteRenderState;
import zombie.core.textures.TextureDraw;

/** Plays the same random drawing with the lists off and on, through the game's own classes, and compares the frames. */
public final class ModDrawCheck {
    private static int bad;
    private static final SpriteRenderer R = SpriteRenderer.instance;

    private static final class Drawer extends TextureDraw.GenericDrawer {
        final int id;
        final List<Integer> log;
        Drawer(int id, List<Integer> log) { this.id = id; this.log = log; }
        @Override public void render() {}
        @Override public void postRender() { log.add(id); }
    }

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) bad++;
    }

    public static void main(String[] args) throws Exception {
        for (String name : ModDrawAgent.PATCHES.keySet()) {
            try {
                Class<?> c = Class.forName(name.replace('/', '.'), false, ModDrawCheck.class.getClassLoader());
                // Links, so the verifier runs, without the static initialiser
                java.lang.invoke.MethodHandles.privateLookupIn(c, java.lang.invoke.MethodHandles.lookup()).findStatic(c, "none",
                    java.lang.invoke.MethodType.methodType(void.class));
            } catch (NoSuchMethodException expected) {
            } catch (Throwable t) {
                check(false, name + " links: " + t);
                continue;
            }
            check(Boolean.TRUE.equals(ModDrawAgent.done.get(name)), name + " patched");
        }

        // Slots start empty every frame, so every field can be compared
        List<byte[]> off = new ArrayList<>(), on = new ArrayList<>();
        List<Integer> postOff = new ArrayList<>(), postOn = new ArrayList<>();
        long[] listed = new long[1];
        for (int pass = 0; pass < 2; pass++) {
            ModDrawLists.active = pass == 1;
            settle();
            for (int f = 0; f < 400; f++) {
                empty();
                byte[] got = frame(new Random(f), pass == 0 ? postOff : postOn, listed, f % 7 == 3, null);
                (pass == 0 ? off : on).add(got);
            }
            // The last frames' callbacks run when their states come round again
            settle();
        }
        int same = 0;
        for (int i = 0; i < off.size(); i++) if (Arrays.equals(off.get(i), on.get(i))) same++;
        check(same == off.size(), same + " of " + off.size() + " frames byte-identical with the lists on");
        check(listed[0] > 1000, listed[0] + " lists were recorded");
        check(!postOff.isEmpty() && postOff.equals(postOn), "post-render callbacks: same " + postOff.size() + ", same order (" + postOn.size() + ")");

        // Slots reused, as in the game: no draw may sit in two places, and none may go missing
        ModDrawLists.active = true;
        boolean unique = true, right = true;
        for (int f = 0; f < 600; f++) {
            List<Integer> want = new ArrayList<>();
            frame(new Random(1000 + f), new ArrayList<>(), null, f % 5 == 0, want);
            SpriteRenderState s = R.states.getReady() != null ? R.states.getReady() : R.states.getRendering();
            java.util.Set<TextureDraw> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (TextureDraw d : s.sprite) if (d != null && !seen.add(d)) unique = false;
            for (ModDrawState m : lists(s.index)) if (m != null) for (TextureDraw d : m.sprite) if (d != null && !seen.add(d)) unique = false;
            if (want.size() != s.numSprites) right = false;
            for (int i = 0; i < Math.min(want.size(), s.numSprites); i++) if (s.sprite[i].a != want.get(i)) right = false;
        }
        check(unique, "600 frames with reused slots: no draw object shared between lists");
        check(right, "600 frames with reused slots: every draw in emission order");

        // A begin without an end (a mod's error) and a nested begin
        wipeFrameStart();
        R.glDepthFunc(1);
        ModDrawLists.begin();
        R.glDepthFunc(2);
        ModDrawLists.begin();
        R.glDepthFunc(3);
        ModDrawLists.end();
        R.glDepthFunc(4);
        check(R.states.getPopulating().numSprites == 1, "draws inside a list stay out of the world's");
        R.startOffscreenUI();
        R.glDepthFunc(50);
        R.stopOffscreenUI();
        check(R.states.getPopulating().stateUi.numSprites == 1, "switching to the UI inside a list still reaches the UI");
        R.glDepthFunc(5);
        SpriteRenderState cur = R.states.getPopulating();
        push();
        check(order(cur).equals(List.of(1, 2, 3, 4, 5)), "unclosed list: " + order(cur));

        // A frame nobody handed over
        R.prePopulating();
        ModDrawLists.begin();
        List<Integer> log = new ArrayList<>();
        R.drawGeneric(new Drawer(9, log));
        ModDrawLists.end();
        R.prePopulating();
        check(log.equals(List.of(9)) && R.states.getPopulating().numSprites == 0, "an abandoned frame still runs its callbacks: " + log);
        push();

        // Without pushFrameDown's hook nothing may be recorded
        R.prePopulating();
        R.prePopulating();
        ModDrawLists.begin();
        R.glDepthFunc(1);
        ModDrawLists.end();
        check(R.states.getPopulating().numSprites == 1, "no recording when the last frame wasn't put back together");
        push();

        double offNs = time(false), onNs = time(true);
        System.out.printf("     6000 draws, 20 lists: %.1f us off, %.1f us on%n", offNs / 1000, onNs / 1000);
        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        System.exit(bad == 0 ? 0 : 1);
    }


    private static double time(boolean on) throws Exception {
        ModDrawLists.active = on;
        long best = Long.MAX_VALUE;
        for (int f = 0; f < 4000; f++) {
            long t = System.nanoTime();
            R.prePopulating();
            for (int i = 0; i < 6000; i++) {
                if (i % 300 == 10) ModDrawLists.begin();
                R.glDepthFunc(i);
                if (i % 300 == 20) ModDrawLists.end();
            }
            push();
            if (f > 1000) best = Math.min(best, System.nanoTime() - t);
        }
        return best;
    }

    private static ModDrawState[] lists(int index) throws Exception {
        var f = ModDrawLists.class.getDeclaredField("pool");
        f.setAccessible(true);
        return ((ModDrawState[][]) f.get(null))[index];
    }

    private static List<Integer> order(GenericSpriteRenderState s) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < s.numSprites; i++) out.add(s.sprite[i].a);
        return out;
    }

    private static void push() {
        R.pushFrameDown();
        // What the render thread does, so the three states go round
        R.states.moveReadyToRendering();
    }

    private static void wipeFrameStart() throws Exception {
        R.prePopulating();
        push();
        R.prePopulating();
    }

    /** Each of the three states keeps its vertex colours from its own last frame, so both passes start from none. */
    private static void settle() {
        for (int i = 0; i < 3; i++) {
            R.prePopulating();
            R.clearUseVertColorsArray();
            R.setUseVertColorsArray((byte) -1, 0, 0, 0, 0);
            push();
        }
    }

    private static void empty() throws Exception {
        SpriteRenderState s = R.states.getPopulating();
        R.prePopulating();
        Arrays.fill(s.sprite, null);
        for (ModDrawState m : lists(s.index)) if (m != null) Arrays.fill(m.sprite, null);
        push();
    }

    /** One frame: world draws with mod lists among them, some unclosed, with style and cutaway state carried across. */
    private static byte[] frame(Random r, List<Integer> post, long[] listed, boolean forget, List<Integer> want) throws Exception {
        R.prePopulating();
        SpriteRenderState s = R.states.getPopulating();
        int n = 200 + r.nextInt(6000), id = 0;
        boolean in = false;
        for (int i = 0; i < n; i++) {
            if (r.nextInt(40) == 0) {
                if (in && !(forget && i > n / 2)) ModDrawLists.end();
                else if (!in) ModDrawLists.begin();
                if (!in && listed != null && ModDrawLists.active) listed[0]++;
                in = !in;
            }
            int op = want != null ? 0 : r.nextInt(12);
            switch (op) {
                case 1 -> R.setDefaultStyle(r.nextBoolean() ? AdditiveStyle.instance : TransparentStyle.instance);
                case 2 -> R.setUseVertColorsArray((byte) (1 + r.nextInt(3)), r.nextInt(), r.nextInt(), r.nextInt(), r.nextInt());
                case 3 -> R.clearUseVertColorsArray();
                case 4 -> { if (post != null) R.drawGeneric(new Drawer(id, post)); }
                case 5, 6, 7 -> R.render(null, r.nextInt(1900), r.nextInt(1000), 64, 128, r.nextFloat(), 1f, 1f, 1f, null);
                case 8 -> R.renderPoly(r.nextInt(900), 2, 3, 4, 5, 6, 7, 8, 1f, r.nextFloat(), 1f, 1f);
                case 9 -> R.glBlendFuncSeparate(1, 2, 3, r.nextInt(9));
                default -> {
                    R.glDepthFunc(id);
                    if (want != null) want.add(id);
                }
            }
            id++;
        }
        if (in && !forget) ModDrawLists.end();
        push();
        return FrameCapture.serialize("t", 0, 0, 1f, s, s.stateUi);
    }
}
