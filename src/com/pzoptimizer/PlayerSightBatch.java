package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Iterator;
import java.util.Set;
import zombie.GameWindow;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.LightingJNI;
import zombie.network.GameClient;
import zombie.network.GameServer;

/** Reads current lighting snapshots on FrameWorkers. Dirty squares and live LOS effects stay in the stock loop. */
public final class PlayerSightBatch {
    private static final String SELF = "com/pzoptimizer/PlayerSightBatch";
    private static final String SQUARE = "zombie/iso/IsoGridSquare";
    private static final int BLOCK = 64;

    private static final class Fields {
        static final VarHandle TICK = field("updateTick", int.class);
        static final VarHandle VIS = field("vis", byte.class);

        private static VarHandle field(String name, Class<?> type) {
            try {
                return MethodHandles.privateLookupIn(LightingJNI.JNILighting.class, MethodHandles.lookup())
                    .findVarHandle(LightingJNI.JNILighting.class, name, type);
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
    }

    private static final class Sight implements Iterator<IsoMovingObject> {
        final Iterator<IsoMovingObject> original;
        final Object[] objects;
        final IsoGridSquare[] squares;
        final LightingJNI.JNILighting[] lights;
        final byte[] visibility;
        final int player, tick;
        int index = -1;
        boolean aligned;

        Sight(Set<IsoMovingObject> list, int player, int tick) {
            original = list.iterator();
            objects = list.toArray();
            squares = new IsoGridSquare[objects.length];
            lights = new LightingJNI.JNILighting[objects.length];
            visibility = new byte[objects.length];
            this.player = player;
            this.tick = tick;
        }

        void read(int block) {
            int first = block * BLOCK;
            for (int i = first, end = Math.min(first + BLOCK, objects.length); i < end; i++) {
                if (objects[i] == null || objects[i].getClass() != IsoZombie.class) continue;
                IsoGridSquare square = ((IsoZombie) objects[i]).getCurrentSquare();
                if (square == null || square.getChunk() == null) continue;
                if (square.lighting[player] instanceof LightingJNI.JNILighting light
                    && (int) Fields.TICK.get(light) == tick) {
                    squares[i] = square;
                    lights[i] = light;
                    visibility[i] = (byte) Fields.VIS.get(light);
                }
            }
        }

        @Override public boolean hasNext() { return original.hasNext(); }

        @Override public IsoMovingObject next() {
            IsoMovingObject result = original.next();
            ++index;
            aligned = index < objects.length && objects[index] == result;
            return result;
        }

        int flags(IsoGridSquare square, int player) {
            return aligned && this.player == player && squares[index] == square
                && lights[index] == square.lighting[player] && square.getChunk() != null
                && LightingJNI.getUpdateCounter(player) == tick ? visibility[index] & 7 : -1;
        }
    }

    private PlayerSightBatch() {}

    public static Iterator<IsoMovingObject> prepare(Set<IsoMovingObject> list, IsoPlayer player) {
        if (Thread.currentThread() != GameWindow.gameThread || GameClient.client || GameServer.server
            || IsoPlayer.numPlayers != 1 || !GameCompat.chunkRendererEnabled() || list.size() < 256
            || Fields.TICK == null || Fields.VIS == null) return list.iterator();
        int index = player.getIndex();
        if (index < 0 || index >= 4) return list.iterator();
        int tick = LightingJNI.getUpdateCounter(index);
        if (tick < 0) return list.iterator();
        Sight snapshot = new Sight(list, index, tick);
        Throwable failure = FrameWorkers.run(ThreadingDiagnostics.Phase.PLAYER_SIGHT,
            (snapshot.objects.length + BLOCK - 1) / BLOCK, snapshot::read);
        if (failure == null) return snapshot;
        ThreadingDiagnostics.Phase.PLAYER_SIGHT.fallback();
        return list.iterator();
    }

    public static boolean couldSee(IsoGridSquare square, int player, Iterator<?> iterator) {
        int flags = cachedFlags(square, player, iterator);
        return flags < 0 ? square.isCouldSee(player) : (flags & 4) != 0;
    }

    public static boolean canSee(IsoGridSquare square, int player, Iterator<?> iterator) {
        int flags = cachedFlags(square, player, iterator);
        return flags < 0 ? square.isCanSee(player) : (flags & 2) != 0;
    }

    static int cachedFlags(IsoGridSquare square, int player, Iterator<?> iterator) {
        return iterator instanceof Sight sight ? sight.flags(square, player) : -1;
    }

    static boolean patch(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, "updateLOS", "()V");
        if (method == null) return false;
        int iterator = -1, reads = 0;
        for (var instruction : method.instructions.toArray()) {
            if (!(instruction instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("java/util/Set") && call.name.equals("iterator")
                && call.desc.equals("()Ljava/util/Iterator;") && call.getNext() instanceof VarInsnNode store
                && store.getOpcode() == Opcodes.ASTORE && call.getPrevious() instanceof MethodInsnNode source
                && source.owner.equals("zombie/iso/IsoCell") && source.name.equals("getObjectList")) {
                if (iterator != -1) return false;
                iterator = store.var;
                method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "prepare",
                    "(Ljava/util/Set;Lzombie/characters/IsoPlayer;)Ljava/util/Iterator;", false));
            } else if (iterator >= 0 && call.owner.equals(SQUARE) && call.desc.equals("(I)Z")
                && (call.name.equals("isCouldSee") || call.name.equals("isCanSee"))) {
                method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, iterator));
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, SELF,
                    call.name.equals("isCouldSee") ? "couldSee" : "canSee",
                    "(L" + SQUARE + ";ILjava/util/Iterator;)Z", false));
                reads++;
            }
        }
        return reads == 2;
    }
}
