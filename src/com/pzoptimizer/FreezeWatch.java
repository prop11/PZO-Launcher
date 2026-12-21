package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Map;
import zombie.GameWindow;
import zombie.core.opengl.RenderThread;
import zombie.gameStates.GameState;
import zombie.gameStates.GameStateMachine;
import zombie.gameStates.IngameState;
import zombie.iso.IsoCamera;

/** Uses the game's existing frame counter, with no per-frame hook or sampling while frames are moving. */
final class FreezeWatch {
    static final String FILE_NAME = "pzo_freeze.log";
    static final long STALL_NS = 8_000_000_000L;
    private static final long POLL_MS = 1_000;
    private static final int MAX_FRAMES = 40;

    private FreezeWatch() {}

    static void start(Thread gameThread) {
        if (!AhriCrashGuard.isDrawing() && !AhriGame.on()) return;
        Thread watcher = new Thread(() -> watch(gameThread), "PZO-FreezeWatch");
        watcher.setDaemon(true);
        watcher.setPriority(Thread.MIN_PRIORITY);
        watcher.start();
    }

    private static void watch(Thread gameThread) {
        try {
            var lookup = MethodHandles.publicLookup();
            VarHandle frameCount = lookup.findVarHandle(IsoCamera.FrameState.class, "frameCount", int.class);
            VarHandle currentState = lookup.findVarHandle(GameStateMachine.class, "current", GameState.class);
            Progress progress = new Progress();
            while (gameThread.isAlive()) {
                Thread.sleep(POLL_MS);
                GameStateMachine states = GameWindow.states;
                boolean playing = states != null && currentState.getOpaque(states) instanceof IngameState;
                int frame = (int) frameCount.getOpaque(IsoCamera.frameState);
                if (progress.stalled(playing, frame, System.nanoTime())) capture(gameThread, frame);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            PZOLogger.warn("[FreezeWatch] Could not monitor game progress: " + t);
        }
    }

    static final class Progress {
        private boolean tracking, reported;
        private int frame;
        private long changed;

        boolean stalled(boolean playing, int currentFrame, long now) {
            if (!playing) {
                tracking = false;
                return false;
            }
            if (!tracking || frame != currentFrame) {
                tracking = true;
                reported = false;
                frame = currentFrame;
                changed = now;
                return false;
            }
            if (reported || now - changed < STALL_NS) return false;
            reported = true;
            return true;
        }
    }

    private static void capture(Thread game, int frame) {
        try {
            Thread render = RenderThread.renderThread;
            Map<Thread, StackTraceElement[]> stacks = Thread.getAllStackTraces();
            StringBuilder report = new StringBuilder("PZO freeze snapshot ").append(Instant.now()).append('\n')
                .append("version=").append(UpdateChecker.CURRENT_VERSION).append(" pid=").append(ProcessHandle.current().pid())
                .append(" frame=").append(frame).append(" ahri_drawing=").append(AhriCrashGuard.isDrawing())
                .append(" ahri_game=").append(AhriGame.on()).append('\n');
            append(report, game, stacks.get(game));
            if (render != null && render != game) append(report, render, stacks.get(render));
            for (var entry : stacks.entrySet()) {
                Thread thread = entry.getKey();
                String name = thread.getName();
                if (thread != game && thread != render && (name.startsWith("PZO-FrameWorker") || name.startsWith("WorldStreamer")
                        || name.startsWith("Lighting") || name.startsWith("Pathfind") || name.equals("PZO-LuaJit"))) {
                    append(report, thread, entry.getValue());
                }
            }
            var path = ZomboidDir.sub("Lua").toPath().resolve(FILE_NAME);
            Files.createDirectories(path.getParent());
            Files.writeString(path, report, StandardCharsets.UTF_8);
            PZOLogger.warn("[FreezeWatch] Game frame " + frame + " stopped advancing for at least 8 seconds. Saved " + FILE_NAME);
        } catch (Throwable failure) {
            PZOLogger.warn("[FreezeWatch] Could not save freeze snapshot: " + failure);
        }
    }

    private static void append(StringBuilder report, Thread thread, StackTraceElement[] stack) {
        report.append('\n').append(thread.getName()).append(" [").append(thread.getState()).append("]\n");
        if (stack == null) return;
        for (int i = 0; i < Math.min(stack.length, MAX_FRAMES); i++) report.append("    at ").append(stack[i]).append('\n');
    }
}
