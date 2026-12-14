package com.pzoptimizer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Loads FBORenderChunk from inside FBORenderLevels's transform, the way it went stock in game, then sweeps. */
public class MissedAgent {
    static volatile int chunkFresh, chunkRetransformed;

    public static void premain(String args, Instrumentation inst) throws Exception {
        var f = PZOptimAgent.class.getDeclaredField("instrumentationInstance");
        f.setAccessible(true);
        f.set(null, inst);
        MissedClasses.armed = true;
        inst.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> redefined, ProtectionDomain pd, byte[] b) {
                MissedClasses.seen(name);
                if ("zombie/iso/fboRenderChunk/FBORenderChunk".equals(name)) {
                    if (redefined == null) chunkFresh++;
                    else chunkRetransformed++;
                }
                if ("zombie/iso/fboRenderChunk/FBORenderLevels".equals(name)) {
                    try {
                        Class.forName("zombie.iso.fboRenderChunk.FBORenderChunk", false, loader);
                    } catch (Throwable ignored) {}
                }
                return null;
            }
        }, true);
    }

    public static void main(String[] a) throws Exception {
        ClassLoader l = MissedAgent.class.getClassLoader();
        Class.forName("zombie.iso.fboRenderChunk.FBORenderLevels", false, l);
        Class.forName("zombie.iso.fboRenderChunk.FBORenderChunk", false, l);
        boolean stock = chunkFresh == 0;
        System.out.println("loaded inside a transform, transformer saw it: " + (chunkFresh > 0));
        MissedClasses.sweep("test");
        System.out.println("sweep retransformed it: " + (chunkRetransformed > 0));
        int before = chunkRetransformed;
        MissedClasses.sweep("again");
        boolean once = chunkRetransformed == before;
        boolean ok = stock && chunkRetransformed > 0 && once;
        System.out.println(ok ? "PASS" : "FAIL (stock " + stock + ", retransformed " + chunkRetransformed + ", once " + once + ")");
        System.exit(ok ? 0 : 1);
    }
}
