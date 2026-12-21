package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.HashMap;
import java.util.Map;

/**
 * Keeps an exception that repeats every frame from wiping the logs (GitHub issue #108). The game empties console.txt
 * at 5 MB and DebugLog.txt at 10 MB and starts over, so a flood deletes the first error, which is the one that matters.
 * LogSpamShield can't help: the game writes both files past it.
 *
 * The same exception (type, message and whole stack, causes too) is logged 10 times in full, then once every 30 s with
 * a count of the ones left out. After a quiet minute it starts from 10 again. Errors that went through Lua are always
 * logged, because their Java stack is the same for different mods.
 */
public final class RepeatedErrors {

    private static final String SELF = "com/pzoptimizer/RepeatedErrors";
    private static final String TARGET_DESC = "(Ljava/lang/Throwable;Ljava/lang/String;Ljava/lang/String;Lzombie/debug/LogSeverity;)V";

    static final int IN_FULL = 10;
    static final long REPEAT_MS = 30_000, QUIET_MS = 60_000;
    private static final int MAX_TRACKED = 256, MAX_CAUSES = 8;

    private static final class Seen {
        int logged, skipped;
        long lastLogged, lastSeen;
    }

    private static final Map<Long, Seen> tracked = new HashMap<>();

    private RepeatedErrors() {}

    /** Start of DebugLogStream.printException: true leaves this one out of the logs. */
    public static boolean skip(Throwable ex, String message) {
        int left;
        try {
            left = check(ex, message, System.nanoTime() / 1_000_000L);
        } catch (Throwable t) {
            return false;
        }
        if (left > 0) PZOLogger.info("[RepeatedErrors] The next error came up " + left + " more times since it was last logged");
        return left < 0;
    }

    /** -1 to leave it out, otherwise how many were left out since the last one logged. */
    static int check(Throwable ex, String message, long now) {
        if (ex == null) return 0;
        long key = message == null ? 7 : message.hashCode();
        int depth = 0;
        for (Throwable t = ex; t != null && depth < MAX_CAUSES; t = t.getCause(), depth++) {
            key = key * 1_000_003L + t.getClass().getName().hashCode();
            String text = t.getMessage();
            key = key * 1_000_003L + (text == null ? 0 : text.hashCode());
            for (StackTraceElement frame : t.getStackTrace()) {
                if (frame.getClassName().startsWith("se.krka.kahlua.")) return 0;
                key = key * 1_000_003L + frame.hashCode();
            }
        }
        synchronized (tracked) {
            Seen s = tracked.get(key);
            if (s == null || now - s.lastSeen > QUIET_MS) {
                if (s == null && tracked.size() >= MAX_TRACKED) {
                    tracked.values().removeIf(old -> now - old.lastSeen > QUIET_MS);
                    if (tracked.size() >= MAX_TRACKED) return 0;
                }
                int left = s == null ? 0 : s.skipped;
                s = new Seen();
                s.logged = 1;
                s.lastLogged = s.lastSeen = now;
                tracked.put(key, s);
                return left;
            }
            s.lastSeen = now;
            if (s.logged >= IN_FULL && now - s.lastLogged < REPEAT_MS) {
                s.skipped++;
                return -1;
            }
            int left = s.skipped;
            s.logged++;
            s.skipped = 0;
            s.lastLogged = now;
            return left;
        }
    }

    static boolean patchDebugLogStream(ClassNode node) {
        MethodNode m = AsmSupport.findMethod(node, "printException", TARGET_DESC);
        if (m == null) return false;
        LabelNode go = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 1));
        pre.add(new VarInsnNode(Opcodes.ALOAD, 2));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "skip", "(Ljava/lang/Throwable;Ljava/lang/String;)Z", false));
        pre.add(new JumpInsnNode(Opcodes.IFEQ, go));
        pre.add(new InsnNode(Opcodes.RETURN));
        pre.add(go);
        m.instructions.insert(pre);
        return true;
    }
}
