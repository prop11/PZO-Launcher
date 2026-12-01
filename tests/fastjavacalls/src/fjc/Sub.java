package fjc;

public class Sub extends Target {
    @Override public int add(int a, int b) { return a + b + 100; }
    @Override public String dflt() { return "sub default"; }
}
