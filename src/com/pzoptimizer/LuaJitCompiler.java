package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Label;
import com.pzoptimizer.shaded.asm.MethodVisitor;
import com.pzoptimizer.shaded.asm.Opcodes;

/**
 * Turns one Kahlua function (Prototype) into a class whose run(thread, callFrame) does what luaMainloop would do for
 * that function's instructions, without fetching and decoding each one.
 *
 * It works in Kahlua's own frame model: registers stay on the coroutine stack (callFrame.get/set), callFrame.pc is
 * kept as the interpreter keeps it, and every helper called is the interpreter's own (tableget, tableSet,
 * primitiveMath, KahluaUtil). Two rules keep it exact:
 * - Control transfers stay in the interpreter, apart from calls between compiled functions on the main coroutine (see
 *   directLuaCall, tailCall). CLOSURE, VARARG, SETLIST, SETGLOBAL, calls to uncompiled Lua functions, and RETURN and
 *   TAILCALL when the interpreter entered the function hand back: run() sets pc to that instruction and returns, luaMainloop executes
 *   it, and its next
 *   pass enters run() again at the new pc. Every instruction is an entry point, since all state is in the frame. So
 *   calls, returns, coroutines, pcall and error unwinding are vanilla.
 * - An instruction only runs here in the cases it can do exactly (numbers with numbers, strings with strings, plain
 *   reads). Anything else (metamethods, numeric strings, mixed operands) hands that one instruction back, which is
 *   safe because looking at the operands changes nothing.
 * Before each instruction pc is set as the interpreter would have it mid-instruction, so an error thrown from here is
 * caught and reported by luaMainloop with the right line.
 *
 * The class is defined as a hidden nestmate of KahluaThread (see LuaJit), which is what lets it call KahluaThread's
 * private helpers directly.
 *
 * HotSpot never JIT-compiles a method over 8000 bytes of bytecode (DontCompileHugeMethods), and C1 runs out of
 * registers well before 64 KB, so a big function run as one method stays in the bytecode interpreter, slower than
 * Kahlua. Two things keep every method small: the long instruction bodies (calls, tail calls, returns, loops, maths
 * slow paths) are shared helper methods of the class instead of being repeated at each site, and a function that is
 * still too big is cut into pieces at instruction boundaries. Each piece is its own method with its own switch; a jump
 * into another piece sets pc and returns CONTINUE, and run() calls the piece holding the new pc. That works for the
 * same reason hand-back does: all state is in the frame.
 */
final class LuaJitCompiler {

    static final String HOST = "se/krka/kahlua/vm/KahluaThread";
    private static final String FRAME = "se/krka/kahlua/vm/LuaCallFrame";
    private static final String LCLOSURE = "se/krka/kahlua/vm/LuaClosure";
    private static final String PROTO = "se/krka/kahlua/vm/Prototype";
    private static final String UPVAL = "se/krka/kahlua/vm/UpValue";
    private static final String TABLE = "se/krka/kahlua/vm/KahluaTable";
    private static final String UTIL = "se/krka/kahlua/vm/KahluaUtil";
    private static final String PLATFORM = "se/krka/kahlua/vm/Platform";
    private static final String OBJ = "java/lang/Object";
    private static final String DBL = "java/lang/Double";
    static final String FN = "com/pzoptimizer/LuaJit$Fn";
    private static final String JFN = "se/krka/kahlua/vm/JavaFunction";
    private static final String IC = "com/pzoptimizer/LuaInlineCache";
    private static final String SITE = IC + "$Site";
    private static final String SITE_DESC = "L" + SITE + ";";

    // Locals of run()
    private static final int THIS = 0, T = 1, CF = 2, DIRECT = 3, K = 4, CL = 5, X = 6, Y = 7, Z = 8, EX = 9, N = 10,
        D1 = 11, D2 = 13, D3 = 15;
    private static final String COROUTINE = "se/krka/kahlua/vm/Coroutine";

    // Kahlua 5.1 opcodes
    private static final int MOVE = 0, LOADK = 1, LOADBOOL = 2, LOADNIL = 3, GETUPVAL = 4, GETGLOBAL = 5, GETTABLE = 6,
        SETGLOBAL = 7, SETUPVAL = 8, SETTABLE = 9, NEWTABLE = 10, SELF = 11, ADD = 12, DIV = 15, POW = 17, UNM = 18, NOT = 19,
        LEN = 20, CONCAT = 21, JMP = 22, EQ = 23, LT = 24, LE = 25, TEST = 26, TESTSET = 27, CALL = 28, TAILCALL = 29,
        RETURN = 30, FORLOOP = 31, FORPREP = 32, TFORLOOP = 33, SETLIST = 34, CLOSE = 35, CLOSURE = 36, VARARG = 37;

    static final class TooBig extends RuntimeException {
        TooBig(String m) { super(m, null, false, false); }
    }

    /** A compiled function: class bytes, how many methods its instructions went into, and the largest one's size. */
    record Result(byte[] bytes, int pieces, int largest, int numericBlocks) {}

    private static final String OWN = "se/krka/kahlua/vm/PzoLuaFn";
    private static final String RUN = "(L" + HOST + ";L" + FRAME + ";Z)I";
    // Returned by a piece that jumped into another piece; run() never returns it
    private static final int CONTINUE = -1;
    // HotSpot's HugeMethodLimit: a method with more bytecode than this is never JIT-compiled
    static final int JIT_LIMIT = 8000;
    // Target size of a piece. C1 runs out of virtual registers on dense Lua well before JIT_LIMIT: at 6000 a few
    // methods of the game's and workshop Lua were refused, at 4000 none of 93k functions. Tests set it low to cut
    // nearly every function.
    static final int PIECE_BYTES = Integer.getInteger("pzo.luajit.piece", 4000);
    // Prologue of a piece (closure, constants, typed placeholders, switch header)
    private static final int PROLOGUE_BYTES = 64;

    // Shared helper methods, emitted once per class when used
    private static final int H_CALL = 0, H_TAIL = 1, H_RET = 2, H_FOR = 3, H_ARITH = 4, H_CMP = 5, H_CONCAT = 6,
        H_LEN = 7, H_UNM = 8, H_RESET = 9, H_TFOR = 10;

    private final int[] code;
    private final int n;
    private final boolean numeric;
    private int numericBlocks;
    private static final int MAX_NUMERIC_OPS = 8;
    private static final boolean NUMERIC_DIAGNOSTICS = Boolean.getBoolean("pzo.luajit.numericDiagnostics");
    private static final int FIRST_NUMERIC_LOCAL = D3 + 2;
    private ClassWriter cw;
    private MethodVisitor mv;
    private Label[] at;
    private Label end;
    private int segStart, segEnd;
    private final java.util.BitSet helpers = new java.util.BitSet();
    private final java.util.BitSet icSites = new java.util.BitSet();
    private int largest;
    int compiledOps, handedBackOps;

    private LuaJitCompiler(int[] code, boolean numeric) {
        this.code = code;
        this.numeric = numeric;
        this.n = code.length;
    }

    /** The compiled function, or null if there's nothing worth compiling. */
    static Result compile(int[] code, String debugName) {
        return compile(code, debugName, false);
    }

    static Result compile(int[] code, String debugName, boolean numeric) {
        if (code == null || code.length == 0) return null;
        // Big one-off functions (data tables, file bodies) aren't hot
        if (code.length > 4000) throw new TooBig("too many instructions: " + code.length);
        LuaJitCompiler probe = new LuaJitCompiler(code, numeric);
        int[] sizes = probe.measure(debugName);
        if (probe.compiledOps == 0) return null;
        int limit = PIECE_BYTES;
        for (int attempt = 0; attempt < 4; attempt++) {
            // C1 runs out of registers before JIT_LIMIT in dense code, so one method only up to the piece target
            int[] starts = probe.largest <= limit ? new int[] {0} : cuts(code, sizes, limit);
            LuaJitCompiler c = new LuaJitCompiler(code, numeric);
            byte[] bytes;
            try {
                bytes = c.generate(debugName, starts, false);
            } catch (com.pzoptimizer.shaded.asm.MethodTooLargeException e) {
                throw new TooBig("over the JVM's 64 KB method limit: " + code.length + " instructions");
            }
            if (c.largest <= JIT_LIMIT) return new Result(bytes, starts.length, c.largest, c.numericBlocks);
            // An estimate was off (cross-piece jumps are longer than gotos): cut finer
            probe.largest = Integer.MAX_VALUE;
            limit = limit * 2 / 3;
        }
        throw new TooBig("no cut keeps every piece under the JIT's " + JIT_LIMIT + " byte limit");
    }

