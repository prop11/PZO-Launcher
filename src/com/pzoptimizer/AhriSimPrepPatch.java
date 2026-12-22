package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;

/**
 * Hooks simulation passes for AhriSimPrep (Ahri Game Step 4) on pinned Build 42.23 bytecode:
 * - MovingObjectUpdateSchedulerUpdateBucket.update(int) -> crowd separation edge pre-warm
 * - IsoCell.updateZombieVocals() + SoundManager.isListenerInRange(FFF) -> parallel zombie vocal range scan
 * - IsoCell.ProcessObjects(Iterator) -> HashSet.modCount-indexed animal vocal loop
 * - IsoGameCharacter.getNearVehicle() -> fast zero/single-vehicle filter with exact stock tie-break
 * - IsoGridSquare.getFarmingPlant() -> cached farming system + O(1) empty fast path
 * - IsoDeadBody.updateBodies() -> parallel human-corpse rot/removal filter with ordered apply
 */
final class AhriSimPrepPatch {
    static final String BUCKET = "zombie/MovingObjectUpdateSchedulerUpdateBucket";
    static final String CELL = "zombie/iso/IsoCell";
    static final String SOUND = "zombie/SoundManager";
    static final String CHARACTER = "zombie/characters/IsoGameCharacter";
    static final String SQUARE = "zombie/iso/IsoGridSquare";
    static final String DEAD_BODY = "zombie/iso/objects/IsoDeadBody";
    private static final String PREP = "com/pzoptimizer/AhriSimPrep";

    static final String BUCKET_UPDATE_PIN = "10e7aab1a323045ca1307b3f87ab2217f10532cbc7546016d0d3b217a2a77d6b";
    static final String VOCALS_PIN = "a84ba25581f53b727818383a6a8aa2ad3cacb55a67236afa8bf93539d5906883";
    static final String RANGE_PIN = "c11240df93aa7af28684d8c0eb70dba1be03752866ddbeb202d8b57afac45cf5";
    static final String PROCESS_OBJECTS_PIN = "880d7bb94870e2b3a0440ac6c4f7bf53c47a49ef90e0ebbda7a68398cc51decb";
    static final String NEAR_VEHICLE_PIN = "c893e89110fe8796910093a41cd53236c07899595a175db531919735a74b1aa4";
    static final String FARMING_PLANT_PIN = "fc16ee2f625d4aa780c92346931b3a44b18439cc2e1a1b7e373cfb04f6ee760c";
    static final String UPDATE_BODIES_PIN = "e1c059f72f61689caf1185188aa3eff906f3ad8bd0519619db55138edb120a2d";

    static volatile boolean rangeHooked;

    private AhriSimPrepPatch() {}

