package com.pzoptimizer.pzoe;

import com.pzoptimizer.pzoe.gore.GoreCore;
import com.pzoptimizer.pzoe.gore.GoreState;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.lwjgl.util.vector.Matrix4f;
import zombie.characters.IsoZombie;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.skinnedmodel.model.SkinningData;

/** One lookup for a whole character against one per part: random snow, water, clip and gore, changing every round. */
final class SlotCheck {
    private static final String[] BONES = {"Bip01", "Bip01_Pelvis", "Bip01_Spine", "Bip01_Spine1", "Bip01_Neck", "Bip01_Head",
        "Bip01_L_UpperArm", "Bip01_L_Forearm", "Bip01_L_Hand", "Bip01_R_UpperArm", "Bip01_R_Forearm", "Bip01_R_Hand",
        "Bip01_L_Thigh", "Bip01_L_Calf", "Bip01_L_Foot", "Bip01_R_Thigh", "Bip01_R_Calf", "Bip01_R_Foot"};
    private static final int[] PARENT = {0, 0, 1, 2, 3, 4, 3, 6, 7, 3, 9, 10, 1, 12, 13, 1, 15, 16};

    static Field field(Class<?> c, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static SkinningData skeleton() {
        var index = new HashMap<String, Integer>();
        List<Integer> parents = new ArrayList<>();
        List<Matrix4f> offsets = new ArrayList<>();
        for (int i = 0; i < BONES.length; i++) {
            index.put(BONES[i], i);
            parents.add(PARENT[i]);
            var m = new Matrix4f();
            m.m03 = i * 0.03f;
            m.m13 = -0.5f - i * 0.04f;
            offsets.add(m);
        }
        return new SkinningData(new HashMap<>(), offsets, offsets, offsets, parents, index);
    }

    @SuppressWarnings("unchecked")
    static String run() throws Exception {
        var unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        for (String flag : new String[] {"wanted", "charsWanted", "wetWanted", "clipWanted", "waterlineWanted"}) {
            field(ModelSnow.class, flag).setBoolean(null, true);
        }
        field(GoreModel.class, "wanted").setBoolean(null, true);
        var state = (Map<Object, float[]>) field(ModelSnow.class, "state").get(null);
        var clip = (Map<Object, float[]>) field(ModelSnow.class, "clip").get(null);
        var water = (Map<Object, float[]>) field(ModelSnow.class, "waterlines").get(null);
        var built = (Map<Object, Object>) field(GoreModel.class, "built").get(null);

        SkinningData[] skins = {skeleton(), skeleton(), skeleton()};
        var zombies = new IsoZombie[4];
        var slots = new ModelSlotRenderData[4];
        var apart = new ModelInstanceRenderData[4][6];
        for (int i = 0; i < 4; i++) zombies[i] = (IsoZombie) unsafe.allocateInstance(IsoZombie.class);
        for (int i = 0; i < 4; i++) {
            slots[i] = (ModelSlotRenderData) unsafe.allocateInstance(ModelSlotRenderData.class);
            var parts = new ArrayList<ModelInstanceRenderData>();
            ModelInstance body = null;
            for (int p = 0; p < 6; p++) {
                var mi = (ModelInstance) unsafe.allocateInstance(ModelInstance.class);
                mi.model = (Model) unsafe.allocateInstance(Model.class);
                mi.model.isStatic = p == 5;
                mi.model.tag = p == 5 ? null : skins[p == 3 ? 1 : p % 3];
                if (p == 0) body = mi;
                else mi.parent = body;
                // The fourth part belongs to the next zombie, so the owner changes halfway and back
                mi.character = p == 3 && i == 2 ? zombies[3] : p == 0 || p == 4 ? zombies[i] : null;
                var data = new ModelInstanceRenderData();
                data.modelInstance = mi;
                parts.add(data);
                apart[i][p] = new ModelInstanceRenderData();
            }
            var list = field(ModelSlotRenderData.class, "modelData");
            unsafe.putObject(slots[i], unsafe.objectFieldOffset(list), list.getType().getConstructor().newInstance());
            slots[i].modelData.addAll(parts);
        }

        var r = new Random(5);
        int wrong = 0, compared = 0, gory = 0, snowy = 0;
        for (int round = 0; round < 4000; round++) {
            for (var z : zombies) {
                if (r.nextInt(6) == 0) {
                    state.remove(z);
                    clip.remove(z);
                    water.remove(z);
                } else {
                    state.put(z, new float[] {r.nextFloat(), r.nextFloat(), 0f, r.nextFloat(), 0f, 0f, 0f, 0f, 0f, 0f});
                    clip.put(z, new float[] {r.nextFloat()});
                    water.put(z, new float[] {r.nextFloat(), r.nextFloat(), r.nextFloat()});
                }
                if (r.nextInt(5) == 0) GoreState.put(z, null);
                else if (r.nextInt(3) == 0) {
                    GoreState g = GoreState.make(z);
                    g.wound(r.nextInt(17), 1 + r.nextInt(3), r.nextFloat(), r.nextFloat(), r.nextFloat());
                    // Settled, so the clock can't step between the two passes
                    Arrays.fill(g.openedAt, GoreCore.clock() - 1000f);
                    g.charred = r.nextFloat();
                    if (r.nextInt(4) == 0) g.cut = 1 << r.nextInt(9);
                    if (r.nextInt(6) == 0) g.detachedRoot = GoreState.ARM_L_LOW;
                    g.version++;
                }
            }
            boolean slotFirst = r.nextBoolean();
            built.clear();
            for (int pass = 0; pass < 2; pass++) {
                if ((pass == 0) == slotFirst) for (var slot : slots) ModelSnow.initSlot(slot);
                else for (int i = 0; i < 4; i++) for (int p = 0; p < 6; p++) ModelSnow.initModel(apart[i][p], slots[i].modelData.get(p).modelInstance);
                if (pass == 0) built.clear();
            }
            for (int i = 0; i < 4; i++) {
                for (int p = 0; p < 6; p++) {
                    var one = slots[i].modelData.get(p);
                    float[] gore = (float[]) one.properties.GetParameter("PZOGoreData").GetValue();
                    float[] goreApart = (float[]) apart[i][p].properties.GetParameter("PZOGoreData").GetValue();
                    float[] a = ModelSnow.packOf(one, true), b = ModelSnow.packOf(apart[i][p], true);
                    compared++;
                    for (float v : gore) if (v != 0f) { gory++; break; }
                    if (a[ModelSnow.P_SNOW * 4] != 0f && a[ModelSnow.P_WATER * 4] != 0f && a[ModelSnow.P_CLIP * 4] != 0f) snowy++;
                    if (!Arrays.equals(gore, goreApart) || !Arrays.equals(a, b)) wrong++;
                }
            }
        }
        return wrong == 0 && gory > 10000 && snowy > 10000 ? null : wrong + " of " + compared + " parts differ, " + gory + " with gore, " + snowy + " with snow";
    }
}
