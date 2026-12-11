package com.pzoptimizer;

/** Main class of the server a hosted game starts (see CoopServerLaunch): loads the agent, then runs the stock server. */
public final class CoopServerEntrypoint {

    private CoopServerEntrypoint() {}

    public static void main(String[] args) {
        // GameServer reads -cachedir= too; the agent's premain needs the same Zomboid folder
        try {
            ZomboidDir.setArgs(args);
        } catch (Throwable ignored) {}
        try {
            AgentSelfLoader.loadIfNeeded();
            PZOLogger.info("[PZO Coop] hosted server, agent " + (PZOptimAgent.getInstrumentation() != null ? "loaded" : "NOT loaded")
                + "; handing over to zombie.network.GameServer");
        } catch (Throwable t) {
            System.out.println("[PZO Coop] agent load failed, server runs without PZO: " + t);
        }
        zombie.network.GameServer.main(args);
    }
}
