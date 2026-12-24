package org.lwjgl.opengl;
public final class GL32 {
    public static long glFenceSync(int condition, int flags) { return 1; }
    public static int glClientWaitSync(long sync, int flags, long timeout) {
        if (FakeDriver.fenceFails) throw new IllegalStateException("fence");
        return FakeDriver.fenceResult;
    }
    public static void glDeleteSync(long sync) {}
}
