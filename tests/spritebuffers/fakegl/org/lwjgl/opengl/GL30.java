package org.lwjgl.opengl;
import java.nio.ByteBuffer;
public final class GL30 {
    public static ByteBuffer glMapBufferRange(int t, long offset, long size, int flags, ByteBuffer old) { return FakeDriver.map(t, size); }
}
