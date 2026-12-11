package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.LdcInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.util.List;

/**
 * Hosting a game starts the server as its own java process (CoopMaster.launchServer) with a hand-built command line:
 * classpath, heap and GC only, main class zombie.network.GameServer. No agent ever loads there, so none of PZO's
 * server-side fixes (the modded outfit preload, for one) ran in hosted games. I swap the main class for
 * CoopServerEntrypoint, which loads the agent the same way the client did, and pass along the flags it needs.
 */
public final class CoopServerLaunch {
    static final String COOP_MASTER = "zombie/network/CoopMaster";
    static final String STOCK_MAIN = "zombie.network.GameServer";
    static final String PZO_MAIN = "com.pzoptimizer.CoopServerEntrypoint";
    static final String COOP_PROPERTY = "pzo.coopServer";
    private static final String CLASSPATH_ARG = "-Djava.class.path=";
    private static final String DYNAMIC_AGENTS = "-XX:+EnableDynamicAgentLoading";

    private CoopServerLaunch() {}

    static boolean patch(ClassNode node) {
        MethodNode launch = AsmSupport.findMethod(node, "launchServer", "(Ljava/lang/String;Ljava/lang/String;IZ)V");
        if (launch == null) return false;

        LdcInsnNode mainClass = null;
        for (AbstractInsnNode instruction : launch.instructions) {
            if (instruction instanceof LdcInsnNode ldc && STOCK_MAIN.equals(ldc.cst)) {
                if (mainClass != null) return false;
                mainClass = ldc;
            }
        }
        if (mainClass == null) return false;
        // command.add("zombie.network.GameServer"): the list load sits right before the constant
        if (!(mainClass.getPrevious() instanceof VarInsnNode list) || list.getOpcode() != Opcodes.ALOAD) return false;
        if (!(mainClass.getNext() instanceof MethodInsnNode add) || !add.name.equals("add")) return false;

        InsnList pick = new InsnList();
        pick.add(new VarInsnNode(Opcodes.ALOAD, list.var));
        pick.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/CoopServerLaunch", "mainClass",
            "(Ljava/util/List;)Ljava/lang/String;", false));
        launch.instructions.insertBefore(mainClass, pick);
        launch.instructions.remove(mainClass);
        return true;
    }

    /**
     * Called with the command built so far (everything up to the main class). Returns the main class to add. Any
     * trouble leaves the command as it was and starts the stock server: hosting must never break because of PZO.
     */
    public static String mainClass(List<String> command) {
        try {
            File jar = ownJar();
            if (jar == null) {
                PZOLogger.warn("[PZO Coop] PZOptimEngine.jar location unknown, hosted server starts without PZO");
                return STOCK_MAIN;
            }
            int cp = -1;
            for (int i = 0; i < command.size(); i++) {
                if (command.get(i).startsWith(CLASSPATH_ARG)) cp = i;
            }
            if (cp < 0) {
                PZOLogger.warn("[PZO Coop] no classpath in the server command, hosted server starts without PZO");
                return STOCK_MAIN;
            }
            String classpath = command.get(cp).substring(CLASSPATH_ARG.length());
            if (!onClasspath(classpath, jar)) {
                command.set(cp, CLASSPATH_ARG + (classpath.isEmpty() ? "" : classpath + File.pathSeparator) + jar.getAbsolutePath());
            }

            int at = cp + 1;
            // Off Windows the client got the agent from a -javaagent in the json; the server gets the same one
            for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (arg.startsWith("-javaagent:") && isOwnAgent(arg, jar) && !command.contains(arg)) {
                    command.add(at++, arg);
                }
            }
            if (!command.contains(DYNAMIC_AGENTS)) command.add(at++, DYNAMIC_AGENTS);
            command.add(at, "-D" + COOP_PROPERTY + "=1");
            PZOLogger.info("[PZO Coop] hosted server starts through " + PZO_MAIN + " (log: Lua/" + PZOLogger.COOP_LOG_NAME + ")");
            return PZO_MAIN;
        } catch (Throwable t) {
            PZOLogger.warn("[PZO Coop] could not prepare the hosted server command, it starts without PZO: " + t);
            return STOCK_MAIN;
        }
    }

    private static boolean onClasspath(String classpath, File jar) {
        for (String entry : classpath.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (!entry.isEmpty() && sameFile(new File(entry), jar)) return true;
        }
        return false;
    }

    private static boolean isOwnAgent(String arg, File jar) {
        String path = arg.substring("-javaagent:".length());
        int options = path.indexOf('=');
        if (options >= 0) path = path.substring(0, options);
        if (path.length() > 1 && path.startsWith("\"") && path.endsWith("\"")) path = path.substring(1, path.length() - 1);
        return sameFile(new File(path), jar);
    }

    private static boolean sameFile(File a, File b) {
        try {
            return a.getCanonicalFile().equals(b.getCanonicalFile());
        } catch (Exception e) {
            return a.getAbsoluteFile().equals(b.getAbsoluteFile());
        }
    }

    private static File ownJar() {
        try {
            File f = new File(CoopServerLaunch.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return f.isFile() ? f : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