    // Bytecode size of each instruction, from a throwaway build of the whole function as one method
    private int[] measure(String debugName) {
        generate(debugName, new int[] {0}, true);
        int[] sizes = new int[n];
        for (int i = 0; i < n; i++) {
            int next = i + 1 < n ? at[i + 1].getOffset() : largest;
            sizes[i] = next - at[i].getOffset();
        }
        return sizes;
    }

    /**
     * Piece starts: greedy, each piece up to limit bytes. A loop (a backward jump and its target) that fits in a piece
     * is never cut, so a hot loop doesn't leave its method on every pass.
     */
    static int[] cuts(int[] code, int[] sizes, int limit) {
        int n = code.length;
        long[] prefix = new long[n + 1];
        for (int i = 0; i < n; i++) prefix[i + 1] = prefix[i] + sizes[i];
        java.util.List<int[]> loops = new java.util.ArrayList<>();
        for (int j = 0; j < n; j++) {
            int op = code[j], opcode = op & 63;
            if (opcode != JMP && opcode != FORLOOP) continue;
            int t = j + 1 + ((op >>> 14) - 131071);
            if (t >= 0 && t <= j && prefix[j + 1] - prefix[t] + PROLOGUE_BYTES <= limit) loops.add(new int[] {t, j});
        }
        java.util.List<Integer> starts = new java.util.ArrayList<>();
        starts.add(0);
        int s = 0;
        for (int k = 0; k < n; k++) {
            if (k > s && prefix[k + 1] - prefix[s] + PROLOGUE_BYTES > limit) {
                int p = k;
                while (p > s + 1 && splitsLoop(loops, p)) p--;
                if (splitsLoop(loops, p)) p = k;
                starts.add(p);
                s = p;
            }
        }
        int[] out = new int[starts.size()];
        for (int i = 0; i < out.length; i++) out[i] = starts.get(i);
        return out;
    }

    // A cut before instruction p splits a loop [t, j] when t < p <= j
    private static boolean splitsLoop(java.util.List<int[]> loops, int p) {
        for (int[] l : loops) if (l[0] < p && p <= l[1]) return true;
        return false;
    }

    private byte[] generate(String debugName, int[] starts, boolean measuring) {
        cw = new ClassWriter(measuring ? 0 : ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
            // Everything merged at a label is an Object or one of the fixed locals, so no class loading is needed
            @Override
            protected String getCommonSuperClass(String a, String b) {
                return OBJ;
            }
        };
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER, OWN, null, OBJ,
            new String[] {FN});
        if (debugName != null) cw.visitSource(debugName.length() > 200 ? debugName.substring(0, 200) : debugName, null);

