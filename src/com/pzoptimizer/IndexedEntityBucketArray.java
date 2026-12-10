package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.TypeInsnNode;
import java.util.IdentityHashMap;
import zombie.entity.util.Array;

/** Keeps the game's unordered swap removal and removes the linear identity search in large entity buckets. */
public final class IndexedEntityBucketArray<T> extends Array<T> {
    private static final int INDEX_AT = 128;
    private static final String ARRAY = "zombie/entity/util/Array";
    private static final String INDEXED = "com/pzoptimizer/IndexedEntityBucketArray";

    private IdentityHashMap<T, Integer> slots;

    public IndexedEntityBucketArray(boolean ordered, int capacity) {
        super(ordered, capacity);
    }

    @Override
    public void add(T value) {
        super.add(value);
        if (slots == null && !ordered && size == INDEX_AT) {
            slots = new IdentityHashMap<>(size);
            for (int i = 0; i < size; i++) slots.put(items[i], i);
            // EntityBucket's membership bits prevent duplicates. Keep stock search if a caller bypasses them.
            if (slots.size() != size) slots = null;
        } else if (slots != null && slots.put(value, size - 1) != null) {
            slots = null;
        }
    }

    @Override
    public boolean removeValue(T value, boolean identity) {
        if (slots == null || !identity || ordered || slots.size() != size) {
            slots = null;
            return super.removeValue(value, identity);
        }
        Integer index = slots.get(value);
        if (index == null) return false;
        if (index >= size || items[index] != value) {
            slots = null;
            return super.removeValue(value, true);
        }
        int last = size - 1;
        T moved = items[last];
        super.removeIndex(index);
        slots.remove(value);
        if (index != last) slots.put(moved, index);
        return true;
    }

    static boolean patch(ClassNode node) {
        var constructor = AsmSupport.findMethod(node, "<init>", "(I)V");
        var membership = AsmSupport.findMethod(node, "updateMembership", "(Lzombie/entity/GameEntity;)V");
        if (constructor == null || membership == null) return false;
        TypeInsnNode allocation = null;
        MethodInsnNode init = null;
        for (AbstractInsnNode insn : constructor.instructions) {
            if (insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW && ARRAY.equals(type.desc)) {
                allocation = type;
            } else if (insn instanceof MethodInsnNode call && ARRAY.equals(call.owner)
                    && "<init>".equals(call.name) && "(ZI)V".equals(call.desc)) {
                init = call;
            } else if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.PUTFIELD
                    && field.owner.equals(node.name) && "entities".equals(field.name)
                    && ("L" + ARRAY + ";").equals(field.desc)) {
                if (allocation == null || init == null) return false;
                allocation.desc = INDEXED;
                init.owner = INDEXED;
                return true;
            }
        }
        return false;
    }
}
