package org.lwjgl.opengl;
public final class GL15 {
    public static int glGenBuffers() { return FakeDriver.gen(); }
    public static void glBindBuffer(int t, int id) { FakeDriver.bind(t, id); }
    public static void glBufferData(int t, long size, int usage) { FakeDriver.data(t, size); }
    public static boolean glUnmapBuffer(int t) { FakeDriver.at(t).mapped = null; return true; }
}