        MethodVisitor init = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, OBJ, "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        at = new Label[n];
        for (int i = 0; i < n; i++) at[i] = new Label();
        if (starts.length == 1) {
            piece("run", 0, n);
        } else {
            for (int k = 0; k < starts.length; k++) piece("p" + k, starts[k], k + 1 < starts.length ? starts[k + 1] : n);
            dispatcher(starts);
        }
        emitHelpers();
        emitSites();
        cw.visitEnd();
        return measuring ? null : cw.toByteArray();
    }

    // run() for a function in pieces: call the piece holding pc until one returns something other than CONTINUE
    private void dispatcher(int[] starts) {
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, "run", RUN, null, null);
        mv.visitCode();
        final int pc = 4;
        Label loop = new Label(), got = new Label(), outside = new Label();
        mv.visitLabel(loop);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "pc", "I");
        mv.visitVarInsn(Opcodes.ISTORE, pc);
        for (int k = 0; k < starts.length; k++) {
            Label next = new Label();
            mv.visitVarInsn(Opcodes.ILOAD, pc);
            push(k + 1 < starts.length ? starts[k + 1] : n);
            mv.visitJumpInsn(Opcodes.IF_ICMPGE, k + 1 < starts.length ? next : outside);
            mv.visitVarInsn(Opcodes.ALOAD, THIS);
            mv.visitVarInsn(Opcodes.ALOAD, T);
            mv.visitVarInsn(Opcodes.ALOAD, CF);
            mv.visitVarInsn(Opcodes.ILOAD, DIRECT);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, OWN, "p" + k, RUN, false);
            mv.visitJumpInsn(Opcodes.GOTO, got);
            if (k + 1 < starts.length) mv.visitLabel(next);
        }
        // As a single method's switch default
        mv.visitLabel(outside);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(got);
        mv.visitVarInsn(Opcodes.ISTORE, pc);
        mv.visitVarInsn(Opcodes.ILOAD, pc);
        push(CONTINUE);
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, loop);
        mv.visitVarInsn(Opcodes.ILOAD, pc);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // One method holding instructions [from, to)
    private void piece(String name, int from, int to) {
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, name, RUN, null, null);
        mv.visitCode();
        segStart = from;
        segEnd = to;
        end = new Label();

        // closure and constants once; then straight to the instruction at pc
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "closure", "L" + LCLOSURE + ";");
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ASTORE, CL);
        mv.visitFieldInsn(Opcodes.GETFIELD, LCLOSURE, "prototype", "L" + PROTO + ";");
        mv.visitFieldInsn(Opcodes.GETFIELD, PROTO, "constants", "[L" + OBJ + ";");
        mv.visitVarInsn(Opcodes.ASTORE, K);
        // Typed placeholders so every later label sees the same local types
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, X);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, Y);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, Z);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitVarInsn(Opcodes.ASTORE, EX);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, N);
        mv.visitInsn(Opcodes.DCONST_0);
        mv.visitVarInsn(Opcodes.DSTORE, D1);
        mv.visitInsn(Opcodes.DCONST_0);
        mv.visitVarInsn(Opcodes.DSTORE, D2);
        mv.visitInsn(Opcodes.DCONST_0);
        mv.visitVarInsn(Opcodes.DSTORE, D3);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "pc", "I");
        mv.visitTableSwitchInsn(from, to - 1, end, java.util.Arrays.copyOfRange(at, from, to));

        int numericEnd = from;
        for (int i = from; i < to; i++) {
            mv.visitLabel(at[i]);
            if (numeric && i >= numericEnd) {
                int length = numericLength(code, i, to);
                if (length != 0) {
                    numericEnd = i + length;
                    emitNumericBlock(i, numericEnd);
                }
            }
            emit(i, code[i]);
        }
        // Falling off the last instruction: pc is already `to`, the next piece's first instruction
        if (to < n) {
            push(CONTINUE);
            mv.visitInsn(Opcodes.IRETURN);
        }
        mv.visitLabel(end);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        Label size = new Label();
        mv.visitLabel(size);
        largest = Math.max(largest, size.getOffset());
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    static boolean hasNumericBlocks(int[] code) {
        for (int i = 0; i + 2 < code.length; i++) {
            if (numericLength(code, i, code.length) != 0) return true;
        }
        return false;
    }

    private static int numericLength(int[] code, int start, int limit) {
        int end = start;
        while (end < limit && end - start < MAX_NUMERIC_OPS) {
            int opcode = code[end] & 63;
            if (opcode < ADD || opcode > DIV) break;
            end++;
        }
        if (end - start < 3) return 0;
        for (int i = start + 1; i < end; i++) {
            int op = code[i], left = op >>> 23 & 511, right = op >>> 14 & 511;
            for (int j = start; j < i; j++) {
                int previous = code[j];
                int dest = previous >>> 6 & 255;
                if (dest == left || dest == right || dest == (op >>> 6 & 255)
                        || left == (previous >>> 23 & 511) || right == (previous >>> 14 & 511)) return end - start;
            }
        }
        return 0;
    }

    private void emitNumericBlock(int start, int stop) {
        int[] locals = new int[512];
        var inputs = new java.util.BitSet();
        var outputs = new java.util.BitSet();
        int next = FIRST_NUMERIC_LOCAL;
        for (int i = start; i < stop; i++) {
            int op = code[i], left = op >>> 23 & 511, right = op >>> 14 & 511, dest = op >>> 6 & 255;
            if (locals[left] == 0) {
                inputs.set(left);
                locals[left] = next;
                next += 2;
            }
            if (locals[right] == 0) {
                inputs.set(right);
                locals[right] = next;
                next += 2;
            }
            if (locals[dest] == 0) {
                locals[dest] = next;
                next += 2;
            }
            outputs.set(dest);
        }

        Label baseline = new Label();
        for (int r = inputs.nextSetBit(0); r >= 0; r = inputs.nextSetBit(r + 1)) {
            rk(r);
            mv.visitVarInsn(Opcodes.ASTORE, X);
            mv.visitVarInsn(Opcodes.ALOAD, X);
            mv.visitTypeInsn(Opcodes.INSTANCEOF, DBL);
            mv.visitJumpInsn(Opcodes.IFEQ, baseline);
            mv.visitVarInsn(Opcodes.ALOAD, X);
            mv.visitTypeInsn(Opcodes.CHECKCAST, DBL);
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, DBL, "doubleValue", "()D", false);
            mv.visitVarInsn(Opcodes.DSTORE, locals[r]);
        }
        for (int i = start; i < stop; i++) {
            int op = code[i], dest = op >>> 6 & 255;
            mv.visitVarInsn(Opcodes.DLOAD, locals[op >>> 23 & 511]);
            mv.visitVarInsn(Opcodes.DLOAD, locals[op >>> 14 & 511]);
            mv.visitInsn(switch (op & 63) {
                case ADD -> Opcodes.DADD;
                case ADD + 1 -> Opcodes.DSUB;
                case ADD + 2 -> Opcodes.DMUL;
                case DIV -> Opcodes.DDIV;
                default -> throw new AssertionError(op);
            });
            // Stock boxing canonicalizes negative zero before the next Lua opcode sees it.
            Label nonZero = new Label();
            mv.visitVarInsn(Opcodes.DSTORE, locals[dest]);
            mv.visitVarInsn(Opcodes.DLOAD, locals[dest]);
            mv.visitInsn(Opcodes.DCONST_0);
            mv.visitInsn(Opcodes.DCMPL);
            mv.visitJumpInsn(Opcodes.IFNE, nonZero);
            mv.visitInsn(Opcodes.DCONST_0);
            mv.visitVarInsn(Opcodes.DSTORE, locals[dest]);
            mv.visitLabel(nonZero);
        }
        setPc(stop);
        for (int r = outputs.nextSetBit(0); r >= 0; r = outputs.nextSetBit(r + 1)) {
            int local = locals[r];
            set(r, () -> {
                mv.visitVarInsn(Opcodes.DLOAD, local);
                toDouble();
            });
        }
        if (NUMERIC_DIAGNOSTICS) numericDiagnostic(true);
        jumpTo(start, stop);
        mv.visitLabel(baseline);
        if (NUMERIC_DIAGNOSTICS) numericDiagnostic(false);
        numericBlocks++;
    }

    private void numericDiagnostic(boolean hit) {
        mv.visitInsn(hit ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaJit", "recordNumericBlock", "(Z)V", false);
    }

    private void emit(int i, int op) {
        int opcode = op & 63;
        int a = op >>> 6 & 0xFF;
        int c = op >>> 14 & 511;
        int b = op >>> 23 & 511;
        int bx = op >>> 14;
        int sbx = bx - 131071;
        switch (opcode) {
            case MOVE -> {
                setPc(i + 1);
                set(a, () -> get(b));
            }
            case LOADK -> {
                setPc(i + 1);
                set(a, () -> constant(bx));
            }
            case LOADBOOL -> {
                setPc(i + 1);
                set(a, () -> mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", b == 0 ? "FALSE" : "TRUE", "Ljava/lang/Boolean;"));
                if (c != 0) jumpTo(i, i + 2);
            }
            case LOADNIL -> {
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, CF);
                push(a);
                push(b);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "stackClear", "(II)V", false);
            }
            case GETUPVAL -> {
                setPc(i + 1);
                set(a, () -> {
                    upvalue(b);
                    mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, UPVAL, "getValue", "()L" + OBJ + ";", false);
                });
            }
            case GETGLOBAL -> {
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, CL);
                mv.visitFieldInsn(Opcodes.GETFIELD, LCLOSURE, "env", "L" + TABLE + ";");
                mv.visitVarInsn(Opcodes.ASTORE, X);
                constant(bx);
                mv.visitVarInsn(Opcodes.ASTORE, Y);
                set(a, () -> cachedGet(i));
            }
            case GETTABLE -> {
                setPc(i + 1);
                get(b);
                mv.visitVarInsn(Opcodes.ASTORE, X);
                rk(c);
                mv.visitVarInsn(Opcodes.ASTORE, Y);
                set(a, () -> {
                    if (c >= 256) {
                        cachedGet(i);
                        return;
                    }
                    mv.visitVarInsn(Opcodes.ALOAD, T);
                    mv.visitVarInsn(Opcodes.ALOAD, X);
                    mv.visitVarInsn(Opcodes.ALOAD, Y);
                    tableget();
                });
            }
            case SETUPVAL -> {
                setPc(i + 1);
                upvalue(b);
                get(a);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, UPVAL, "setValue", "(L" + OBJ + ";)V", false);
            }
            case SETTABLE -> {
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, T);
                get(a);
                rk(b);
                rk(c);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, HOST, "tableSet", "(L" + OBJ + ";L" + OBJ + ";L" + OBJ + ";)V", false);
            }
            case NEWTABLE -> {
                setPc(i + 1);
                set(a, () -> {
                    mv.visitVarInsn(Opcodes.ALOAD, T);
                    mv.visitFieldInsn(Opcodes.GETFIELD, HOST, "platform", "L" + PLATFORM + ";");
                    mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, PLATFORM, "newTable", "()L" + TABLE + ";", true);
                });
            }
            case SELF -> {
                setPc(i + 1);
                rk(c);
                mv.visitVarInsn(Opcodes.ASTORE, Y);
                get(b);
                mv.visitVarInsn(Opcodes.ASTORE, X);
                mv.visitVarInsn(Opcodes.ALOAD, CF);
                mv.visitFieldInsn(Opcodes.PUTSTATIC, HOST, "lastCallFrame", "L" + FRAME + ";");
                if (c >= 256) {
                    cachedGet(i);
                } else {
                    mv.visitVarInsn(Opcodes.ALOAD, T);
                    mv.visitVarInsn(Opcodes.ALOAD, X);
                    mv.visitVarInsn(Opcodes.ALOAD, Y);
                    tableget();
                }
                mv.visitVarInsn(Opcodes.ASTORE, Z);
                set(a, () -> mv.visitVarInsn(Opcodes.ALOAD, Z));
                set(a + 1, () -> mv.visitVarInsn(Opcodes.ALOAD, X));
            }
            case 12, 13, 14, 15, 16, POW -> arith(i, opcode, a, b, c);
            case UNM -> {
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, THIS);
                get(b);
                callHelper(H_UNM, "unm", "(L" + OBJ + ";)L" + OBJ + ";");
                storeOrHandBack(i, a);
            }
            case NOT -> {
                setPc(i + 1);
                set(a, () -> {
                    get(b);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "boolEval", "(L" + OBJ + ";)Z", false);
                    mv.visitInsn(Opcodes.ICONST_1);
                    mv.visitInsn(Opcodes.IXOR);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "toBoolean", "(Z)Ljava/lang/Boolean;", false);
                });
            }
            case LEN -> {
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, THIS);
                get(b);
                callHelper(H_LEN, "len", "(L" + OBJ + ";)L" + OBJ + ";");
                storeOrHandBack(i, a);
            }
            case JMP -> {
                setPc(i + 1);
                jumpTo(i, i + 1 + sbx);
            }
            case EQ, LT, LE -> compare(i, opcode, a, b, c);
            case TEST -> {
                setPc(i + 1);
                get(a);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "boolEval", "(L" + OBJ + ";)Z", false);
                // skips the next instruction when boolEval(value) == (c == 0)
                branch(i, c == 0 ? Opcodes.IFNE : Opcodes.IFEQ, i + 2);
                jumpTo(i, i + 1);
            }
            case TESTSET -> {
                setPc(i + 1);
                get(b);
                mv.visitVarInsn(Opcodes.ASTORE, X);
                mv.visitVarInsn(Opcodes.ALOAD, X);
                mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "boolEval", "(L" + OBJ + ";)Z", false);
                // boolEval(value) != (c == 0): copy and go on, else skip the next instruction
                branch(i, c == 0 ? Opcodes.IFNE : Opcodes.IFEQ, i + 2);
                set(a, () -> mv.visitVarInsn(Opcodes.ALOAD, X));
                jumpTo(i, i + 1);
            }
            case FORLOOP -> forLoop(i, a, i + 1 + sbx);
            case FORPREP -> {
                setPc(i + 1);
                get(a);
                fromDouble();
                mv.visitVarInsn(Opcodes.DSTORE, D1);
                get(a + 2);
                fromDouble();
                mv.visitVarInsn(Opcodes.DSTORE, D3);
                set(a, () -> {
                    mv.visitVarInsn(Opcodes.DLOAD, D1);
                    mv.visitVarInsn(Opcodes.DLOAD, D3);
                    mv.visitInsn(Opcodes.DSUB);
                    toDouble();
                });
                jumpTo(i, i + 1 + sbx);
            }
            case CONCAT -> {
                // Every operand a string or number: the interpreter joins their rawTostring in order. Anything else
                // (__concat, nil, tables) goes back to it.
                if (c <= b) {
                    handBack(i);
                    handedBackOps++;
                    return;
                }
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, THIS);
                mv.visitVarInsn(Opcodes.ALOAD, T);
                mv.visitVarInsn(Opcodes.ALOAD, CF);
                push(b);
                push(c);
                callHelper(H_CONCAT, "concat", "(L" + HOST + ";L" + FRAME + ";II)L" + OBJ + ";");
                storeOrHandBack(i, a);
            }
            case TFORLOOP -> {
                // As the interpreter: copy iterator, state and control up, call the iterator (call(2) nests exactly as
                // it does there), then either keep the first result or skip the jump back
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, THIS);
                mv.visitVarInsn(Opcodes.ALOAD, T);
                mv.visitVarInsn(Opcodes.ALOAD, CF);
                push(a);
                push(c);
                callHelper(H_TFOR, "tfor", "(L" + HOST + ";L" + FRAME + ";II)L" + OBJ + ";");
                mv.visitVarInsn(Opcodes.ASTORE, X);
                mv.visitVarInsn(Opcodes.ALOAD, X);
                if (i + 2 >= n) {
                    mv.visitJumpInsn(Opcodes.IFNULL, end);
                } else if (inPiece(i + 2)) {
                    mv.visitJumpInsn(Opcodes.IFNULL, at[i + 2]);
                } else {
                    Label keep = new Label();
                    mv.visitJumpInsn(Opcodes.IFNONNULL, keep);
                    jumpTo(i, i + 2);
                    mv.visitLabel(keep);
                }
                set(a + 2, () -> mv.visitVarInsn(Opcodes.ALOAD, X));
                jumpTo(i, i + 1);
            }
            case CALL -> {
                // Calls into Java (the game's API, the standard library) are made exactly as the interpreter's CALL
                // makes them, and calls to compiled Lua functions straight (see the call helper). Callable tables,
                // nil, uncompiled Lua functions and the coroutine library (resume/yield switch coroutines, which only
                // the interpreter loop can follow) are handed back before anything changes.
                setPc(i + 1);
                Label handBack = new Label();
                mv.visitVarInsn(Opcodes.ALOAD, THIS);
                mv.visitVarInsn(Opcodes.ALOAD, T);
                mv.visitVarInsn(Opcodes.ALOAD, CF);
                push(a);
                push(b);
                push(c);
                callHelper(H_CALL, "call", "(L" + HOST + ";L" + FRAME + ";III)Z");
                mv.visitJumpInsn(Opcodes.IFEQ, handBack);
                jumpTo(i, i + 1);
                mv.visitLabel(handBack);
                handBack(i);
            }
            case RETURN -> {
                // Only a directly called function returns here (its caller pushed it with fromLua false); from the
                // interpreter RETURN is handed back
                Label handBack = new Label();
                mv.visitVarInsn(Opcodes.ILOAD, DIRECT);
                mv.visitJumpInsn(Opcodes.IFEQ, handBack);
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, THIS);
                mv.visitVarInsn(Opcodes.ALOAD, T);
                mv.visitVarInsn(Opcodes.ALOAD, CF);
                push(a);
                push(b);
                callHelper(H_RET, "ret", "(L" + HOST + ";L" + FRAME + ";II)V");
                mv.visitInsn(Opcodes.ICONST_1);
                mv.visitInsn(Opcodes.IRETURN);
                mv.visitLabel(handBack);
                handBack(i);
            }
            case TAILCALL -> tailCall(i, a, b);
            case CLOSE -> {
                setPc(i + 1);
                mv.visitVarInsn(Opcodes.ALOAD, CF);
                push(a);
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "closeUpvalues", "(I)V", false);
            }
            default -> {
                // SETGLOBAL, SETLIST, CLOSURE, VARARG and anything unknown
                handBack(i);
                handedBackOps++;
                return;
            }
        }
        compiledOps++;
    }

    // ADD..POW: both operands Double go through primitiveMath like the interpreter; anything else is handed back,
    // where rawTonumber/metamethods take over
    private void arith(int i, int opcode, int a, int b, int c) {
        setPc(i + 1);
        mv.visitVarInsn(Opcodes.ALOAD, THIS);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        rk(b);
        rk(c);
        push(opcode);
        callHelper(H_ARITH, "arith", "(L" + HOST + ";L" + OBJ + ";L" + OBJ + ";I)L" + OBJ + ";");
        storeOrHandBack(i, a);
    }

    // EQ/LT/LE: the interpreter skips the next instruction when result == (a == 0). cmp answers 1 or 0, or -1 for
    // what only the interpreter does exactly (metamethods, luaEquals), which is handed back.
    private void compare(int i, int opcode, int a, int b, int c) {
        setPc(i + 1);
        mv.visitVarInsn(Opcodes.ALOAD, THIS);
        rk(b);
        rk(c);
        push(opcode);
        callHelper(H_CMP, "cmp", "(L" + OBJ + ";L" + OBJ + ";I)I");
        mv.visitVarInsn(Opcodes.ISTORE, N);
        Label handBack = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, N);
        mv.visitJumpInsn(Opcodes.IFLT, handBack);
        mv.visitVarInsn(Opcodes.ILOAD, N);
        branch(i, a == 0 ? Opcodes.IFNE : Opcodes.IFEQ, i + 2);
        jumpTo(i, i + 1);
        mv.visitLabel(handBack);
        handBack(i);
    }

    private void forLoop(int i, int a, int target) {
        setPc(i + 1);
        mv.visitVarInsn(Opcodes.ALOAD, THIS);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        push(a);
        callHelper(H_FOR, "forLoop", "(L" + HOST + ";L" + FRAME + ";I)Z");
        Label exit = new Label();
        mv.visitJumpInsn(Opcodes.IFEQ, exit);
        jumpTo(i, target);
        mv.visitLabel(exit);
        jumpTo(i, i + 1);
    }

    // TAILCALL in a directly called function (from the interpreter it's handed back, like RETURN); see the tail helper
    private void tailCall(int i, int a, int b) {
        Label handBack = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, DIRECT);
        mv.visitJumpInsn(Opcodes.IFEQ, handBack);
        setPc(i + 1);
        mv.visitVarInsn(Opcodes.ALOAD, THIS);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        push(a);
        push(b);
        callHelper(H_TAIL, "tail", "(L" + HOST + ";L" + FRAME + ";II)I");
        mv.visitVarInsn(Opcodes.ISTORE, N);
        mv.visitVarInsn(Opcodes.ILOAD, N);
        push(TAIL_HAND_BACK);
        mv.visitJumpInsn(Opcodes.IF_ICMPEQ, handBack);
        mv.visitVarInsn(Opcodes.ILOAD, N);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(handBack);
        handBack(i);
    }

    // A helper's answer is on the stack: null hands instruction i back, anything else goes to register a
    private void storeOrHandBack(int i, int a) {
        mv.visitVarInsn(Opcodes.ASTORE, X);
        Label handBack = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, X);
        mv.visitJumpInsn(Opcodes.IFNULL, handBack);
        set(a, () -> mv.visitVarInsn(Opcodes.ALOAD, X));
        jumpTo(i, i + 1);
        mv.visitLabel(handBack);
        handBack(i);
    }

    private void callHelper(int helper, String name, String desc) {
        helpers.set(helper);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, OWN, name, desc, false);
    }

    private boolean inPiece(int target) {
        return target >= segStart && target < segEnd;
    }

    // Returned by tail when nothing changed and the interpreter should do the TAILCALL
    private static final int TAIL_HAND_BACK = -2;

    private void emitHelpers() {
        for (int h = helpers.nextSetBit(0); h >= 0; h = helpers.nextSetBit(h + 1)) {
            switch (h) {
                case H_CALL -> helperCall();
                case H_TAIL -> helperTail();
                case H_RET -> helperRet();
                case H_FOR -> helperFor();
                case H_ARITH -> helperArith();
                case H_CMP -> helperCmp();
                case H_CONCAT -> helperConcat();
                case H_LEN -> helperLen();
                case H_UNM -> helperUnm();
                case H_RESET -> helperReset();
                case H_TFOR -> helperTfor();
                default -> throw new IllegalStateException("helper " + h);
            }
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
    }

    private void begin(String name, String desc) {
        mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, name, desc, null, null);
        mv.visitCode();
    }

    // Helper locals: this 0, thread 1 (T), frame 2 (CF), then the int operands from 3

    // cf.get(local + plus)
    private void getAt(int local, int plus) {
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, local);
        if (plus != 0) {
            push(plus);
            mv.visitInsn(Opcodes.IADD);
        }
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "get", "(I)L" + OBJ + ";", false);
    }

    // cf.localBase + a + plus
    private void localBase(int aLocal, int plus) {
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "localBase", "I");
        mv.visitVarInsn(Opcodes.ILOAD, aLocal);
        mv.visitInsn(Opcodes.IADD);
        if (plus != 0) {
            push(plus);
            mv.visitInsn(Opcodes.IADD);
        }
    }

    // Argument or result count: b - 1, or "up to top" (top - (a + extra)) when b == 0
    private void count(int aLocal, int bLocal, int extra) {
        Label upToTop = new Label(), done = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, bLocal);
        mv.visitJumpInsn(Opcodes.IFEQ, upToTop);
        mv.visitVarInsn(Opcodes.ILOAD, bLocal);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.ISUB);
        mv.visitJumpInsn(Opcodes.GOTO, done);
        mv.visitLabel(upToTop);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "getTop", "()I", false);
        mv.visitVarInsn(Opcodes.ILOAD, aLocal);
        mv.visitInsn(Opcodes.ISUB);
        if (extra != 0) {
            push(extra);
            mv.visitInsn(Opcodes.ISUB);
        }
        mv.visitLabel(done);
    }

    // As the interpreter's CALL before the call itself: top for a fixed argument count, restoreTop from c
    private void callSetup(int aLocal, int bLocal, int cLocal) {
        Label noTop = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, bLocal);
        mv.visitJumpInsn(Opcodes.IFEQ, noTop);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, aLocal);
        mv.visitVarInsn(Opcodes.ILOAD, bLocal);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "setTop", "(I)V", false);
        mv.visitLabel(noTop);
        Label zero = new Label(), set = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, cLocal);
        mv.visitJumpInsn(Opcodes.IFEQ, zero);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitJumpInsn(Opcodes.GOTO, set);
        mv.visitLabel(zero);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitLabel(set);
        mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "restoreTop", "Z");
    }

    // After a call with a fixed result count (c != 0): top back to the prototype's stack size
    private void restoreStack(int cLocal) {
        Label keep = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, cLocal);
        mv.visitJumpInsn(Opcodes.IFEQ, keep);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "closure", "L" + LCLOSURE + ";");
        mv.visitFieldInsn(Opcodes.GETFIELD, LCLOSURE, "prototype", "L" + PROTO + ";");
        mv.visitFieldInsn(Opcodes.GETFIELD, PROTO, "maxStacksize", "I");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "setTop", "(I)V", false);
        mv.visitLabel(keep);
    }

    /**
     * call(t, cf, a, b, c): CALL, true when done. A Java function is called as the interpreter calls it. A compiled
     * Lua function gets its frame pushed as the interpreter does (but with fromLua false) and runs straight away; if
     * it hands back, the interpreter finishes it in a nested luaMainloop, which returns at the callee's RETURN because
     * of fromLua false. That's only on the main coroutine (a yield can't cross these Java frames) and below
     * MAX_DIRECT_DEPTH. Everything else returns false before anything changed.
     */
    private void helperCall() {
        begin("call", "(L" + HOST + ";L" + FRAME + ";III)Z");
        // fn is the sixth argument of callLua, the same slot
        final int a = 3, b = 4, c = 5, fn = 6, callee = 7, jit = 8, ex = 9;
        Label luaCall = new Label();
        Label no = new Label();
        getAt(a, 0);
        mv.visitVarInsn(Opcodes.ASTORE, fn);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, JFN);
        mv.visitJumpInsn(Opcodes.IFEQ, luaCall);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, "se/krka/kahlua/stdlib/CoroutineLib");
        mv.visitJumpInsn(Opcodes.IFNE, no);
        callSetup(a, b, c);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.CHECKCAST, JFN);
        localBase(a, 1);
        localBase(a, 0);
        count(a, b, 1);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, HOST, "callJava", "(L" + JFN + ";III)I", false);
        mv.visitInsn(Opcodes.POP);
        restoreStack(c);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);

        mv.visitLabel(luaCall);
        mv.visitVarInsn(Opcodes.ALOAD, THIS);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        mv.visitVarInsn(Opcodes.ILOAD, b);
        mv.visitVarInsn(Opcodes.ILOAD, c);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, OWN, "callLua", "(L" + HOST + ";L" + FRAME + ";IIIL" + OBJ + ";)Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(no);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        // Its own method so call stays under HotSpot's inlining size (FreqInlineSize, 325 bytes)
        begin("callLua", "(L" + HOST + ";L" + FRAME + ";IIIL" + OBJ + ";)Z");
        no = new Label();
        // Read on every call so the setting applies to functions already compiled
        mv.visitFieldInsn(Opcodes.GETSTATIC, "com/pzoptimizer/LuaJit", "directCalls", "Z");
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, LCLOSURE);
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.CHECKCAST, LCLOSURE);
        mv.visitFieldInsn(Opcodes.GETFIELD, LCLOSURE, "prototype", "L" + PROTO + ";");
        mv.visitFieldInsn(Opcodes.GETFIELD, PROTO, "pzoJit", "L" + OBJ + ";");
        mv.visitVarInsn(Opcodes.ASTORE, jit);
        mv.visitVarInsn(Opcodes.ALOAD, jit);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, FN);
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaJit", "depth", "()I", false);
        push(LuaJit.MAX_DIRECT_DEPTH);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, no);
        coroutine();
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "coroutine", "L" + COROUTINE + ";");
        mv.visitJumpInsn(Opcodes.IF_ACMPNE, no);
        coroutine();
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "getParent", "()L" + COROUTINE + ";", false);
        mv.visitJumpInsn(Opcodes.IFNONNULL, no);

        // As the interpreter's CALL up to the frame push
        callSetup(a, b, c);
        coroutine();
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.CHECKCAST, LCLOSURE);
        mv.visitInsn(Opcodes.ACONST_NULL);
        localBase(a, 1);
        localBase(a, 0);
        count(a, b, 1);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "canYield", "Z");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "pushNewCallFrame",
            "(L" + LCLOSURE + ";L" + JFN + ";IIIZZ)L" + FRAME + ";", false);
        mv.visitVarInsn(Opcodes.ASTORE, callee);
        mv.visitVarInsn(Opcodes.ALOAD, callee);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "init", "()V", false);
        depth(1);

        Label runStart = new Label(), runEnd = new Label(), runFailed = new Label();
        Label nestStart = new Label(), nestEnd = new Label(), nestFailed = new Label(), done = new Label();
        mv.visitTryCatchBlock(runStart, runEnd, runFailed, "java/lang/Throwable");
        mv.visitTryCatchBlock(nestStart, nestEnd, nestFailed, "java/lang/Throwable");
        mv.visitLabel(runStart);
        mv.visitVarInsn(Opcodes.ALOAD, jit);
        mv.visitTypeInsn(Opcodes.CHECKCAST, FN);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, callee);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, FN, "run", RUN, true);
        mv.visitLabel(runEnd);
        mv.visitJumpInsn(Opcodes.IFNE, done);
        // The callee handed back: the interpreter finishes it
        mv.visitLabel(nestStart);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, HOST, "luaMainloop", "()V", false);
        mv.visitLabel(nestEnd);
        mv.visitLabel(done);
        depth(-1);
        restoreStack(c);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);

        // Thrown by the callee's compiled code: nothing caught it for that frame yet
        mv.visitLabel(runFailed);
        mv.visitVarInsn(Opcodes.ASTORE, ex);
        depth(-1);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, ex);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Throwable");
        mv.visitVarInsn(Opcodes.ALOAD, callee);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaJit", "calleeFailed",
            "(L" + HOST + ";Ljava/lang/Throwable;L" + FRAME + ";)Ljava/lang/Throwable;", false);
        mv.visitInsn(Opcodes.ATHROW);
        // Thrown out of the nested luaMainloop: its catch already handled the callee's frames
        mv.visitLabel(nestFailed);
        mv.visitVarInsn(Opcodes.ASTORE, ex);
        depth(-1);
        mv.visitVarInsn(Opcodes.ALOAD, ex);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Throwable");
        mv.visitInsn(Opcodes.ATHROW);

        mv.visitLabel(no);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
    }

    /**
     * tail(t, cf, a, b): the interpreter's TAILCALL steps. Arguments move down to returnBase, then a Java function is
     * called and this frame popped (its fromLua is false, so the interpreter would return here too), or the frame is
     * reused for a Lua function. That one runs straight away if it's compiled; if not, or when the Java stack is deep,
     * the frame is left at pc 0 and returning 0 makes the caller's nested luaMainloop run it. Callable tables and the
     * coroutine library return TAIL_HAND_BACK before anything changed.
     */
    private void helperTail() {
        begin("tail", "(L" + HOST + ";L" + FRAME + ";II)I");
        final int a = 3, b = 4, fn = 5, jit = 6, count = 7, ex = 8;
        Label luaTail = new Label(), interp = new Label(), no = new Label();
        getAt(a, 0);
        mv.visitVarInsn(Opcodes.ASTORE, fn);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, JFN);
        mv.visitJumpInsn(Opcodes.IFEQ, luaTail);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, "se/krka/kahlua/stdlib/CoroutineLib");
        mv.visitJumpInsn(Opcodes.IFNE, no);
        tailArgs(a, b, count);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.CHECKCAST, JFN);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "returnBase", "I");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "returnBase", "I");
        mv.visitVarInsn(Opcodes.ILOAD, count);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, HOST, "callJava", "(L" + JFN + ";III)I", false);
        mv.visitInsn(Opcodes.POP);
        coroutine();
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "popCallFrame", "()V", false);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);

        mv.visitLabel(luaTail);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, LCLOSURE);
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        tailArgs(a, b, count);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "returnBase", "I");
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "localBase", "I");
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, count);
        mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "nArguments", "I");
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.CHECKCAST, LCLOSURE);
        mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "closure", "L" + LCLOSURE + ";");
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "init", "()V", false);
        mv.visitVarInsn(Opcodes.ALOAD, fn);
        mv.visitTypeInsn(Opcodes.CHECKCAST, LCLOSURE);
        mv.visitFieldInsn(Opcodes.GETFIELD, LCLOSURE, "prototype", "L" + PROTO + ";");
        mv.visitFieldInsn(Opcodes.GETFIELD, PROTO, "pzoJit", "L" + OBJ + ";");
        mv.visitVarInsn(Opcodes.ASTORE, jit);
        mv.visitVarInsn(Opcodes.ALOAD, jit);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, FN);
        mv.visitJumpInsn(Opcodes.IFEQ, interp);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaJit", "depth", "()I", false);
        push(LuaJit.MAX_DIRECT_DEPTH);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, interp);
        depth(1);
        Label runStart = new Label(), runEnd = new Label(), runFailed = new Label();
        mv.visitTryCatchBlock(runStart, runEnd, runFailed, "java/lang/Throwable");
        mv.visitLabel(runStart);
        mv.visitVarInsn(Opcodes.ALOAD, jit);
        mv.visitTypeInsn(Opcodes.CHECKCAST, FN);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, FN, "run", RUN, true);
        mv.visitLabel(runEnd);
        mv.visitVarInsn(Opcodes.ISTORE, count);
        depth(-1);
        mv.visitVarInsn(Opcodes.ILOAD, count);
        mv.visitInsn(Opcodes.IRETURN);
        // The frame is the same one call pushed, so its handler reports the error for it as usual
        mv.visitLabel(runFailed);
        mv.visitVarInsn(Opcodes.ASTORE, ex);
        depth(-1);
        mv.visitVarInsn(Opcodes.ALOAD, ex);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Throwable");
        mv.visitInsn(Opcodes.ATHROW);
        mv.visitLabel(interp);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);

        mv.visitLabel(no);
        push(TAIL_HAND_BACK);
        mv.visitInsn(Opcodes.IRETURN);
    }

    // The interpreter's TAILCALL up to the call: close upvalues, count = argument count, arguments (with the function)
    // moved down to returnBase
    private void tailArgs(int a, int b, int count) {
        coroutine();
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "localBase", "I");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "closeUpvalues", "(I)V", false);
        count(a, b, 1);
        mv.visitVarInsn(Opcodes.ISTORE, count);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "restoreTop", "Z");
        coroutine();
        localBase(a, 0);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "returnBase", "I");
        mv.visitVarInsn(Opcodes.ILOAD, count);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "stackCopy", "(III)V", false);
        coroutine();
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "returnBase", "I");
        mv.visitVarInsn(Opcodes.ILOAD, count);
        mv.visitInsn(Opcodes.IADD);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "setTop", "(I)V", false);
    }

    // ret(t, cf, a, b): RETURN of a directly called function, as the interpreter's RETURN
    private void helperRet() {
        begin("ret", "(L" + HOST + ";L" + FRAME + ";II)V");
        final int a = 3, b = 4, count = 5;
        coroutine();
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "localBase", "I");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "closeUpvalues", "(I)V", false);
        count(a, b, 0);
        mv.visitVarInsn(Opcodes.ISTORE, count);
        coroutine();
        localBase(a, 0);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "returnBase", "I");
        mv.visitVarInsn(Opcodes.ILOAD, count);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "stackCopy", "(III)V", false);
        coroutine();
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitFieldInsn(Opcodes.GETFIELD, FRAME, "returnBase", "I");
        mv.visitVarInsn(Opcodes.ILOAD, count);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "setTop", "(I)V", false);
        coroutine();
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, COROUTINE, "popCallFrame", "()V", false);
        mv.visitInsn(Opcodes.RETURN);
    }

    // forLoop(t, cf, a): FORLOOP exactly as the interpreter. iter += step, store it, then true (copy it to a + 3, jump
    // back) or false (clear from a, fall through)
    private void helperFor() {
        begin("forLoop", "(L" + HOST + ";L" + FRAME + ";I)Z");
        final int a = 3, iter = 4, limit = 6, step = 8, boxed = 10;
        getAt(a, 0);
        fromDouble();
        mv.visitVarInsn(Opcodes.DSTORE, iter);
        getAt(a, 1);
        fromDouble();
        mv.visitVarInsn(Opcodes.DSTORE, limit);
        getAt(a, 2);
        fromDouble();
        mv.visitVarInsn(Opcodes.DSTORE, step);
        mv.visitVarInsn(Opcodes.DLOAD, iter);
        mv.visitVarInsn(Opcodes.DLOAD, step);
        mv.visitInsn(Opcodes.DADD);
        mv.visitInsn(Opcodes.DUP2);
        mv.visitVarInsn(Opcodes.DSTORE, iter);
        toDouble();
        mv.visitVarInsn(Opcodes.ASTORE, boxed);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        mv.visitVarInsn(Opcodes.ALOAD, boxed);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "set", "(IL" + OBJ + ";)V", false);

        Label negative = new Label(), exit = new Label(), cont = new Label();
        // step > 0.0 (NaN is not)
        mv.visitVarInsn(Opcodes.DLOAD, step);
        mv.visitInsn(Opcodes.DCONST_0);
        mv.visitInsn(Opcodes.DCMPL);
        mv.visitJumpInsn(Opcodes.IFLE, negative);
        // exit when !(iter <= end)
        mv.visitVarInsn(Opcodes.DLOAD, iter);
        mv.visitVarInsn(Opcodes.DLOAD, limit);
        mv.visitInsn(Opcodes.DCMPG);
        mv.visitJumpInsn(Opcodes.IFGT, exit);
        mv.visitJumpInsn(Opcodes.GOTO, cont);
        mv.visitLabel(negative);
        // exit when !(iter >= end)
        mv.visitVarInsn(Opcodes.DLOAD, iter);
        mv.visitVarInsn(Opcodes.DLOAD, limit);
        mv.visitInsn(Opcodes.DCMPL);
        mv.visitJumpInsn(Opcodes.IFLT, exit);
        mv.visitLabel(cont);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ALOAD, boxed);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "set", "(IL" + OBJ + ";)V", false);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(exit);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "clearFromIndex", "(I)V", false);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
    }

    // arith(t, x, y, op): primitiveMath when both are Double, else null
    private void helperArith() {
        begin("arith", "(L" + HOST + ";L" + OBJ + ";L" + OBJ + ";I)L" + OBJ + ";");
        final int x = 2, y = 3, op = 4;
        Label no = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, DBL);
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        mv.visitVarInsn(Opcodes.ALOAD, y);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, DBL);
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.CHECKCAST, DBL);
        mv.visitVarInsn(Opcodes.ALOAD, y);
        mv.visitTypeInsn(Opcodes.CHECKCAST, DBL);
        mv.visitVarInsn(Opcodes.ILOAD, op);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, HOST, "primitiveMath", "(L" + DBL + ";L" + DBL + ";I)L" + DBL + ";", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(no);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
    }

    // cmp(x, y, op): EQ/LT/LE for Double/Double and String/String, EQ on the very same object; else -1
    private void helperCmp() {
        begin("cmp", "(L" + OBJ + ";L" + OBJ + ";I)I");
        final int x = 1, y = 2, op = 3, dx = 4, dy = 6, order = 8;
        Label notDoubles = new Label(), notStrings = new Label(), lt = new Label(), le = new Label(), yes = new Label(),
            no = new Label(), handBack = new Label(), sLt = new Label(), sLe = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, DBL);
        mv.visitJumpInsn(Opcodes.IFEQ, notDoubles);
        mv.visitVarInsn(Opcodes.ALOAD, y);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, DBL);
        mv.visitJumpInsn(Opcodes.IFEQ, notDoubles);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        fromDouble();
        mv.visitVarInsn(Opcodes.DSTORE, dx);
        mv.visitVarInsn(Opcodes.ALOAD, y);
        fromDouble();
        mv.visitVarInsn(Opcodes.DSTORE, dy);
        mv.visitVarInsn(Opcodes.ILOAD, op);
        push(EQ);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, lt);
        mv.visitVarInsn(Opcodes.DLOAD, dx);
        mv.visitVarInsn(Opcodes.DLOAD, dy);
        mv.visitInsn(Opcodes.DCMPL);
        mv.visitJumpInsn(Opcodes.IFEQ, yes);
        mv.visitJumpInsn(Opcodes.GOTO, no);
        mv.visitLabel(lt);
        mv.visitVarInsn(Opcodes.ILOAD, op);
        push(LT);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, le);
        mv.visitVarInsn(Opcodes.DLOAD, dx);
        mv.visitVarInsn(Opcodes.DLOAD, dy);
        mv.visitInsn(Opcodes.DCMPG);
        mv.visitJumpInsn(Opcodes.IFLT, yes);
        mv.visitJumpInsn(Opcodes.GOTO, no);
        mv.visitLabel(le);
        mv.visitVarInsn(Opcodes.DLOAD, dx);
        mv.visitVarInsn(Opcodes.DLOAD, dy);
        mv.visitInsn(Opcodes.DCMPG);
        mv.visitJumpInsn(Opcodes.IFLE, yes);
        mv.visitJumpInsn(Opcodes.GOTO, no);

        mv.visitLabel(notDoubles);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/lang/String");
        mv.visitJumpInsn(Opcodes.IFEQ, notStrings);
        mv.visitVarInsn(Opcodes.ALOAD, y);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/lang/String");
        mv.visitJumpInsn(Opcodes.IFEQ, notStrings);
        mv.visitVarInsn(Opcodes.ILOAD, op);
        push(EQ);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, sLt);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitVarInsn(Opcodes.ALOAD, y);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, OBJ, "equals", "(L" + OBJ + ";)Z", false);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(sLt);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
        mv.visitVarInsn(Opcodes.ALOAD, y);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "compareTo", "(Ljava/lang/String;)I", false);
        mv.visitVarInsn(Opcodes.ISTORE, order);
        mv.visitVarInsn(Opcodes.ILOAD, op);
        push(LT);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, sLe);
        mv.visitVarInsn(Opcodes.ILOAD, order);
        mv.visitJumpInsn(Opcodes.IFLT, yes);
        mv.visitJumpInsn(Opcodes.GOTO, no);
        mv.visitLabel(sLe);
        mv.visitVarInsn(Opcodes.ILOAD, order);
        mv.visitJumpInsn(Opcodes.IFLE, yes);
        mv.visitJumpInsn(Opcodes.GOTO, no);

        mv.visitLabel(notStrings);
        // The same object is equal without looking at metatables
        mv.visitVarInsn(Opcodes.ILOAD, op);
        push(EQ);
        mv.visitJumpInsn(Opcodes.IF_ICMPNE, handBack);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitVarInsn(Opcodes.ALOAD, y);
        mv.visitJumpInsn(Opcodes.IF_ACMPEQ, yes);
        mv.visitLabel(handBack);
        mv.visitInsn(Opcodes.ICONST_M1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(yes);
        mv.visitInsn(Opcodes.ICONST_1);
        mv.visitInsn(Opcodes.IRETURN);
        mv.visitLabel(no);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
    }

    // concat(t, cf, b, c): every operand a string or number joins their rawTostring in order, as the interpreter;
    // anything else (__concat, nil, tables) is null
    private void helperConcat() {
        begin("concat", "(L" + HOST + ";L" + FRAME + ";II)L" + OBJ + ";");
        final int b = 3, c = 4, k = 5, sb = 6;
        Label check = new Label(), build = new Label(), append = new Label(), done = new Label(), no = new Label();
        mv.visitVarInsn(Opcodes.ILOAD, b);
        mv.visitVarInsn(Opcodes.ISTORE, k);
        mv.visitLabel(check);
        mv.visitVarInsn(Opcodes.ILOAD, k);
        mv.visitVarInsn(Opcodes.ILOAD, c);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, build);
        getAt(k, 0);
        rawTostring();
        mv.visitJumpInsn(Opcodes.IFNULL, no);
        mv.visitIincInsn(k, 1);
        mv.visitJumpInsn(Opcodes.GOTO, check);
        mv.visitLabel(build);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitFieldInsn(Opcodes.GETFIELD, HOST, "concatBuffer", "Ljava/lang/StringBuilder;");
        mv.visitInsn(Opcodes.DUP);
        mv.visitVarInsn(Opcodes.ASTORE, sb);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "setLength", "(I)V", false);
        mv.visitVarInsn(Opcodes.ILOAD, b);
        mv.visitVarInsn(Opcodes.ISTORE, k);
        mv.visitLabel(append);
        mv.visitVarInsn(Opcodes.ILOAD, k);
        mv.visitVarInsn(Opcodes.ILOAD, c);
        mv.visitJumpInsn(Opcodes.IF_ICMPGT, done);
        mv.visitVarInsn(Opcodes.ALOAD, sb);
        getAt(k, 0);
        rawTostring();
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
            "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitIincInsn(k, 1);
        mv.visitJumpInsn(Opcodes.GOTO, append);
        mv.visitLabel(done);
        mv.visitVarInsn(Opcodes.ALOAD, sb);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString", "()Ljava/lang/String;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(no);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
    }

    // len(x): # of a table or string, else null
    private void helperLen() {
        begin("len", "(L" + OBJ + ";)L" + OBJ + ";");
        final int x = 1;
        Label notTable = new Label(), no = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, TABLE);
        mv.visitJumpInsn(Opcodes.IFEQ, notTable);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.CHECKCAST, TABLE);
        mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, TABLE, "len", "()I", true);
        mv.visitInsn(Opcodes.I2L);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "toDouble", "(J)Ljava/lang/Double;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(notTable);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, "java/lang/String");
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        mv.visitVarInsn(Opcodes.ALOAD, x);
        mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String");
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/String", "length", "()I", false);
        mv.visitInsn(Opcodes.I2L);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "toDouble", "(J)Ljava/lang/Double;", false);
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(no);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
    }

    // unm(x): -x for a Double, else null
    private void helperUnm() {
        begin("unm", "(L" + OBJ + ";)L" + OBJ + ";");
        Label no = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        mv.visitTypeInsn(Opcodes.INSTANCEOF, DBL);
        mv.visitJumpInsn(Opcodes.IFEQ, no);
        mv.visitVarInsn(Opcodes.ALOAD, 1);
        fromDouble();
        mv.visitInsn(Opcodes.DNEG);
        toDouble();
        mv.visitInsn(Opcodes.ARETURN);
        mv.visitLabel(no);
        mv.visitInsn(Opcodes.ACONST_NULL);
        mv.visitInsn(Opcodes.ARETURN);
    }

    // reset(t): the interpreter checks KahluaThread.reset every instruction; backward jumps check it here
    private void helperReset() {
        begin("reset", "(L" + HOST + ";)V");
        Label ok = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitFieldInsn(Opcodes.GETFIELD, HOST, "reset", "Z");
        mv.visitJumpInsn(Opcodes.IFEQ, ok);
        mv.visitTypeInsn(Opcodes.NEW, "java/lang/RuntimeException");
        mv.visitInsn(Opcodes.DUP);
        mv.visitLdcInsn("lua was reset");
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/RuntimeException", "<init>", "(Ljava/lang/String;)V", false);
        mv.visitInsn(Opcodes.ATHROW);
        mv.visitLabel(ok);
        mv.visitInsn(Opcodes.RETURN);
    }

    // tfor(t, cf, a, c): TFORLOOP as the interpreter: copy iterator, state and control up, call the iterator (call(2)
    // nests exactly as it does there); returns the first result
    private void helperTfor() {
        begin("tfor", "(L" + HOST + ";L" + FRAME + ";II)L" + OBJ + ";");
        final int a = 3, c = 4;
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        push(6);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "setTop", "(I)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitInsn(Opcodes.IADD);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "stackCopy", "(III)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitInsn(Opcodes.ICONST_2);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, HOST, "call", "(I)I", false);
        mv.visitInsn(Opcodes.POP);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitVarInsn(Opcodes.ILOAD, a);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitInsn(Opcodes.IADD);
        mv.visitVarInsn(Opcodes.ILOAD, c);
        mv.visitInsn(Opcodes.IADD);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "clearFromIndex", "(I)V", false);
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "setPrototypeStacksize", "()V", false);
        getAt(a, 3);
        mv.visitInsn(Opcodes.ARETURN);
    }

    private void depth(int delta) {
        push(delta);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/pzoptimizer/LuaJit", "addDepth", "(I)V", false);
    }

    private void coroutine() {
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitFieldInsn(Opcodes.GETFIELD, HOST, "currentCoroutine", "L" + COROUTINE + ";");
    }

    // Conditional jump to instruction target (with the reset check on backward jumps)
    private void branch(int from, int ifOpcode, int target) {
        if (target <= from || target >= n || !inPiece(target)) {
            Label no = new Label();
            mv.visitJumpInsn(invert(ifOpcode), no);
            jumpTo(from, target);
            mv.visitLabel(no);
        } else {
            mv.visitJumpInsn(ifOpcode, at[target]);
        }
    }

    private static int invert(int ifOpcode) {
        return switch (ifOpcode) {
            case Opcodes.IFEQ -> Opcodes.IFNE;
            case Opcodes.IFNE -> Opcodes.IFEQ;
            default -> throw new IllegalArgumentException("op " + ifOpcode);
        };
    }

    // GOTO instruction target. Backward jumps check KahluaThread.reset, which the interpreter checks every
    // instruction; a target outside the function hands back to the interpreter, one in another piece returns CONTINUE.
    private void jumpTo(int from, int target) {
        if (target < 0 || target >= n) {
            mv.visitVarInsn(Opcodes.ALOAD, CF);
            push(Math.max(0, Math.min(target, n)));
            mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "pc", "I");
            mv.visitJumpInsn(Opcodes.GOTO, end);
            return;
        }
        if (target <= from) {
            mv.visitVarInsn(Opcodes.ALOAD, THIS);
            mv.visitVarInsn(Opcodes.ALOAD, T);
            callHelper(H_RESET, "reset", "(L" + HOST + ";)V");
        }
        if (!inPiece(target)) {
            setPc(target);
            push(CONTINUE);
            mv.visitInsn(Opcodes.IRETURN);
            return;
        }
        mv.visitJumpInsn(Opcodes.GOTO, at[target]);
    }

    // pc = i and return: luaMainloop fetches and executes instruction i itself
    private void handBack(int i) {
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        push(i);
        mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "pc", "I");
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitInsn(Opcodes.IRETURN);
    }

    private void setPc(int pc) {
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        push(pc);
        mv.visitFieldInsn(Opcodes.PUTFIELD, FRAME, "pc", "I");
    }

    private void get(int reg) {
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        push(reg);
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "get", "(I)L" + OBJ + ";", false);
    }

    private void set(int reg, Runnable value) {
        mv.visitVarInsn(Opcodes.ALOAD, CF);
        push(reg);
        value.run();
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, FRAME, "set", "(IL" + OBJ + ";)V", false);
    }

    // Register or constant, as getRegisterOrConstant
    private void rk(int x) {
        if (x >= 256) constant(x - 256);
        else get(x);
    }

    private void constant(int index) {
        mv.visitVarInsn(Opcodes.ALOAD, K);
        push(index);
        mv.visitInsn(Opcodes.AALOAD);
    }

    private void upvalue(int index) {
        mv.visitVarInsn(Opcodes.ALOAD, CL);
        mv.visitFieldInsn(Opcodes.GETFIELD, LCLOSURE, "upvalues", "[L" + UPVAL + ";");
        push(index);
        mv.visitInsn(Opcodes.AALOAD);
    }

    private void tableget() {
        mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, HOST, "tableget", "(L" + OBJ + ";L" + OBJ + ";)L" + OBJ + ";", false);
    }

    // X[Y] with a constant key: this site's inline cache first (see LuaInlineCache), tableget when it can't answer
    private void cachedGet(int site) {
        icSites.set(site);
        Label done = new Label();
        mv.visitVarInsn(Opcodes.ALOAD, X);
        mv.visitVarInsn(Opcodes.ALOAD, Y);
        mv.visitFieldInsn(Opcodes.GETSTATIC, OWN, "ic" + site, SITE_DESC);
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, IC, "get", "(L" + OBJ + ";L" + OBJ + ";" + SITE_DESC + ")L" + OBJ + ";", false);
        mv.visitInsn(Opcodes.DUP);
        mv.visitJumpInsn(Opcodes.IFNONNULL, done);
        mv.visitInsn(Opcodes.POP);
        mv.visitVarInsn(Opcodes.ALOAD, T);
        mv.visitVarInsn(Opcodes.ALOAD, X);
        mv.visitVarInsn(Opcodes.ALOAD, Y);
        tableget();
        mv.visitLabel(done);
    }

    // One static Site per cached read, made when the class initialises
    private void emitSites() {
        if (icSites.isEmpty()) return;
        MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        clinit.visitCode();
        for (int s = icSites.nextSetBit(0); s >= 0; s = icSites.nextSetBit(s + 1)) {
            cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "ic" + s, SITE_DESC, null, null).visitEnd();
            clinit.visitTypeInsn(Opcodes.NEW, SITE);
            clinit.visitInsn(Opcodes.DUP);
            clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, SITE, "<init>", "()V", false);
            clinit.visitFieldInsn(Opcodes.PUTSTATIC, OWN, "ic" + s, SITE_DESC);
        }
        clinit.visitInsn(Opcodes.RETURN);
        clinit.visitMaxs(0, 0);
        clinit.visitEnd();
    }

    private void rawTostring() {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "rawTostring", "(L" + OBJ + ";)Ljava/lang/String;", false);
    }

    private void fromDouble() {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "fromDouble", "(L" + OBJ + ";)D", false);
    }

    private void toDouble() {
        mv.visitMethodInsn(Opcodes.INVOKESTATIC, UTIL, "toDouble", "(D)Ljava/lang/Double;", false);
    }

    private void push(int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(Opcodes.ICONST_0 + v);
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) mv.visitIntInsn(Opcodes.BIPUSH, v);
        else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) mv.visitIntInsn(Opcodes.SIPUSH, v);
        else mv.visitLdcInsn(v);
    }
}
