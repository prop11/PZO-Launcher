package org.lwjgl.opengl;
import java.nio.ByteBuffer;
public class GL15C {
    public static void glBufferData(int t, long size, int usage) { FakeDriver.data(t, size); }
    public static void glBufferSubData(int t, long offset, ByteBuffer data) { FakeDriver.sub(t, data); }
    public static int glGetBufferParameteri(int t, int name) { return (int) FakeDriver.at(t).size; }
    public static void glDeleteBuffers(int id) { FakeDriver.delete(id); }
}
