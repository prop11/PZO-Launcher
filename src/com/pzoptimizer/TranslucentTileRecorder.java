package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import zombie.debug.DebugOptions;
import zombie.iso.IsoChunk;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.fboRenderChunk.FBORenderCell;

/** Records the ordered square commands on workers, then replays the stock tile bodies on the game thread. */
public final class TranslucentTileRecorder {
    private static final String SELF = "com/pzoptimizer/TranslucentTileRecorder";
    private static final String CELL = "zombie/iso/fboRenderChunk/FBORenderCell";
    private static final ThreadLocal<IdentityHashMap<IsoChunk, Tape>> plans =
        ThreadLocal.withInitial(IdentityHashMap::new);
    private static final boolean serial = LaunchOptimization.TRANSLUCENT_TILE_RECORD_SERIAL.enabled();
    private static boolean failed;

    private TranslucentTileRecorder() {}

    private static final class Fields {
        static final VarHandle PLAYERS, CHUNKS;
        static {
            VarHandle players = null, chunks = null;
            try {
                var lookup = MethodHandles.lookup();
                var type = Class.forName(CELL.replace('/', '.') + "$PerPlayerData", false, FBORenderCell.class.getClassLoader());
                players = MethodHandles.privateLookupIn(FBORenderCell.class, lookup)
                    .findVarHandle(FBORenderCell.class, "perPlayerData", type.arrayType());
                chunks = MethodHandles.privateLookupIn(type, lookup)
                    .findVarHandle(type, "chunksWithTranslucentNonFloor", ArrayList.class);
            } catch (ReflectiveOperationException unavailable) {
                PZOLogger.warn("[Translucent tile recorder] Chunk lists unavailable: " + unavailable);
            }
            PLAYERS = players;
            CHUNKS = chunks;
        }
    }

    @SuppressWarnings("unchecked")
    public static void prepare(FBORenderCell cell, int player, int level) {
        var frame = plans.get();
        frame.clear();
        if (failed || ShaderPatchHost.anyLive() || ViewpointStanddownGovernor.isOwnViewActive()
                || !DebugOptions.instance.fboRenderChunk.renderTranslucentNonFloor.getValue()
                || Fields.PLAYERS == null || Fields.CHUNKS == null) return;
        try {
            var playerData = Array.get(Fields.PLAYERS.get(cell), player);
            var chunks = (ArrayList<IsoChunk>) Fields.CHUNKS.get(playerData);
            var work = new ArrayList<Tape>();
            int stride = IsoWorld.instance.getMetaGrid().getMaxX() * 256;
            for (var chunk : chunks) {
                if (chunk == null || chunk.lightingNeverDone[player] || !chunk.IsOnScreen(true)) continue;
                var levels = chunk.getRenderLevels(player);
                if (!levels.isOnScreen(level)) continue;
                var objects = levels.getCachedSquares_TranslucentNonFloor(level);
                var outlines = levels.getCachedSquares_CutawayWindowFrames(level);
                var items = levels.getCachedSquares_Items(level);
                if (objects.size() + outlines.size() + items.size() < 12) continue;
                work.add(new Tape(chunk, objects, outlines, items, stride));
            }
            if (work.size() < 4) return;
            if (serial) {
                for (var tape : work) tape.record();
            } else {
                Throwable failure = FrameWorkers.run(work.size(), index -> work.get(index).record());
                if (failure != null) {
                    failed = true;
                    PZOLogger.warn("[Translucent tile recorder] Worker failed: " + failure);
                    return;
                }
            }
            for (var tape : work) frame.put(tape.chunk, tape);
        } catch (RuntimeException | LinkageError problem) {
            frame.clear();
            failed = true;
            PZOLogger.warn("[Translucent tile recorder] Disabled: " + problem);
        }
    }

    public static ArrayList<IsoGridSquare> ordered(IsoChunk chunk, List<IsoGridSquare> objects,
            List<IsoGridSquare> outlines, List<IsoGridSquare> items) {
        Tape tape = plans.get().remove(chunk);
        if (tape == null || !tape.objects.matches(objects) || !tape.outlines.matches(outlines)
                || !tape.items.matches(items)) return null;
        return tape.ordered;
    }

    public static void clear() {
        plans.get().clear();
    }

    private record Command(IsoGridSquare square, int key) {}

    private static final class Snapshot {
        final Command[] commands;
        final int stride;
        Snapshot(List<IsoGridSquare> source, int stride) {
            this.stride = stride;
            commands = new Command[source.size()];
            for (int index = 0; index < commands.length; index++) {
                var square = source.get(index);
                commands[index] = new Command(square, square.x + square.y * stride);
            }
        }

        boolean matches(List<IsoGridSquare> current) {
            if (current.size() != commands.length) return false;
            for (int index = 0; index < commands.length; index++) {
                var square = current.get(index);
                if (square != commands[index].square || square.x + square.y * stride != commands[index].key) return false;
            }
            return true;
        }
    }

    private static final class Tape {
        final IsoChunk chunk;
        final Snapshot objects, outlines, items;
        ArrayList<IsoGridSquare> ordered;

