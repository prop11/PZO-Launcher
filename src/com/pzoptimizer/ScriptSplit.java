package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.LdcInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import java.util.ArrayList;
import java.util.Set;

/** Handles the fixed delimiters used by the stock script and tile geometry readers. */
public final class ScriptSplit {
    private static final String BRACES = "[{}]", SPACES = "\\s+";
    static final Set<String> TARGETS = Set.of(
        "zombie/scripting/ScriptManager", "zombie/scripting/objects/ScriptModule",
        "zombie/scripting/ScriptBucket", "zombie/scripting/ScriptBucket$Template",
        "zombie/scripting/ScriptParser", "zombie/scripting/objects/Item", "zombie/tileDepth/TileGeometryFile$Tileset");

    private ScriptSplit() {}

    public static String[] split(String text, String pattern) {
        boolean braces = BRACES.equals(pattern);
        if (!ScriptCommentStrip.active || (!braces && !SPACES.equals(pattern))) return text.split(pattern);

        ArrayList<String> parts = null;
        int start = 0;
        int end = 0;
        int length = text.length();
        while (end < length) {
            if (!delimiter(text.charAt(end), braces)) {
                end++;
                continue;
            }
            if (parts == null) parts = new ArrayList<>();
            parts.add(text.substring(start, end));
            end++;
            if (!braces) {
                while (end < length && delimiter(text.charAt(end), false)) end++;
            }
            start = end;
        }
        if (parts == null) return new String[] {text};
        if (start < length) parts.add(text.substring(start));
        // String.split with limit zero discards trailing empty fields, but keeps leading ones.
        int size = parts.size();
        while (size > 0 && parts.get(size - 1).isEmpty()) size--;
        return parts.subList(0, size).toArray(String[]::new);
    }

    private static boolean delimiter(char c, boolean braces) {
        return braces ? c == '{' || c == '}' : c == ' ' || (c >= '\t' && c <= '\r');
    }

    static boolean patch(ClassNode node) {
        boolean changed = false;
        for (var method : node.methods) {
            for (var instruction : method.instructions.toArray()) {
                if (!(instruction instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKEVIRTUAL
                        || !call.owner.equals("java/lang/String") || !call.name.equals("split")
                        || !call.desc.equals("(Ljava/lang/String;)[Ljava/lang/String;")
                        || !(call.getPrevious() instanceof LdcInsnNode literal)
                        || (!BRACES.equals(literal.cst) && !SPACES.equals(literal.cst))) continue;
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "com/pzoptimizer/ScriptSplit", "split", "(Ljava/lang/String;Ljava/lang/String;)[Ljava/lang/String;", false));
                changed = true;
            }
        }
        return changed;
    }
}
