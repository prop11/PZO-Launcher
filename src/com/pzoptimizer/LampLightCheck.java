package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;

import java.util.IdentityHashMap;
import java.util.Stack;

/**
 * Lamp-post light check in one pass (JVM_LampLightCheck).
 *
 * LightingJNI.checkLights ends by asking, for every light it handed to the native lighting, whether the cell's
 * lamp-post list still holds it: Stack.contains, a scan of the whole list per light. With a few hundred lights loaded
 * that's 7-8% of the game thread. The list doesn't change during that loop, so I build an identity set from it on the
 * first question of each checkLights call and answer the rest from the set.
 *
 * Same answers as stock: IsoLightSource doesn't override equals, so contains already compares identity. A light whose
 * class does override equals (a Java mod's subclass) or a null goes to the stock scan.
 *
 * No game type is named here, so loading this class while LightingJNI is being defined is safe.
 */
public final class LampLightCheck {

    public static volatile boolean active = true;

    private static final ClassValue<Boolean> PLAIN_EQUALS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> c) {
            try {
                return c.getMethod("equals", Object.class).getDeclaringClass() == Object.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    // checkLights never runs twice at once (game thread, or one pool task joined before the next), so plain statics
    private static final IdentityHashMap<Object, Boolean> set = new IdentityHashMap<>();
    private static Object builtFrom;
    private static boolean stale = true;

    private LampLightCheck() {}

    /** Head of checkLights: the lamp-post list may have changed since the last call. */
    public static void begin() {
        stale = true;
    }

    public static boolean contains(Stack<?> lights, Object o) {
        if (!active || o == null || !PLAIN_EQUALS.get(o.getClass())) {
            return lights.contains(o);
        }
        if (stale || builtFrom != lights) {
            set.clear();
            for (int i = 0, n = lights.size(); i < n; i++) {
                set.put(lights.get(i), Boolean.TRUE);
            }
            builtFrom = lights;
            stale = false;
        }
        return set.containsKey(o);
    }

    static boolean patchLighting(ClassNode node) {
        if (!"zombie/iso/LightingJNI".equals(node.name)) return false;
        MethodNode m = AsmSupport.findMethod(node, "checkLights", "()V");
        if (m == null) return false;
        MethodInsnNode target = null;
        for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKEVIRTUAL && "java/util/Stack".equals(mi.owner)
                    && "contains".equals(mi.name) && "(Ljava/lang/Object;)Z".equals(mi.desc)) {
                if (target != null) return false;
                target = mi;
            }
        }
        if (target == null) return false;
        m.instructions.set(target, new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/LampLightCheck", "contains",
            "(Ljava/util/Stack;Ljava/lang/Object;)Z", false));
        m.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/LampLightCheck", "begin", "()V", false));
        return true;
    }
}
