package com.pzoptimizer;

import com.pzoptimizer.drawplan.DrawPlanPatch;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Part of "Faster file and map loading" (JVM_FastLoad, next launch).
 *
 * ScriptParser.stripComments removes block comments by walking back from the end and calling StringBuilder.replace for
 * each one, which shifts everything after it. media/tileGeometry.txt alone is 6.5 MB with 22,080 comments, so every
 * boot shifted tens of gigabytes of characters, and script files, sandbox options and mod files all go through the same
 * method. I run the same search in the same order over a view of the text where removed bits are skipped rather than
 * moved, so the result is identical and the cost is linear.
 *
 * The view is the untouched prefix a[0, prefix) followed by the kept tail. Every search after a removal starts at or
 * before the removal point, and a two-character search starting there reads at most one character of the tail, so only
 * the tail's first two characters ever get looked at and the tail can just be a list of untouched ranges.
 */
public final class ScriptCommentStrip {

    public static volatile boolean active = PZOConfig.isFastLoadEnabled();
    public static final AtomicLong charsStripped = new AtomicLong();

    private ScriptCommentStrip() {}

    /** Start of ScriptParser.stripComments: the stripped text, or null to run the original. */
    public static String stripOrNull(String text) {
        if (!active || text == null) return null;
        return strip(text);
    }

    static String strip(String text) {
        final char[] a = text.toCharArray();
        // Kept tail as ranges of a, first range first: starts[i]..ends[i]
        int[] starts = new int[16], ends = new int[16];
        int head = starts.length; // ranges live in [head, starts.length), prepended by decrementing head
        int tailLen = 0;
        int prefix = a.length;

        View v = new View(a);
        v.bind(prefix, starts, ends, head, tailLen);
        int end = v.lastIndexOf('*', '/', v.length());
        while (end != -1) {
            int start = v.lastIndexOf('/', '*', end - 1);
            if (start == -1) break;
            int innerCommentEnd = v.lastIndexOf('*', '/', end - 1);
            while (innerCommentEnd > start) {
                int innerCommentStart = start;
                start = v.lastIndexOf('/', '*', start - 2);
                if (start == -1) break;
                innerCommentEnd = v.lastIndexOf('*', '/', innerCommentStart - 2);
            }
            if (start == -1) break;

            // Remove [start, end + 2) from the view
            int cut = end + 2;
            if (cut > prefix) {
                // The removed range runs into the tail, so drop that many characters off the tail's front
                int drop = cut - prefix;
                tailLen -= drop;
                while (drop > 0) {
                    int len = ends[head] - starts[head];
                    if (drop >= len) {
                        drop -= len;
                        head++;
                    } else {
                        starts[head] += drop;
                        drop = 0;
                    }
                }
                cut = prefix;
            }
            if (cut < prefix) {
                if (head == 0) {
                    int n = starts.length;
                    int[] ns = new int[n * 2], ne = new int[n * 2];
                    System.arraycopy(starts, 0, ns, n, n);
                    System.arraycopy(ends, 0, ne, n, n);
                    starts = ns;
                    ends = ne;
                    head += n;
                }
                head--;
                starts[head] = cut;
                ends[head] = prefix;
                tailLen += prefix - cut;
            }
            prefix = start;
            v.bind(prefix, starts, ends, head, tailLen);
            end = v.lastIndexOf('*', '/', start);
        }

        if (prefix == a.length) return text;
        StringBuilder sb = new StringBuilder(prefix + tailLen);
        sb.append(a, 0, prefix);
        for (int i = head; i < starts.length; i++) sb.append(a, starts[i], ends[i] - starts[i]);
        charsStripped.addAndGet(a.length - sb.length());
        return sb.toString();
    }

    // The current text: a[0, prefix) then the tail ranges
    private static final class View {
        final char[] a;
        int prefix, head, tailLen;
        int[] starts, ends;

        View(char[] a) {
            this.a = a;
        }

        void bind(int prefix, int[] starts, int[] ends, int head, int tailLen) {
            this.prefix = prefix;
            this.starts = starts;
            this.ends = ends;
            this.head = head;
            this.tailLen = tailLen;
        }

        int length() {
            return prefix + tailLen;
        }

        char charAt(int i) {
            if (i < prefix) return a[i];
            int off = i - prefix;
            for (int r = head; r < starts.length; r++) {
                int len = ends[r] - starts[r];
                if (off < len) return a[starts[r] + off];
                off -= len;
            }
            throw new IndexOutOfBoundsException();
        }

        // String.lastIndexOf("" + c0 + c1, from) / StringBuilder.lastIndexOf semantics
        int lastIndexOf(char c0, char c1, int from) {
            int k = Math.min(from, length() - 2);
            for (; k >= 0; k--) {
                if (k + 1 < prefix) {
                    if (a[k] == c0 && a[k + 1] == c1) return k;
                } else if (charAt(k) == c0 && charAt(k + 1) == c1) {
                    return k;
                }
            }
            return -1;
        }
    }

    static boolean patchScriptParser(ClassNode node) {
        return prependTextHook(node, "stripComments", "stripOrNull", "(Ljava/lang/String;)Ljava/lang/String;");
    }

    /** Splits the stock tokens without copying the unread suffix after each token. */
    public static ArrayList<String> tokensOrNull(String text) {
        if (!active || text == null) return null;

        ArrayList<String> tokens = new ArrayList<>();
        int start = 0;
        // Stock starts its brace search one character into each remaining substring.
        int open = text.indexOf('{', 1);
        int close = text.indexOf('}', 1);
        while (close >= 0) {
            int depth = 0;
            while (true) {
                while (open >= 0 && open < close) {
                    depth++;
                    open = text.indexOf('{', open + 1);
                }
                if (--depth <= 0) break;
                close = text.indexOf('}', close + 1);
                // Stock has already entered a block search. Let it handle incomplete nesting.
                if (close < 0) return null;
            }
            tokens.add(text.substring(start, close + 1).trim());
            start = close + 1;
            if (open == start) open = text.indexOf('{', start + 1);
            close = text.indexOf('}', start + 1);
        }

        String tail = text.substring(start).trim();
        if (!tail.isEmpty()) tokens.add(tail);
        return tokens;
    }

    static boolean patchTokens(ClassNode node) {
        String descriptor = "(Ljava/lang/String;)Ljava/util/ArrayList;";
        String digest = DrawPlanPatch.digest(node, "parseTokens" + descriptor);
        if (!"330b9fa950f7b897c138315f50478a21837c8a78937ac60b6af8f8beabe142b4".equals(digest)) return false;
        return prependTextHook(node, "parseTokens", "tokensOrNull", descriptor);
    }

    private static boolean prependTextHook(ClassNode node, String name, String helper, String descriptor) {
        MethodNode method = AsmSupport.findMethod(node, name, descriptor);
        if (method == null || (method.access & Opcodes.ACC_STATIC) == 0) return false;
        LabelNode orig = new LabelNode();
        InsnList pre = new InsnList();
        pre.add(new VarInsnNode(Opcodes.ALOAD, 0));
        pre.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/ScriptCommentStrip", helper, descriptor, false));
        pre.add(new InsnNode(Opcodes.DUP));
        pre.add(new JumpInsnNode(Opcodes.IFNULL, orig));
        pre.add(new InsnNode(Opcodes.ARETURN));
        pre.add(orig);
        pre.add(new InsnNode(Opcodes.POP));
        method.instructions.insert(pre);
        return true;
    }
}
