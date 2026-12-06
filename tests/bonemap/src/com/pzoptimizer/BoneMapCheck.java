package com.pzoptimizer;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import org.lwjgl.util.vector.Matrix4f;
import zombie.core.skinnedmodel.model.SkeletonBone;
import zombie.core.skinnedmodel.model.SkinningData;

/**
 * The rewritten checkBoneMap leaves boneMap exactly as the stock loop would: across skeleton swaps (what the pool
 * shuffle does), items that only have some of the bones, a boneIndices map cleared at teardown or replaced while
 * loading, a longer array kept from before, and with the cache switched off.
 */
public final class BoneMapCheck {

    static Class<?> dataClass;
    static Constructor<?> make;
    static Method setSkinnedTo, checkBoneMap;
    static Field boneMap, animPlayerSkinningData;

    public static void main(String[] args) throws Exception {
        int bad = 0;
        boolean ok = BoneMapAgent.failure == null && BoneMapAgent.patched;
        System.out.println((ok ? "ok   " : "FAIL ") + "SkinTransformData.checkBoneMap patched and verified"
            + (BoneMapAgent.failure == null ? "" : " (" + BoneMapAgent.failure + ")"));
        if (!ok) bad++;

        dataClass = Class.forName("zombie.core.skinnedmodel.animation.AnimationPlayer$SkinTransformData");
        make = dataClass.getDeclaredConstructor();
        make.setAccessible(true);
        setSkinnedTo = dataClass.getMethod("setSkinnedTo", SkinningData.class);
        checkBoneMap = dataClass.getMethod("checkBoneMap", SkinningData.class);
        setSkinnedTo.setAccessible(true);
        checkBoneMap.setAccessible(true);
        boneMap = dataClass.getDeclaredField("boneMap");
        boneMap.setAccessible(true);
        animPlayerSkinningData = dataClass.getDeclaredField("animPlayerSkinningData");
        animPlayerSkinningData.setAccessible(true);

        SkeletonBone[] all = SkeletonBone.values();
        List<String> names = new ArrayList<>();
        for (SkeletonBone b : all) if (b != SkeletonBone.None) names.add(b.name());
        Random r = new Random(11);

        // Animated skeletons: the full one, and a few shuffled/partial ones
        List<SkinningData> anims = new ArrayList<>();
        anims.add(skeleton(names));
        for (int i = 0; i < 3; i++) {
            List<String> s = new ArrayList<>(names);
            Collections.shuffle(s, r);
            anims.add(skeleton(s.subList(0, s.size() - r.nextInt(10))));
        }
        // Item skeletons (clothing): subsets in other orders
        List<SkinningData> items = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            List<String> s = new ArrayList<>(names);
            Collections.shuffle(s, r);
            items.add(skeleton(s.subList(0, 10 + r.nextInt(s.size() - 10))));
        }

        long checks = 0, wrong = 0;
        List<Object> pool = new ArrayList<>();
        for (int i = 0; i < 12; i++) pool.add(make.newInstance());
        for (int step = 0; step < 20000; step++) {
            Object d = pool.get(r.nextInt(pool.size()));
            SkinningData item = items.get(r.nextInt(items.size()));
            SkinningData anim = anims.get(r.nextInt(anims.size()));
            BoneMapCache.active = r.nextInt(25) != 0;
            switch (r.nextInt(200)) {
                case 0 -> {
                    // Teardown clears a skeleton's names
                    item.boneIndices.clear();
                }
                case 1 -> {
                    // Loading replaces the map
                    HashMap<String, Integer> m = new HashMap<>(item.boneIndices);
                    if (!m.isEmpty()) m.remove(m.keySet().iterator().next());
                    item.boneIndices = m;
                }
                case 2 -> boneMap.set(d, new int[200]);
                default -> {}
            }
            setSkinnedTo.invoke(d, item);
            int[] before = (int[]) boneMap.get(d);
            int[] beforeCopy = before == null ? null : before.clone();
            boolean willRun = animPlayerSkinningData.get(d) != anim;
            checkBoneMap.invoke(d, anim);
            int[] after = (int[]) boneMap.get(d);
            int[] want = expected(beforeCopy, item, anim, willRun);
            checks++;
            if (!Arrays.equals(after, want) || (willRun && before != null && before.length >= anim.numBones() && after != before)) {
                wrong++;
                if (wrong <= 3) System.out.println("  step " + step + ": got " + Arrays.toString(after) + " want " + Arrays.toString(want));
            }
        }
        BoneMapCache.active = true;
        System.out.println((wrong == 0 ? "ok   " : "FAIL ") + checks + " checkBoneMap calls, " + wrong + " different from the stock loop"
            + " (cache entries " + BoneMapCache.size() + ")");
        if (wrong != 0) bad++;

        System.out.println(bad == 0 ? "PASS" : bad + " failed");
        System.exit(bad == 0 ? 0 : 1);
    }

    // Stock: rebuild only when the animated skeleton changed; reuse the array unless it's too short
    static int[] expected(int[] before, SkinningData item, SkinningData anim, boolean runs) {
        if (!runs) return before;
        int n = anim.numBones();
        int[] map = before == null || before.length < n ? new int[n] : before.clone();
        for (int i = 0; i < n; i++) {
            Integer idx = item.boneIndices.get(anim.getBoneAt(i).name);
            map[i] = idx == null ? -1 : idx;
        }
        return map;
    }

    static SkinningData skeleton(List<String> bones) {
        List<Matrix4f> mats = new ArrayList<>();
        List<Integer> parents = new ArrayList<>();
        HashMap<String, Integer> indices = new HashMap<>();
        for (int i = 0; i < bones.size(); i++) {
            mats.add(new Matrix4f());
            parents.add(i == 0 ? -1 : i - 1);
            indices.put(bones.get(i), i);
        }
        return new SkinningData(new HashMap<>(), mats, new ArrayList<>(mats), new ArrayList<>(mats), parents, indices);
    }
}
