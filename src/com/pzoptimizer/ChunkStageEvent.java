package com.pzoptimizer;

import jdk.jfr.Category;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

@Name("pzo.ChunkStage")
@Label("PZO Chunk Stage")
@Category("PZO")
@Enabled(false)
@StackTrace(false)
public final class ChunkStageEvent extends Event {
    @Label("Stage")
    String stage;
    @Label("Has Chunk Coordinates")
    boolean hasCoordinates;
    @Label("Chunk X")
    int chunkX;
    @Label("Chunk Y")
    int chunkY;
    @Label("Threw Exception")
    boolean threw;

    public static ChunkStageEvent start(String stage, boolean hasCoordinates, int chunkX, int chunkY) {
        ChunkStageEvent event = new ChunkStageEvent();
        if (!event.isEnabled()) return null;
        event.stage = stage;
        event.hasCoordinates = hasCoordinates;
        event.chunkX = chunkX;
        event.chunkY = chunkY;
        event.begin();
        return event;
    }

    public static void finish(ChunkStageEvent event, boolean threw) {
        if (event == null) return;
        event.threw = threw;
        event.commit();
    }
}
