package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.LdcInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.TryCatchBlockNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;

final class ChunkStagePatch implements Opcodes {
    static final boolean ENABLED = Boolean.getBoolean("pzo.chunkStageJfr");
    private static final String EVENT = "com/pzoptimizer/ChunkStageEvent";
    private static final String CHUNK = "zombie/iso/IsoChunk";
    private static final String BUFFER = "Ljava/nio/ByteBuffer;";

    private enum Coordinates { NONE, STATIC_ARGUMENTS, INSTANCE_ARGUMENTS, REQUEST_ARGUMENTS, CHUNK_FIELDS }

    private ChunkStagePatch() {}

    static boolean patchStreamer(ClassNode node) {
        boolean changed = time(node, "decompress", "(" + BUFFER + ")" + BUFFER, "network-inflate", Coordinates.NONE);
        changed |= time(node, "addJob", "(L" + CHUNK + ";IIZ)V", "request", Coordinates.REQUEST_ARGUMENTS);
        return changed;
    }

    static boolean patchChunk(ClassNode node) {
        if (node.fields.stream().noneMatch(f -> f.name.equals("wx") && f.desc.equals("I") && (f.access & ACC_STATIC) == 0)
                || node.fields.stream().noneMatch(f -> f.name.equals("wy") && f.desc.equals("I") && (f.access & ACC_STATIC) == 0)) {
            return false;
        }
        boolean changed = time(node, "SafeRead", "(II" + BUFFER + ")" + BUFFER, "disk-read", Coordinates.STATIC_ARGUMENTS);
        changed |= time(node, "LoadChunk", "(II" + BUFFER + ")Z", "load", Coordinates.INSTANCE_ARGUMENTS);
        changed |= time(node, "LoadFromDiskOrBufferInternal", "(" + BUFFER + ")V", "materialize", Coordinates.CHUNK_FIELDS);
        changed |= time(node, "LoadBrandNew", "(II)Z", "generate", Coordinates.INSTANCE_ARGUMENTS);
        changed |= time(node, "loadInWorldStreamerThread", "()V", "streamer-prep", Coordinates.CHUNK_FIELDS);
        changed |= time(node, "doLoadGridsquare", "()V", "attach", Coordinates.CHUNK_FIELDS);
        changed |= time(node, "Save", "(" + BUFFER + "Ljava/util/zip/CRC32;Z)" + BUFFER, "serialize", Coordinates.CHUNK_FIELDS);
        changed |= time(node, "SafeWrite", "(II" + BUFFER + ")V", "disk-write", Coordinates.STATIC_ARGUMENTS);
        return changed;
    }

    private static boolean time(ClassNode node, String methodName, String desc, String stage, Coordinates coordinates) {
        MethodNode method = AsmSupport.findMethod(node, methodName, desc);
        if (method == null || method.instructions.size() == 0) return false;
        int event = method.maxLocals++;
        LabelNode start = new LabelNode();
        LabelNode finish = new LabelNode();
        LabelNode failed = new LabelNode();
        AbstractInsnNode[] body = method.instructions.toArray();
        InsnList entry = new InsnList();
        entry.add(new LdcInsnNode(stage));
        entry.add(new InsnNode(coordinates == Coordinates.NONE ? ICONST_0 : ICONST_1));
        switch (coordinates) {
            case NONE -> {
                entry.add(new InsnNode(ICONST_0));
                entry.add(new InsnNode(ICONST_0));
            }
            case STATIC_ARGUMENTS, INSTANCE_ARGUMENTS, REQUEST_ARGUMENTS -> {
                int xSlot = switch (coordinates) {
                    case STATIC_ARGUMENTS -> 0;
                    case INSTANCE_ARGUMENTS -> 1;
                    case REQUEST_ARGUMENTS -> 2;
                    default -> throw new IllegalArgumentException();
                };
                entry.add(new VarInsnNode(ILOAD, xSlot));
                entry.add(new VarInsnNode(ILOAD, xSlot + 1));
            }
            case CHUNK_FIELDS -> {
                entry.add(new VarInsnNode(ALOAD, 0));
                entry.add(new FieldInsnNode(GETFIELD, CHUNK, "wx", "I"));
                entry.add(new VarInsnNode(ALOAD, 0));
                entry.add(new FieldInsnNode(GETFIELD, CHUNK, "wy", "I"));
            }
        }
        entry.add(new MethodInsnNode(INVOKESTATIC, EVENT, "start", "(Ljava/lang/String;ZII)L" + EVENT + ";", false));
        entry.add(new VarInsnNode(ASTORE, event));
        entry.add(start);
        method.instructions.insert(entry);

        for (AbstractInsnNode insn : body) {
            if (insn.getOpcode() >= IRETURN && insn.getOpcode() <= RETURN) {
                method.instructions.insertBefore(insn, commit(event, false));
            }
        }
        // Existing handlers run first. Record only exceptions that escape the stock method.
        method.instructions.add(finish);
        method.instructions.add(failed);
        method.instructions.add(commit(event, true));
        method.instructions.add(new InsnNode(ATHROW));
        method.tryCatchBlocks.add(new TryCatchBlockNode(start, finish, failed, null));
        return true;
    }

    private static InsnList commit(int event, boolean threw) {
        InsnList code = new InsnList();
        code.add(new VarInsnNode(ALOAD, event));
        code.add(new InsnNode(threw ? ICONST_1 : ICONST_0));
        code.add(new MethodInsnNode(INVOKESTATIC, EVENT, "finish", "(L" + EVENT + ";Z)V", false));
        return code;
    }
}
