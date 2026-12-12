package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import java.lang.reflect.Field;
import zombie.characters.IsoZombie;
import zombie.gameStates.GameState;
import zombie.gameStates.GameStateMachine;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoObject;
import zombie.iso.fboRenderChunk.FBORenderObjectHighlight;

/**
 * Runs frames the way the game does: a step sets the outline and the draw clears it. Frames between steps have to show
 * what the last step asked for, and a step that no longer asks for it has to drop it at once.
 */
public final class StepFramesCheck {
    static int bad;
    static IsoZombie zombie;
    static IsoObject object;
    static boolean outlineDrawn, highlightDrawn;

    static final class Frame extends GameState {
        @Override
        public void render() {
            outlineDrawn = zombie.isOutlineHighlight(0);
            highlightDrawn = object.isHighlighted(0);
            // IsoMovingObject's own, without the character drawing IsoZombie adds on top
            try {
                LAST.invoke(zombie);
                Field rendered = FBORenderObjectHighlight.class.getDeclaredField("objectHighlightRendered");
                rendered.setAccessible(true);
                // What its render() leaves behind after drawing the object
                var map = (java.util.Map<IsoObject, Byte>) rendered.get(FBORenderObjectHighlight.getInstance());
                if (map.containsKey(object)) map.put(object, (byte) 0);
                FBORenderObjectHighlight.getInstance().clearHighlightOnceFlag();
            } catch (Throwable t) {
                throw new AssertionError(t);
            }
        }
    }

    static java.lang.invoke.MethodHandle LAST;

    public static void main(String[] args) throws Throwable {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) f.get(null);
        zombie = (IsoZombie) unsafe.allocateInstance(IsoZombie.class);
        object = (IsoObject) unsafe.allocateInstance(IsoObject.class);
        LAST = special();
        GameStateMachine frame = new GameStateMachine();
        frame.current = new Frame();

        // On: step, two frames between, step, one between. Then the step stops asking
        boolean[] steps = {true, false, false, true, false, true, false, false, true};
        boolean[] wanted = {true, true, true, true, true, false, false, false, true};
        for (int i = 0; i < steps.length; i++) {
            run(frame, true, steps[i], wanted[i]);
            check("frame " + i + (steps[i] ? " step" : " between"), outlineDrawn == wanted[i] && highlightDrawn == wanted[i]);
        }
        // Off: every frame is a step, and the draw clears as stock does
        run(frame, false, true, true);
        check("off: drawn", outlineDrawn && highlightDrawn);
        check("off: cleared after the draw", !zombie.isOutlineHighlight(0) && !object.isHighlighted(0));
        run(frame, false, true, false);
        check("off: gone the next frame", !outlineDrawn && !highlightDrawn);

        try {
            Class.forName("zombie.GameWindow", false, StepFramesCheck.class.getClassLoader()).getDeclaredMethods();
        } catch (Throwable t) {
            System.out.println("note GameWindow: " + t);
        }
        check("all three patches applied", StepFramesAgent.done.size() == 3);
        ClassNode window = new ClassNode();
        new ClassReader(StepFramesAgent.done.get("zombie/GameWindow")).accept(window, 0);
        MethodNode logic = AsmSupport.findMethod(window, "logic", "()V");
        boolean gated = false;
        for (AbstractInsnNode i = logic.instructions.getFirst(); i != null; i = i.getNext()) {
            if (!(i instanceof MethodInsnNode m) || !m.name.equals("setCursorVisible")) continue;
            AbstractInsnNode p = i.getPrevious();
            for (int k = 0; p != null && k < 8; p = p.getPrevious(), k++) {
                if (p instanceof MethodInsnNode g && g.name.equals("shouldStep")) gated = true;
            }
        }
        check("cursor left alone between steps", gated);
        System.out.println(bad == 0 ? "PASS" : bad + " FAILED");
        System.exit(bad == 0 ? 0 : 1);
    }

    static java.lang.invoke.MethodHandle special() throws Throwable {
        Field impl = java.lang.invoke.MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        var unsafe = (sun.misc.Unsafe) f.get(null);
        var lookup = (java.lang.invoke.MethodHandles.Lookup) unsafe.getObject(unsafe.staticFieldBase(impl), unsafe.staticFieldOffset(impl));
        return lookup.findSpecial(IsoMovingObject.class, "renderlast", java.lang.invoke.MethodType.methodType(void.class), IsoMovingObject.class);
    }

    static void run(GameStateMachine frame, boolean active, boolean step, boolean want) throws Exception {
        set("active", active);
        set("step", step);
        // As beginFrame does
        if (step) {
            Field cleared = FixedSimulation.class.getDeclaredField("cleared");
            cleared.setAccessible(true);
            ((java.util.List<?>) cleared.get(null)).clear();
            if (want) {
                zombie.setOutlineHighlight(0, true);
                object.setHighlighted(true);
            }
        }
        FixedSimulation.renderState(frame);
    }

    static void set(String name, boolean value) throws Exception {
        Field f = FixedSimulation.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setBoolean(null, value);
    }

    static void check(String what, boolean ok) {
        System.out.println((ok ? "ok   " : "FAIL ") + what);
        if (!ok) bad++;
    }
}
