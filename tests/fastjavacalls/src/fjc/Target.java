package fjc;

import java.util.ArrayList;
import java.util.List;
import se.krka.kahlua.integration.expose.ReturnValues;

public class Target extends Base implements Iface {
    public int calls;
    public static int statics;

    public int add(int a, int b) { calls++; return a + b; }
    public long lng(long a) { calls++; return a * 3; }
    public float flt(float a) { calls++; return a / 3; }
    public double dbl(double a) { calls++; return a * 1.5; }
    public boolean negate(boolean b) { calls++; return !b; }
    public String str(String s) { calls++; return s == null ? "nil!" : s + "!"; }
    public Object obj(Object o) { calls++; return o; }
    public Number num(Number n) { calls++; return n; }
    public Integer boxed(Integer i) { calls++; return i; }
    public Double boxedD(Double d) { calls++; return d; }
    public short sh(short s) { calls++; return s; }
    public byte by(byte b) { calls++; return b; }
    public char ch(char c) { calls++; return c; }
    public char retChar() { return 'A'; }
    public short retShort() { return 7; }
    public byte retByte() { return -3; }
    public long retLong() { return 1L << 60; }
    public float retFloat() { return 0.1f; }
    public void touch() { calls++; }
    public void touch2(int a, String b) { calls += a + (b == null ? 0 : b.length()); }
    public int[] ints() { return new int[] {1, 2, 3}; }
    public String[] strs(String[] in) { calls++; return in; }
    public List<String> list() { List<String> l = new ArrayList<>(); l.add("x"); return l; }
    public Object nothing() { return null; }
    public int boom(int x) { calls++; throw new IllegalStateException("boom " + x); }
    public void boomVoid() { calls++; throw new UnsupportedOperationException("void boom"); }
    public Target self() { return this; }
    public Object hidden() { return new Hidden(); }
    public Target other(Target t) { calls++; return t; }
    public Iface asIface(Iface i) { calls++; return i; }
    public int calls() { return calls; }
    public String mix(int a, double b, float c, long d, boolean e, String f, Object g) {
        calls++;
        return a + "|" + b + "|" + c + "|" + d + "|" + e + "|" + f + "|" + g;
    }
    public String over(int a) { return "int"; }
    public String over(double a) { return "double"; }
    public String over(String a) { return "string"; }
    public String over(Object a) { return "object"; }
    public String over(Target a) { return "target"; }
    public String over(int a, int b) { return "int,int"; }
    public String over(float a, int b) { return "float,int"; }
    public String over(String a, int b) { return "string,int"; }
    public String overB(boolean a) { return "bool"; }
    public String overB(int a) { return "int"; }
    public String varargs(String... a) { return String.join(",", a); }
    public void pushes(ReturnValues rv, int a) { rv.push(a, a + 1); }
    public static int stat(int a) { statics++; return a * 10; }
    public static String statOver(int a) { return "static int"; }
    public static String statOver(String a) { return "static string"; }
    public static void statBoom() { throw new IllegalArgumentException("static boom"); }
    @Override public String abs(int a) { return "abs" + a; }
}
