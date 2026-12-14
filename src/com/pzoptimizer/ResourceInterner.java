package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import java.util.concurrent.ConcurrentHashMap;

/** Interns short strings that lots of game objects share. */
public class ResourceInterner {
    private static final ConcurrentHashMap<String, String> STRING_POOL = new ConcurrentHashMap<>(4096);
    private static final int MAX_POOL_SIZE = 16384;

    public static String intern(String str) {
        if (str == null) return null;
        if (str.length() > 256) return str;

        if (STRING_POOL.size() >= MAX_POOL_SIZE) {
            STRING_POOL.clear();
        }

        String existing = STRING_POOL.putIfAbsent(str, str);
        return existing != null ? existing : str;
    }

    public static int getPoolSize() {
        return STRING_POOL.size();
    }

    static boolean patchAnimationSlot(ClassNode node) {
        var ctor = AsmSupport.findMethod(node, "<init>",
            "(Ljava/lang/String;Lzombie/core/skinnedmodel/advancedanimation/IAnimationVariableSlotDescriptor;)V");
        if (ctor == null) return false;

        FieldInsnNode keyStore = null;
        for (var instruction = ctor.instructions.getFirst(); instruction != null; instruction = instruction.getNext()) {
            if (!(instruction instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.PUTFIELD
                    || !node.name.equals(field.owner) || !"key".equals(field.name) || !"Ljava/lang/String;".equals(field.desc)) continue;
            if (keyStore != null || !(field.getPrevious() instanceof MethodInsnNode trim)
                    || !"java/lang/String".equals(trim.owner) || !"trim".equals(trim.name)
                    || !"()Ljava/lang/String;".equals(trim.desc)) return false;
            keyStore = field;
        }
        if (keyStore == null) return false;
        ctor.instructions.insertBefore(keyStore, new MethodInsnNode(Opcodes.INVOKESTATIC,
            "com/pzoptimizer/ResourceInterner", "intern", "(Ljava/lang/String;)Ljava/lang/String;", false));
        return true;
    }
}