    static byte[] transformBucket(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!BUCKET_UPDATE_PIN.equals(DrawPlanPatch.digest(node, "update(I)V"))) {
            PZOLogger.info("[Ahri] Crowd edge pre-warm not installed: MovingObjectUpdateSchedulerUpdateBucket differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri crowd edge pre-warm", AhriSimPrepPatch::patchBucket);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched MovingObjectUpdateSchedulerUpdateBucket: parallel crowd edge pre-warm (Ahri)");
        }
        return patched;
    }

    static boolean patchBucket(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "update", "(I)V");
        if (m == null) return false;
        var head = new InsnList();
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new VarInsnNode(Opcodes.ILOAD, 1));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "prewarmCrowdEdges",
            "(L" + BUCKET + ";I)V", false));
        m.instructions.insert(head);
        return true;
    }

    static byte[] transformCell(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        boolean vocalsOk = VOCALS_PIN.equals(DrawPlanPatch.digest(node, "updateZombieVocals()V"));
        boolean animalsOk = PROCESS_OBJECTS_PIN.equals(DrawPlanPatch.digest(node, "ProcessObjects(Ljava/util/Iterator;)V"));
        if (!vocalsOk || !animalsOk) {
            PZOLogger.info("[Ahri] IsoCell simulation hooks not installed: methods differ from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri IsoCell vocals", cn -> patchCell(cn) & patchCellAnimals(cn));
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched IsoCell: parallel zombie vocal scan + indexed animal vocal pass (Ahri)");
        }
        return patched;
    }

    static boolean patchCell(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "updateZombieVocals", "()V");
        if (m == null) return false;
        var fallback = new LabelNode();
        var head = new InsnList();
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "updateZombieVocals",
            "(L" + CELL + ";)Z", false));
        head.add(new JumpInsnNode(Opcodes.IFEQ, fallback));
        head.add(new InsnNode(Opcodes.RETURN));
        head.add(fallback);
        m.instructions.insert(head);
        return true;
    }

    static boolean patchCellAnimals(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "ProcessObjects", "(Ljava/util/Iterator;)V");
        if (m == null) return false;
        AbstractInsnNode afterUpdate = null;
        AbstractInsnNode beforeProfile = null;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode call) {
                if (afterUpdate == null
                        && call.owner.equals("zombie/MovingObjectUpdateScheduler")
                        && call.name.equals("update") && call.desc.equals("()V")) {
                    afterUpdate = call;
                } else if (afterUpdate != null && beforeProfile == null
                        && call.owner.equals("zombie/GameProfiler")
                        && call.name.equals("getInstance") && call.desc.equals("()Lzombie/GameProfiler;")) {
                    beforeProfile = call;
                    break;
                }
            }
        }
        if (afterUpdate == null || beforeProfile == null) return false;

        AbstractInsnNode cursor = afterUpdate.getNext();
        while (cursor != null && cursor != beforeProfile) {
            AbstractInsnNode next = cursor.getNext();
            if (!(cursor instanceof LineNumberNode)) {
                m.instructions.remove(cursor);
            }
            cursor = next;
        }
        var call = new InsnList();
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "updateAnimalVocals",
            "(L" + CELL + ";)V", false));
        m.instructions.insert(afterUpdate, call);
        return true;
    }

    static byte[] transformSound(byte[] stock, ClassLoader loader) {
        rangeHooked = false;
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!RANGE_PIN.equals(DrawPlanPatch.digest(node, "isListenerInRange(FFF)Z"))) {
            PZOLogger.info("[Ahri] Parallel zombie vocal range not installed: SoundManager differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(stock, loader, "Ahri zombie vocal range", AhriSimPrepPatch::patchSound);
        rangeHooked = patched != null;
        return patched;
    }

    static boolean patchSound(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "isListenerInRange", "(FFF)Z");
        if (m == null) return false;
        var fallback = new LabelNode();
        var head = new InsnList();
        head.add(new VarInsnNode(Opcodes.FLOAD, 1));
        head.add(new VarInsnNode(Opcodes.FLOAD, 2));
        head.add(new VarInsnNode(Opcodes.FLOAD, 3));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "cachedListenerRange", "(FFF)I", false));
        head.add(new InsnNode(Opcodes.DUP));
        head.add(new JumpInsnNode(Opcodes.IFLT, fallback));
        head.add(new InsnNode(Opcodes.IRETURN));
        head.add(fallback);
        head.add(new InsnNode(Opcodes.POP));
        m.instructions.insert(head);
        return true;
    }

    static byte[] transformCharacter(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!NEAR_VEHICLE_PIN.equals(DrawPlanPatch.digest(node, "getNearVehicle()Lzombie/vehicles/BaseVehicle;"))) {
            PZOLogger.info("[Ahri] Near-vehicle fast path not installed: IsoGameCharacter differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri near-vehicle fast path", AhriSimPrepPatch::patchCharacter);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched IsoGameCharacter.getNearVehicle: zero/single-vehicle fast filter (Ahri)");
        }
        return patched;
    }

    static boolean patchCharacter(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getNearVehicle", "()Lzombie/vehicles/BaseVehicle;");
        if (m == null) return false;
        var fallback = new LabelNode();
        var head = new InsnList();
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "getNearVehicleFast",
            "(L" + CHARACTER + ";)Ljava/lang/Object;", false));
        head.add(new InsnNode(Opcodes.DUP));
        head.add(new FieldInsnNode(Opcodes.GETSTATIC, PREP, "FALLBACK", "Ljava/lang/Object;"));
        head.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, fallback));
        head.add(new TypeInsnNode(Opcodes.CHECKCAST, "zombie/vehicles/BaseVehicle"));
        head.add(new InsnNode(Opcodes.ARETURN));
        head.add(fallback);
        head.add(new InsnNode(Opcodes.POP));
        m.instructions.insert(head);
        return true;
    }

    static byte[] transformSquare(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!FARMING_PLANT_PIN.equals(DrawPlanPatch.digest(node, "getFarmingPlant()Lzombie/globalObjects/GlobalObject;"))) {
            PZOLogger.info("[Ahri] Farming plant fast path not installed: IsoGridSquare differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri farming plant fast path", AhriSimPrepPatch::patchSquare);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched IsoGridSquare.getFarmingPlant: cached farming system fast filter (Ahri)");
        }
        return patched;
    }

    static boolean patchSquare(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "getFarmingPlant", "()Lzombie/globalObjects/GlobalObject;");
        if (m == null) return false;
        var fallback = new LabelNode();
        var head = new InsnList();
        head.add(new VarInsnNode(Opcodes.ALOAD, 0));
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "getFarmingPlantFast",
            "(L" + SQUARE + ";)Ljava/lang/Object;", false));
        head.add(new InsnNode(Opcodes.DUP));
        head.add(new FieldInsnNode(Opcodes.GETSTATIC, PREP, "FALLBACK", "Ljava/lang/Object;"));
        head.add(new JumpInsnNode(Opcodes.IF_ACMPEQ, fallback));
        head.add(new TypeInsnNode(Opcodes.CHECKCAST, "zombie/globalObjects/GlobalObject"));
        head.add(new InsnNode(Opcodes.ARETURN));
        head.add(fallback);
        head.add(new InsnNode(Opcodes.POP));
        m.instructions.insert(head);
        return true;
    }

    static byte[] transformDeadBody(byte[] stock, byte[] current, ClassLoader loader) {
        var node = new ClassNode();
        new ClassReader(stock).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (!UPDATE_BODIES_PIN.equals(DrawPlanPatch.digest(node, "updateBodies()V"))) {
            PZOLogger.info("[Ahri] Parallel dead-body filter not installed: IsoDeadBody differs from the supported build");
            return null;
        }
        byte[] patched = AsmSupport.transform(current != null ? current : stock, loader,
            "Ahri parallel dead-body filter", AhriSimPrepPatch::patchDeadBody);
        if (patched != null) {
            PZOLogger.success("[PZO Agent] ASM-patched IsoDeadBody.updateBodies: parallel human-corpse rot/removal filter (Ahri)");
        }
        return patched;
    }

    static boolean patchDeadBody(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "updateBodies", "()V");
        if (m == null) return false;
        var fallback = new LabelNode();
        var head = new InsnList();
        head.add(new MethodInsnNode(Opcodes.INVOKESTATIC, PREP, "updateDeadBodies", "()Z", false));
        head.add(new JumpInsnNode(Opcodes.IFEQ, fallback));
        head.add(new InsnNode(Opcodes.RETURN));
        head.add(fallback);
        m.instructions.insert(head);
        return true;
    }
}
