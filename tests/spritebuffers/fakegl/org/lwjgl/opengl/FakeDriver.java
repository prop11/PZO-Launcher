package org.lwjgl.opengl;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** Enough of a driver to run the sprite buffers against: names, storage, mapping, errors and a memory limit. */
public final class FakeDriver {
    public static final class Buffer { public long size; public boolean immutable; public ByteBuffer mapped; }
    public static final GLCapabilities caps = new GLCapabilities();
    public static final Map<Integer, Buffer> buffers = new HashMap<>();
    public static final Map<Integer, Integer> bound = new HashMap<>();
    public static final ArrayDeque<Integer> errors = new ArrayDeque<>();
    public static long limit = Long.MAX_VALUE;
    public static int allocations, refuseMapAfter = Integer.MAX_VALUE, dedicatedKb;
    public static boolean fenceFails;
    public static int fenceResult = 0x911A;
    public static String vendor = "NVIDIA Corporation", renderer = "NVIDIA T400/PCIe/SSE2";
    private static int next = 1;

    static int gen() { buffers.put(next, new Buffer()); return next++; }
    static void bind(int target, int id) {
        if (id != 0 && !buffers.containsKey(id)) throw new AssertionError("bound a deleted buffer " + id);
        bound.put(target, id);
    }
    static void delete(int id) { buffers.remove(id); bound.values().removeIf(b -> b == id); }
    public static Buffer at(int target) {
        Buffer b = buffers.get(bound.getOrDefault(target, 0));
        if (b == null) throw new AssertionError("nothing bound to " + target);
        return b;
    }
    private static boolean room(Buffer b, long size) {
        long used = buffers.values().stream().mapToLong(x -> x.size).sum() - b.size;
        return used + size <= limit;
    }
    static void data(int target, long size) {
        Buffer b = at(target);
        if (b.immutable) { errors.add(0x502); return; }
        allocations++;
        b.mapped = null;
        boolean ok = room(b, size);
        b.size = ok ? size : 0;
        if (!ok) errors.add(0x505);
    }
    static void storage(int target, long size) {
        Buffer b = at(target);
        allocations++;
        if (!room(b, size)) { errors.add(0x505); return; }
        b.size = size;
        b.immutable = true;
    }
    static ByteBuffer map(int target, long size) {
        Buffer b = at(target);
        if (b.mapped != null || b.size < size || refuseMapAfter-- <= 0) { errors.add(0x502); return null; }
        return b.mapped = ByteBuffer.allocateDirect((int) size);
    }
    static void sub(int target, ByteBuffer data) {
        Buffer b = at(target);
        if (b.immutable || data.remaining() > b.size) throw new AssertionError("wrote " + data.remaining() + " bytes into " + b.size);
    }
    static int error() { return errors.isEmpty() ? 0 : errors.poll(); }
}
