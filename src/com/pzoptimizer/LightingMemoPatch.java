package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class LightingMemoPatch {
    static final String JNI = "zombie/iso/LightingJNI";
    static final String RECORD = JNI + "$JNILighting";
    static final String PLAYER = "zombie/characters/IsoPlayer";
    static final String WORLD = "zombie/iso/IsoWorld";
    private static final String SQUARE = "zombie/iso/IsoGridSquare";
    private static final String SIGHT = "com/pzoptimizer/SightMemo";
    private static final String LIGHT = "com/pzoptimizer/LightMemo";
    private static final String BATCH = "com/pzoptimizer/PlayerSightBatch";
    private static final String CHUNK = "Lzombie/iso/IsoChunk;";
    private static final String VISION = "(IIIZZ)Lzombie/iso/LosUtil$TestResults;";
    private static final String ASK = "(I)Z";
    private static final String SQUARE_ARG = "L" + SQUARE + ";";
    private static final String ITERATOR = "Ljava/util/Iterator;";
    private static final String JNI_PIN = "6a839218bc04838a6f7d91ae589b52b000c9215d84720049badd8777b258cb43";
    private static final String RECORD_PIN = "1eef716fa0498a8454b761f0da8a9e999e4661ebe030b5b8b8f0fbb80ef87a6c";
    private static final String SQUARE_PIN = "18df2aee0b4ddadc394acd6ff2e6ed036210d1c671531312282c1b0154fa2ad7";
    static volatile boolean countersArmed, resetsArmed;

    private LightingMemoPatch() {}

    static byte[] lighting(byte[] stock, byte[] current, ClassLoader loader) {
        if (!pin(JNI, stock, JNI_PIN) || !squarePin(loader)) return null;
        byte[] light = null;
        if (LaunchOptimization.LIGHT_MEMO.enabled()) {
            light = AsmSupport.transform(current, loader, "chunk lighting vision memo", LightingMemoPatch::patchLight);
        }
        if (!LaunchOptimization.SIGHT_MEMO.enabled()) return light;
        byte[] sight = AsmSupport.transform(light == null ? current : light, loader,
            "lighting visibility counter generation", LightingMemoPatch::patchCounters);
        countersArmed = sight != null;
        return sight == null ? light : sight;
    }

    static byte[] reset(byte[] stock, byte[] current, ClassLoader loader) {
        if (!LaunchOptimization.SIGHT_MEMO.enabled() || !pin(RECORD, stock, RECORD_PIN)) return null;
        byte[] patched = AsmSupport.transform(current, loader, "lighting visibility reset generation", LightingMemoPatch::patchReset);
        resetsArmed = patched != null;
        return patched;
    }

    static byte[] sites(String owner, byte[] stock, byte[] current, ClassLoader loader) {
        if (!LaunchOptimization.SIGHT_MEMO.enabled()) return null;
        boolean player = owner.equals(PLAYER);
        String name = player ? "updateLOS" : "sceneCullZombies";
        String expected = player ? "8dc337db2305c6ac0e3627396102c5ccc6e3e7026eac104939c426484b222ce3"
            : "a7b4bca45cdfdc512c91a819ec2fea8c4dd31304581684b7a0f45a00a58c0194";
        var original = new ClassNode();
        new ClassReader(stock).accept(original, ClassReader.SKIP_DEBUG);
        if (!expected.equals(DrawPlanPatch.digest(original, name + "()V"))) {
            PZOLogger.warn("[SightMemo] Method pin mismatch for " + owner + "." + name);
            return null;
        }
        return AsmSupport.transform(current, loader, "visibility memo at " + name,
            node -> patchSites(AsmSupport.findMethod(node, name, "()V"), player ? 0 : 1));
    }

    private static boolean patchLight(ClassNode node) {
        var method = AsmSupport.findMethod(node, "updateChunk", "(I" + CHUNK + ")V");
        if (method == null || (method.access & Opcodes.ACC_STATIC) == 0) return false;
        if (AsmSupport.redirectCalls(method, SQUARE, "testVisionAdjacent", VISION, LIGHT, "vision",
                "(" + SQUARE_ARG + VISION.substring(1)) != 3) return false;
        var head = new InsnList();
        head.add(new VarInsnNode(Opcodes.ALOAD, 1));
        head.add(call(LIGHT, "begin", "(" + CHUNK + ")V"));
        method.instructions.insert(head);
        return true;
    }

    private static boolean patchCounters(ClassNode node) {
        return patchCounterStore(AsmSupport.findMethod(node, "init", "()V"), false)
            && patchCounterStore(AsmSupport.findMethod(node, "stop", "()V"), false)
            && patchCounterStore(AsmSupport.findMethod(node, "update", "()V"), true);
    }

    private static boolean patchCounterStore(MethodNode method, boolean fromNative) {
        if (method == null) return false;
        AbstractInsnNode match = null;
        for (var i : method.instructions.toArray()) {
            if (!(i instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.GETSTATIC
                    || !field.owner.equals(JNI) || !field.name.equals("updateCounter") || !field.desc.equals("[I")) continue;
            var index = next(i);
            if (!(index instanceof VarInsnNode player) || player.getOpcode() != Opcodes.ILOAD) continue;
            var value = next(index);
            if (fromNative) {
                if (!(value instanceof VarInsnNode arg) || arg.getOpcode() != Opcodes.ILOAD || arg.var != player.var) continue;
                value = next(value);
                if (!(value instanceof MethodInsnNode nativeCall) || nativeCall.getOpcode() != Opcodes.INVOKESTATIC
                        || !nativeCall.owner.equals(JNI) || !nativeCall.name.equals("stateUpdateCounter")
                        || !nativeCall.desc.equals("(I)I")) continue;
            } else if (value == null || value.getOpcode() != Opcodes.ICONST_M1) continue;
            var store = next(value);
            if (store == null || store.getOpcode() != Opcodes.IASTORE) continue;
            if (match != null) return false;
            match = store;
        }
        if (match == null) return false;
        method.instructions.set(match, call(SIGHT, "storeCounter", "([III)V"));
        return true;
    }

    private static boolean patchReset(ClassNode node) {
        var method = AsmSupport.findMethod(node, "reset", "()V");
        if (method == null) return false;
        int count = 0;
        for (var i : method.instructions.toArray()) {
            if (i.getOpcode() != Opcodes.RETURN) continue;
            method.instructions.insertBefore(i, call(SIGHT, "invalidate", "()V"));
            count++;
        }
        method.instructions.insert(call(SIGHT, "invalidate", "()V"));
        return count == 1;
    }

    private static boolean patchSites(MethodNode method, int group) {
        if (method == null) return false;
        int count = 0;
        for (var instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode read)) continue;
            boolean batch = read.owner.equals(BATCH) && read.desc.equals("(" + SQUARE_ARG + "I" + ITERATOR + ")Z");
            boolean stock = read.owner.equals(SQUARE) && read.desc.equals(ASK);
            if (!batch && !stock) continue;
            boolean can = read.name.equals(batch ? "canSee" : "isCanSee");
            if (!can && !read.name.equals(batch ? "couldSee" : "isCouldSee")) continue;
            String helper = can ? "can" : "could";
            if (batch) helper += "AfterBatch";
            method.instructions.insertBefore(read, new InsnNode(Opcodes.ICONST_0 + 2 * group + (can ? 1 : 0)));
            method.instructions.set(read, call(SIGHT, helper, "(" + SQUARE_ARG + "I" + (batch ? ITERATOR : "") + "I)Z"));
            count++;
        }
        if (count != (group == 0 ? 2 : 1)) return false;
        var head = new InsnList();
        head.add(new InsnNode(Opcodes.ICONST_0 + group));
        head.add(call(SIGHT, "begin", "(I)V"));
        method.instructions.insert(head);
        return true;
    }

    private static AbstractInsnNode next(AbstractInsnNode instruction) {
        var i = instruction.getNext();
        while (i != null && i.getOpcode() < 0) i = i.getNext();
        return i;
    }

    private static MethodInsnNode call(String owner, String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, desc, false);
    }

    private static boolean squarePin(ClassLoader loader) {
        try (var input = loader.getResourceAsStream(SQUARE + ".class")) {
            return input != null && pin(SQUARE, input.readAllBytes(), SQUARE_PIN);
        } catch (IOException failure) {
            PZOLogger.warn("[LightingMemo] Unable to verify IsoGridSquare: " + failure);
            return false;
        }
    }

    private static boolean pin(String owner, byte[] bytes, String expected) {
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (expected.equals(hash)) return true;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        PZOLogger.warn("[LightingMemo] Stock class pin mismatch for " + owner);
        return false;
    }
}
