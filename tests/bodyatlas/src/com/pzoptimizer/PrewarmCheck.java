package com.pzoptimizer;

import zombie.GameWindow;
import zombie.core.skinnedmodel.DeadBodyAtlas;
import zombie.gameStates.GameState;
import zombie.gameStates.IngameState;

/** Runs against stub game classes: sprites are asked for in the world only, 2 a frame. */
public class PrewarmCheck {
    static void frames(int n, int most) {
        for (int i = 0; i < n; i++) {
            int before = DeadBodyAtlas.instance.asked;
            BodyAtlasPrewarmGovernor.onFrameTick();
            if (DeadBodyAtlas.instance.asked - before > most) throw new AssertionError("too many in one frame");
        }
    }

    static void expect(int want, String when) {
        if (DeadBodyAtlas.instance.asked != want) throw new AssertionError(when + ": " + DeadBodyAtlas.instance.asked + ", expected " + want);
        System.out.println("PASS " + when + ": " + want);
    }

    public static void main(String[] a) {
        frames(500, 0);
        expect(0, "before any state exists");
        GameState menu = new GameState();
        GameWindow.states.current = menu;
        IngameState.instance = new IngameState();
        frames(5000, 0);
        expect(0, "main menu");
        GameWindow.states.current = IngameState.instance;
        frames(59, 0);
        expect(0, "first 59 world frames");
        frames(500, 2);
        expect(128, "in the world");
        GameWindow.states.current = menu;
        frames(500, 0);
        expect(128, "back in the menu");
        GameWindow.states.current = IngameState.instance;
        frames(500, 2);
        expect(256, "second world");
    }
}
