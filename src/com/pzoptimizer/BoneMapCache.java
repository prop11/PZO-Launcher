package com.pzoptimizer;

import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import zombie.core.skinnedmodel.model.SkinningBone;
import zombie.core.skinnedmodel.model.SkinningData;

/**
 * Bone maps between two skeletons, worked out once (JVM_BoneMapCache). Called from the rewritten
 * SkinTransformData.checkBoneMap (BoneMapCachePatch).
 *
 * A bone map only depends on the two skeletons: for each bone of the animated skeleton, its index in the item's
 * skeleton by name, or -1. The game never changes a skeleton while it's in use; it clears boneIndices when a mesh is
 * torn down and replaces the map while loading. So an entry remembers which boneIndices map it was built from and how
 * big it was, and is worked out again if either changed.
 *
 * fill writes into the caller's array exactly as stock does: the first numBones slots, reusing the array unless it's
 * too short. Called from the game thread and the bone workers, hence the concurrent map.
 */
public final class BoneMapCache {

    public static volatile boolean active = true;

    private static final int MAX_ENTRIES = 8192;
    private static final ConcurrentHashMap<Key, Entry> CACHE = new ConcurrentHashMap<>();

    private record Entry(HashMap<String, Integer> indices, int indexCount, int[] map) {}

    private static final class Key {
        final Object to, from;
        final int hash;

        Key(Object to, Object from) {
            this.to = to;
            this.from = from;
            this.hash = System.identityHashCode(to) * 31 + System.identityHashCode(from);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && k.to == to && k.from == from;
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private BoneMapCache() {}

    public static int[] fill(int[] current, Object skinnedToObj, Object animObj) {
        SkinningData skinnedTo = (SkinningData) skinnedToObj;
        SkinningData anim = (SkinningData) animObj;
        int numBones = anim.numBones();
        int[] map;
        if (active) {
            HashMap<String, Integer> indices = skinnedTo.boneIndices;
            Key key = new Key(skinnedTo, anim);
            Entry e = CACHE.get(key);
            if (e == null || e.indices != indices || e.indexCount != indices.size() || e.map.length != numBones) {
                e = new Entry(indices, indices.size(), compute(skinnedTo, anim, numBones));
                if (CACHE.size() >= MAX_ENTRIES) CACHE.clear();
                CACHE.put(key, e);
            }
            map = e.map;
        } else {
            map = compute(skinnedTo, anim, numBones);
        }
        if (current == null || current.length < numBones) current = new int[numBones];
        System.arraycopy(map, 0, current, 0, numBones);
        return current;
    }

    // The stock loop
    static int[] compute(SkinningData skinnedTo, SkinningData anim, int numBones) {
        int[] map = new int[numBones];
        for (int i = 0; i < numBones; i++) {
            SkinningBone bone = anim.getBoneAt(i);
            Integer index = skinnedTo.boneIndices.get(bone.name);
            map[i] = index == null ? -1 : index;
        }
        return map;
    }

    static int size() {
        return CACHE.size();
    }
}
