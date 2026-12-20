package com.pzoptimizer.pzoe;

import com.pzoptimizer.ZombieFramePaletteAccess;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Random;
import zombie.core.rendering.ShaderPropertyBlock;
import zombie.core.skinnedmodel.advancedanimation.AnimatedModel.AnimatedModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;

public final class ModelValuesCheck {
    static final String[] NAMES = {"PZOSnowModel", "PZOWetModel", "PZOSnowClip", "PZOModelPos", "PZOModelLook", "PZOEModelWaterline"};
    static Field named;
    static Method vec;
    static int bad;

    static void report(boolean ok, String what) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) bad++;
    }

    static void write(ModelInstanceRenderData d, boolean names, boolean[] on, float[] v) throws Exception {
        named.setBoolean(null, names);
        float[] pack = ModelSnow.packOf(d, true);
        for (int s = 0; s < NAMES.length; s++) {
            if (on[s]) vec.invoke(null, d, pack, s, NAMES[s], v[s * 4], v[s * 4 + 1], v[s * 4 + 2], v[s * 4 + 3]);
        }
    }

    static String show(ShaderPropertyBlock p) {
        StringBuilder s = new StringBuilder();
        for (String name : NAMES) {
            var q = p.GetParameter(name);
            s.append(q == null ? "-" : q.GetValue().toString()).append('|');
        }
        return s.toString();
    }

    public static void main(String[] args) throws Exception {
        named = ModelSnow.class.getDeclaredField("named");
        named.setAccessible(true);
        vec = ModelSnow.class.getDeclaredMethod("vec", AnimatedModelInstanceRenderData.class, float[].class, int.class,
            String.class, float.class, float.class, float.class, float.class);
        vec.setAccessible(true);
        Method wants = ModelSnow.class.getDeclaredMethod("wantsNames");
        wants.setAccessible(true);
        Field wanted = ModelSnow.class.getDeclaredField("wanted");
        wanted.setAccessible(true);
        wanted.setBoolean(null, true);
        boolean ahri = Pace.AHRI;
        zombie.core.Core.debug = false;
        report((boolean) wants.invoke(null) == !ahri, "Ahri " + (ahri ? "on keeps one copy" : "off still writes the names"));
        if (ahri) {
            zombie.core.Core.debug = true;
            var option = zombie.debug.DebugOptions.instance.zombieRenderInstanced;
            option.setValue(true);
            report((boolean) wants.invoke(null), "the game's debug zombie instancing gets the names");
            option.setValue(false);
            report(!(boolean) wants.invoke(null), "debug mode on its own keeps one copy");
            zombie.core.Core.debug = false;
        }

        Random r = new Random(11);
        int wrong = 0, leaked = 0;
        // Pooled records: the same two go through many frames, as in the game
        var old = new ModelInstanceRenderData();
        var once = new ModelInstanceRenderData();
        boolean[] members = new boolean[NAMES.length], on = new boolean[NAMES.length];
        for (int s = 0; s < NAMES.length; s++) members[s] = s != 2;
        for (var d : new ModelInstanceRenderData[] {old, once}) {
            for (int s = 0; s < NAMES.length; s++) if (members[s]) d.properties.SetVector4(NAMES[s], 0f, 0f, 0f, s == 0 ? 1f : 0f);
        }
        for (int frame = 0; frame < 20000; frame++) {
            float[] v = new float[24];
            for (int i = 0; i < 24; i++) v[i] = r.nextFloat() * 50f - 25f;
            for (int s = 0; s < NAMES.length; s++) on[s] = r.nextInt(5) != 0 && members[s];
            write(old, true, on, v);
            write(once, false, on, v);
            ModelSnow.instance(once, once.properties);
            if (!show(old.properties).equals(show(once.properties))) {
                if (wrong++ == 0) System.out.println("  " + show(old.properties) + "\n  " + show(once.properties));
            }
            boolean[] clip = new boolean[NAMES.length];
            clip[2] = true;
            write(once, false, clip, v);
            ModelSnow.instance(once, once.properties);
            if (once.properties.GetParameter(NAMES[2]) != null) leaked++;
        }
        report(wrong == 0, "instance slots match the named values over 20000 frames (" + wrong + " wrong)");
        report(leaked == 0, "a value the shader has no member for is not added (" + leaked + ")");

        // Layers: half the pairs equal, half off by one value or one feature, plus more lights and gore
        int merged = 0, kept = 0, different = 0;
        for (int t = 0; t < 20000; t++) {
            float[] v = new float[24];
            for (int i = 0; i < 24; i++) v[i] = r.nextInt(3);
            float[] w = v.clone();
            for (int s = 0; s < NAMES.length; s++) on[s] = r.nextInt(3) != 0;
            boolean[] on2 = on.clone();
            int kind = r.nextInt(4);
            if (kind == 1) w[r.nextInt(24)] += 1f;
            if (kind == 2) on2[r.nextInt(6)] ^= true;
            float[] gore = {1f, 2f}, gore2 = kind == 3 && r.nextBoolean() ? new float[] {1f, 3f} : gore.clone();
            var pair = new ModelInstanceRenderData[4];
            for (int i = 0; i < 4; i++) {
                pair[i] = new ModelInstanceRenderData();
                write(pair[i], i < 2, (i & 1) == 0 ? on : on2, (i & 1) == 0 ? v : w);
                pair[i].properties.SetFloatArray("PZOGoreData", (i & 1) == 0 ? gore : gore2);
            }
            boolean want = show(pair[0].properties).equals(show(pair[1].properties)) && java.util.Arrays.equals(gore, gore2);
            boolean a = ZombieFramePaletteAccess.same(pair[0], pair[1]), b = ZombieFramePaletteAccess.same(pair[2], pair[3]);
            if (a != want || b != want) different++;
            if (want) merged++;
            else kept++;
        }
        report(different == 0 && merged > 1000 && kept > 1000, "layers merge exactly when every value matches: " + merged
            + " merged, " + kept + " kept apart, " + different + " wrong");

        String slots = SlotCheck.run();
        report(slots == null, "one lookup per character gives every part the same values" + (slots == null ? "" : ": " + slots));

        // Only a rough idea of the saving: a warm loop over pooled records, not the game
        var pool = new ModelInstanceRenderData[4000];
        for (int i = 0; i < pool.length; i++) pool[i] = new ModelInstanceRenderData();
        java.util.Arrays.fill(on, true);
        float[] v = new float[24];
        for (int pass = 0; pass < 2; pass++) {
            for (boolean names : new boolean[] {true, false}) {
                long start = System.nanoTime();
                for (int k = 0; k < 100; k++) for (var d : pool) write(d, names, on, v);
                if (pass == 1) System.out.println("     " + (names ? "twice: " : "once:  ") + (System.nanoTime() - start) / (100 * pool.length) + " ns a model");
            }
        }
        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        System.exit(bad == 0 ? 0 : 1);
    }
}