        Tape(IsoChunk chunk, List<IsoGridSquare> objects, List<IsoGridSquare> outlines, List<IsoGridSquare> items, int stride) {
            this.chunk = chunk;
            this.objects = new Snapshot(objects, stride);
            this.outlines = new Snapshot(outlines, stride);
            this.items = new Snapshot(items, stride);
        }

        void record() {
            var seen = new IdentityHashMap<IsoGridSquare, Boolean>();
            var commands = new ArrayList<Command>(objects.commands.length + outlines.commands.length + items.commands.length);
            for (var item : items.commands) {
                commands.add(item);
                seen.put(item.square, true);
            }
            appendUnique(outlines, commands, seen);
            appendUnique(objects, commands, seen);
            commands.sort(Comparator.comparingInt(Command::key));
            ordered = new ArrayList<>(commands.size());
            for (var command : commands) ordered.add(command.square);
        }

        private static void appendUnique(Snapshot source, ArrayList<Command> commands,
                IdentityHashMap<IsoGridSquare, Boolean> seen) {
            for (var command : source.commands) {
                if (seen.put(command.square, true) == null) commands.add(command);
            }
        }
    }

    static boolean patch(ClassNode node) {
        String shader = "Lzombie/core/opengl/Shader;";
        var pass = AsmSupport.findMethod(node, "renderTranslucentObjects", "(II" + shader + shader + "J)V");
        var level = AsmSupport.findMethod(node, "renderOneLevel_Translucent", "(ILzombie/iso/IsoChunk;I)V");
        if (pass == null || level == null) return false;
        int objects = slot(level, "getCachedSquares_TranslucentNonFloor");
        int outlines = slot(level, "getCachedSquares_CutawayWindowFrames");
        int items = slot(level, "getCachedSquares_Items");
        if (objects < 0 || outlines < 0 || items < 0) return false;
        VarInsnNode start = null, store = null;
        MethodInsnNode end = null;
        for (var n : level.instructions) {
            if (n instanceof FieldInsnNode f && f.getOpcode() == Opcodes.GETFIELD && f.owner.equals(CELL)
                    && f.name.equals("tempSquares") && f.desc.equals("Ljava/util/ArrayList;")) {
                if (start != null || !(real(f.getPrevious(), false) instanceof VarInsnNode load)
                        || load.getOpcode() != Opcodes.ALOAD || load.var != 0
                        || !(real(f.getNext(), true) instanceof VarInsnNode save) || save.getOpcode() != Opcodes.ASTORE) return false;
                start = load;
                store = save;
            } else if (n instanceof MethodInsnNode call && call.name.equals("sort")
                    && (call.owner.equals("java/util/ArrayList") && call.desc.equals("(Ljava/util/Comparator;)V")
                        || call.owner.equals("com/pzoptimizer/TranslucentSort") && call.desc.equals("(Ljava/util/ArrayList;I)V"))) {
                if (end != null) return false;
                end = call;
            }
        }
        if (start == null || end == null || level.instructions.indexOf(start) >= level.instructions.indexOf(end)) return false;

        var next = new LabelNode();
        level.instructions.insert(end, next);
        var stock = new LabelNode();
        var tape = new InsnList();
        tape.add(new VarInsnNode(Opcodes.ALOAD, 2));
        tape.add(new VarInsnNode(Opcodes.ALOAD, objects));
        tape.add(new VarInsnNode(Opcodes.ALOAD, outlines));
        tape.add(new VarInsnNode(Opcodes.ALOAD, items));
        tape.add(call("ordered", "(Lzombie/iso/IsoChunk;Ljava/util/List;Ljava/util/List;Ljava/util/List;)Ljava/util/ArrayList;"));
        tape.add(new InsnNode(Opcodes.DUP));
        tape.add(new JumpInsnNode(Opcodes.IFNULL, stock));
        tape.add(new VarInsnNode(Opcodes.ASTORE, store.var));
        tape.add(new JumpInsnNode(Opcodes.GOTO, next));
        tape.add(stock);
        tape.add(new InsnNode(Opcodes.POP));
        level.instructions.insertBefore(start, tape);

        var begin = new InsnList();
        begin.add(new VarInsnNode(Opcodes.ALOAD, 0));
        begin.add(new VarInsnNode(Opcodes.ILOAD, 1));
        begin.add(new VarInsnNode(Opcodes.ILOAD, 2));
        begin.add(call("prepare", "(L" + CELL + ";II)V"));
        pass.instructions.insert(begin);
        for (var n : pass.instructions.toArray()) {
            if (n.getOpcode() == Opcodes.RETURN) pass.instructions.insertBefore(n, call("clear", "()V"));
        }
        return true;
    }

    private static int slot(MethodNode method, String accessor) {
        for (var n : method.instructions) {
            if (n instanceof MethodInsnNode call && call.name.equals(accessor)
                    && real(n.getNext(), true) instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE) return store.var;
        }
        return -1;
    }

    private static AbstractInsnNode real(AbstractInsnNode n, boolean forward) {
        while (n != null && n.getOpcode() < 0) n = forward ? n.getNext() : n.getPrevious();
        return n;
    }

    private static MethodInsnNode call(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, name, desc, false);
    }
}
