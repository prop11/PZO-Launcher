// Run: javac --release 17 -cp "bin;<game>/projectzomboid.jar" -d <out> tests/weatherpack/WeatherPackCheck.java, then java -cp "<out>;bin;<game>/projectzomboid.jar;<game>/lwjgl.jar" WeatherPackCheck
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

// Offline check: WeatherTileBatcher.pack against the old one-float-at-a-time packing, byte for byte.
public class WeatherPackCheck {
    static ByteBuffer old(ByteBuffer particles, int[] positions, int n, float u0, float v0, float u1, float v1) {
        ByteBuffer st = ByteBuffer.allocateDirect(Math.max(n * 4 * 36, 1 << 16)).order(ByteOrder.nativeOrder());
        for (int j = 0; j < n; j++) {
            int p = positions[j];
            float r = particles.getFloat(p + 32), g = particles.getFloat(p + 36), bl = particles.getFloat(p + 40), a = particles.getFloat(p + 44);
            v(st, particles.getFloat(p), particles.getFloat(p + 4), r, g, bl, a, u0, v0);
            v(st, particles.getFloat(p + 8), particles.getFloat(p + 12), r, g, bl, a, u1, v0);
            v(st, particles.getFloat(p + 16), particles.getFloat(p + 20), r, g, bl, a, u1, v1);
            v(st, particles.getFloat(p + 24), particles.getFloat(p + 28), r, g, bl, a, u0, v1);
        }
        st.flip();
        return st;
    }
    static void v(ByteBuffer s, float x, float y, float r, float g, float b, float a, float u, float v) {
        s.putFloat(x).putFloat(y).putFloat(0.0F).putFloat(r).putFloat(g).putFloat(b).putFloat(a).putFloat(u).putFloat(v);
    }
    public static void main(String[] args) throws Exception {
        Class<?> c = Class.forName("com.pzoptimizer.WeatherTileBatcher", false, WeatherPackCheck.class.getClassLoader());
        Method pack = c.getDeclaredMethod("pack", ByteBuffer.class, int[].class, int.class, float.class, float.class, float.class, float.class);
        pack.setAccessible(true);
        Random rnd = new Random(7);
        int cases = 0;
        for (int t = 0; t < 4000; t++) {
            int count = 1 + rnd.nextInt(600);
            ByteBuffer parts = (t % 3 == 0) ? ByteBuffer.allocateDirect(count * 48) : ByteBuffer.allocate(count * 48);
            parts.order(t % 2 == 0 ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < count * 12; i++) {
                float f = switch (rnd.nextInt(20)) { case 0 -> Float.NaN; case 1 -> -0.0f; case 2 -> Float.intBitsToFloat(rnd.nextInt()); default -> rnd.nextFloat() * 4000 - 2000; };
                parts.putFloat(i * 4, f);
            }
            int n = rnd.nextInt(count + 1);
            int[] pos = new int[n];
            for (int j = 0; j < n; j++) pos[j] = rnd.nextInt(count) * 48;
            float u0 = rnd.nextFloat(), v0 = rnd.nextFloat(), u1 = rnd.nextFloat(), v1 = rnd.nextFloat();
            ByteBuffer a = old(parts, pos, n, u0, v0, u1, v1);
            ByteBuffer b = (ByteBuffer) pack.invoke(null, parts, pos, n, u0, v0, u1, v1);
            if (a.remaining() != b.remaining() || b.position() != 0) throw new AssertionError("size/position differ at case " + t);
            for (int i = 0; i < a.remaining(); i++) if (a.get(i) != b.get(i)) throw new AssertionError("byte " + i + " differs at case " + t);
            if (b.order() != ByteOrder.nativeOrder()) throw new AssertionError("order");
            cases++;
        }
        // Out of range position throws like getFloat
        ByteBuffer small = ByteBuffer.allocate(48);
        try { pack.invoke(null, small, new int[] {4}, 1, 0f, 0f, 1f, 1f); throw new AssertionError("no throw"); }
        catch (java.lang.reflect.InvocationTargetException e) { if (!(e.getCause() instanceof IndexOutOfBoundsException)) throw e; }
        System.out.println("weatherpack PASS: " + cases + " random cases byte-identical, bounds throw kept");
    }
}
