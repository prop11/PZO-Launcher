import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.*;
import java.nio.file.*;
import java.util.*;

/** Walks PZOE's calls back from every GL 3+ function to a GlSupport.modern() check made earlier in the same method. */
public class GlGuardCheck {
    static final String SUPPORT = "com/pzoptimizer/pzoe/GlSupport";

    record Site(String method, int at) {}

    public static void main(String[] args) throws Exception {
        Map<String, List<Site>> callers = new HashMap<>();
        Map<String, Integer> guard = new HashMap<>();
        Map<String, Set<String>> direct = new TreeMap<>();
        List<Path> files;
        try (var s = Files.walk(Path.of(args[0], "com", "pzoptimizer", "pzoe"))) {
            files = s.filter(p -> p.toString().endsWith(".class")).toList();
        }
        for (Path p : files) {
            ClassNode c = new ClassNode();
            new ClassReader(Files.readAllBytes(p)).accept(c, ClassReader.SKIP_DEBUG);
            for (MethodNode m : c.methods) {
                String id = c.name + "." + m.name + m.desc;
                int at = 0;
                for (AbstractInsnNode n = m.instructions.getFirst(); n != null; n = n.getNext(), at++) {
                    if (n instanceof InvokeDynamicInsnNode d) {
                        for (Object a : d.bsmArgs) {
                            if (a instanceof com.pzoptimizer.shaded.asm.Handle h)
                                callers.computeIfAbsent(h.getOwner() + "." + h.getName() + h.getDesc(), k -> new ArrayList<>()).add(new Site(id, at));
                        }
                    }
                    if (!(n instanceof MethodInsnNode call)) continue;
                    // GpuTimer.ready() is false unless modern() was true
                    if (call.owner.equals(SUPPORT) && call.name.equals("modern")
                        || call.owner.endsWith("/GpuTimer") && call.name.equals("ready")) guard.putIfAbsent(id, at);
                    if (call.owner.matches("org/lwjgl/opengl/GL[34]\\dC?") && call.name.matches("n?gl[A-Z].*")) {
                        direct.computeIfAbsent(id, k -> new TreeSet<>()).add(call.name);
                        callers.computeIfAbsent("GL " + id, k -> new ArrayList<>()).add(new Site(id, at));
                    } else {
                        callers.computeIfAbsent(call.owner + "." + call.name + call.desc, k -> new ArrayList<>()).add(new Site(id, at));
                    }
                }
            }
        }
        int bad = 0;
        for (String id : direct.keySet()) {
            // Asks the context itself
            if (id.startsWith("com/pzoptimizer/pzoe/water/WaterWaves.createAtlas")) continue;
            String open = unguarded("GL " + id, callers, guard, new HashSet<>());
            if (open != null) {
                bad++;
                System.out.println("UNGUARDED " + id + " " + direct.get(id) + " reached from " + open);
            }
        }
        System.out.println(direct.size() + " methods call GL 3+, " + bad + " reachable without a check");
        if (direct.size() < 20) throw new AssertionError("found too few GL 3+ callers, the scan is broken");
        if (bad > 0) System.exit(1);
    }

    // The entry point that gets there with no check on the way, or null
    static String unguarded(String target, Map<String, List<Site>> callers, Map<String, Integer> guard, Set<String> seen) {
        if (!seen.add(target)) return null;
        List<Site> sites = callers.get(target);
        if (sites == null) return target;
        for (Site s : sites) {
            Integer g = guard.get(s.method);
            if (g != null && g < s.at) continue;
            String open = unguarded(s.method, callers, guard, seen);
            if (open != null) return open;
        }
        return null;
    }
}
