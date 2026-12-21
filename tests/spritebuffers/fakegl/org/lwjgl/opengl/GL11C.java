package org.lwjgl.opengl;
public class GL11C {
    public static int glGetError() { return FakeDriver.error(); }
    public static String glGetString(int name) { return name == 0x1F00 ? FakeDriver.vendor : FakeDriver.renderer; }
    public static int glGetInteger(int name) { return FakeDriver.dedicatedKb; }
    public static void glGetIntegerv(int name, int[] out) {}
}
