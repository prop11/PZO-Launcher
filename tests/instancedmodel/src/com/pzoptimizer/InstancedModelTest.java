package com.pzoptimizer;

import java.nio.file.Files;
import java.nio.file.Path;

// Writes the instanced pair for one vert/frag input into an output folder, with the member list, or prints why not.
public class InstancedModelTest {
    public static void main(String[] a) throws Exception {
        String vert = Files.readString(Path.of(a[0])), frag = Files.readString(Path.of(a[1]));
        Path out = Path.of(a[2]);
        Files.createDirectories(out);
        InstancedModelShader.Result r = InstancedModelShader.generate(vert, frag);
        if (r.failure != null) {
            System.out.println("UNSUPPORTED " + r.failure);
            System.exit(2);
        }
        Files.writeString(out.resolve("inst.vert"), r.vert);
        Files.writeString(out.resolve("inst.frag"), r.frag);
        StringBuilder m = new StringBuilder();
        for (InstancedModelShader.Member x : r.members) {
            // ZombieModelBatch seeds these into each zombie's block; one it can't read would start at zero
            if (x.initial != null && x.length == 0 && InstancedModelShader.parseInitial(x.initial) == null) {
                System.out.println("UNREADABLE default " + x.name + " = " + x.initial);
                System.exit(3);
            }
        }
        for (InstancedModelShader.Member x : r.members) m.append(x.decl()).append(x.initial == null ? "" : " = " + x.initial).append('\n');
        Files.writeString(out.resolve("members.txt"), m.toString());
        System.out.println("generated " + r.members.size() + " members");
    }
}
