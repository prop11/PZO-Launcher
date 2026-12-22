package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.animals.IsoAnimal;
import zombie.iso.IsoMovingObject;

/** Reuses the cell's ordered candidate membership. Vanilla still reads live positions and decides what to spot. */
public final class AnimalLosIndex {
    // Build 42.23.0-RC2 (a394c913e1). A changed updateLOS can observe more than these candidate types.
    private static final String STOCK_ANIMAL_CLASS = "939135bc5c4a44b42d41ee1d7ea84707bd9cb47ea10904b32a6441478bcdebc8";
    private static final ThreadLocal<Snapshot> snapshots = ThreadLocal.withInitial(Snapshot::new);
    private static VarHandle map;
    private static VarHandle revision;

    private AnimalLosIndex() {}

    static boolean supports(byte[] bytes) {
        try {
            return STOCK_ANIMAL_CLASS.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (NoSuchAlgorithmException unavailable) {
            return false;
        }
    }

    public static void worldClosed() {
        snapshots.remove();
        AhriSimPrep.clearCaches();
    }

    static boolean patchCell(ClassNode node) {
        var dispose = AsmSupport.findMethod(node, "Dispose", "()V");
        if (dispose == null) return false;
        dispose.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AnimalLosIndex",
            "worldClosed", "()V", false));
        return true;
    }

    static void initialize(Instrumentation instrumentation) {
        try {
            instrumentation.redefineModule(HashSet.class.getModule(), Set.of(), Map.of(),
                Map.of("java.util", Set.of(AnimalLosIndex.class.getModule())), Set.of(), Map.of());
            var lookup = MethodHandles.lookup();
            map = MethodHandles.privateLookupIn(HashSet.class, lookup).findVarHandle(HashSet.class, "map", HashMap.class);
            revision = MethodHandles.privateLookupIn(HashMap.class, lookup).findVarHandle(HashMap.class, "modCount", int.class);
        } catch (RuntimeException | ReflectiveOperationException unavailable) {
            PZOLogger.warn("[Animal LOS index] HashSet revision unavailable: " + unavailable);
        }
    }

    static int hashSetModCount(Set<?> objects) {
        if (revision == null || objects == null || objects.getClass() != HashSet.class) return Integer.MIN_VALUE;
        return (int) revision.get(map.get(objects));
    }

    public static Iterator<IsoMovingObject> candidates(Set<IsoMovingObject> objects, IsoAnimal animal) {
        if (revision == null || objects.getClass() != HashSet.class) return objects.iterator();
        Snapshot snapshot = snapshots.get();
        int version = (int) revision.get(map.get(objects));
        if (snapshot.source != objects || snapshot.version != version) {
            snapshot = new Snapshot(objects, version);
            snapshots.set(snapshot);
        }
        return snapshot.iterator(animal);
    }

    private static final class Snapshot {
        final ArrayList<IsoMovingObject> actors = new ArrayList<>();
        final java.util.IdentityHashMap<IsoAnimal, Integer> animals = new java.util.IdentityHashMap<>();
        final Set<IsoMovingObject> source;
        final int version;

        Snapshot() {
            this(Set.of(), 0);
        }

        Snapshot(Set<IsoMovingObject> source, int version) {
            this.source = source;
            this.version = version;
            // Keep the stock iteration order, including the position of the observer.
            for (IsoMovingObject object : source) {
                if (object instanceof IsoAnimal observer) {
                    animals.put(observer, actors.size());
                } else if (object == null || object instanceof IsoZombie || object instanceof IsoPlayer) {
                    actors.add(object);
                }
            }
        }

        Iterator<IsoMovingObject> iterator(IsoAnimal animal) {
            int observer = animals.getOrDefault(animal, -1);
            return new Iterator<>() {
                private int index;
                private boolean returnedObserver;

                @Override public boolean hasNext() {
                    return index < actors.size() || (!returnedObserver && index == observer);
                }

                @Override public IsoMovingObject next() {
                    if (!returnedObserver && index == observer) {
                        returnedObserver = true;
                        return animal;
                    }
                    if (index == actors.size()) throw new NoSuchElementException();
                    return actors.get(index++);
                }
            };
        }
    }

    static boolean patch(ClassNode node) {
        var method = AsmSupport.findMethod(node, "updateLOS", "()V");
        if (method == null) return false;
        MethodInsnNode iterator = null;
        for (var instruction : method.instructions) {
            if (!(instruction instanceof MethodInsnNode call) || !call.owner.equals("zombie/iso/IsoCell")
                    || !call.name.equals("getObjectList") || !call.desc.equals("()Ljava/util/Set;")) continue;
            var next = instruction.getNext();
            while (next != null && next.getOpcode() < 0) next = next.getNext();
            if (iterator != null || !(next instanceof MethodInsnNode candidate)
                    || !candidate.owner.equals("java/util/Set") || !candidate.name.equals("iterator")
                    || !candidate.desc.equals("()Ljava/util/Iterator;")) return false;
            iterator = candidate;
        }
        if (iterator == null) return false;
        method.instructions.insertBefore(iterator, new VarInsnNode(Opcodes.ALOAD, 0));
        method.instructions.set(iterator, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/AnimalLosIndex",
            "candidates", "(Ljava/util/Set;Lzombie/characters/animals/IsoAnimal;)Ljava/util/Iterator;", false));
        return true;
    }
}
