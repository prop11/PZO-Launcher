package fjc;

public interface Iface {
    default String dflt() { return "default"; }
    String abs(int a);
}
