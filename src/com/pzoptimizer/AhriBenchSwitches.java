package com.pzoptimizer;

/**
 * Parts of Ahri a benchmark segment turns off to compare against. On its own because the plan is read while the game
 * starts, and the classes that use these would load game classes before they are patched.
 */
final class AhriBenchSwitches {
    static volatile boolean stockModels, streamedPalette, slotBatches;
    // Chunk binding, tree batches and array draws all the game's way
    static volatile boolean stockWorld;
    // UI drawn straight on the world image
    static volatile boolean stockComposition;

    private AhriBenchSwitches() {}
}
