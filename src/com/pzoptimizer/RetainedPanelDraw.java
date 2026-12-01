package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.Locale;
import java.util.WeakHashMap;
import se.krka.kahlua.integration.LuaCaller;
import se.krka.kahlua.vm.KahluaTable;
import se.krka.kahlua.vm.KahluaThread;
import se.krka.kahlua.vm.LuaClosure;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.textures.TextureDraw;
import zombie.ui.UIElement;

/** Replays stock ISPanel background and border quads when their drawing inputs match. */
public final class RetainedPanelDraw {
    private static final WeakHashMap<UIElement, Panel> panels = new WeakHashMap<>();
    private static final String CALLER = "se/krka/kahlua/integration/LuaCaller";
    private static final String CALL = "(Lse/krka/kahlua/vm/KahluaThread;Ljava/lang/Object;Ljava/lang/Object;)";

    private record Key(LuaClosure callback, double x, double y, double scrollX, double scrollY,
                       double width, double height, Paint background, Paint border) {}
    private record Paint(double r, double g, double b, double a) {}
    private record Quad(float x0, float y0, float x1, float y1, float x2, float y2, float x3, float y3, int color) {
        void draw(SpriteRenderer renderer) {
            renderer.render(null, x0, y0, x1, y1, x2, y2, x3, y3, color, color, color, color);
        }
    }
    private record Panel(Key key, Quad[] quads) {}

    private RetainedPanelDraw() {}

    private static boolean builtin(Object callback, String file) {
        if (!(callback instanceof LuaClosure closure)) return false;
        String name = closure.prototype.filename == null ? closure.prototype.file : closure.prototype.filename;
        if (name == null) return false;
        String path = name.replace('\\', '/').toLowerCase(Locale.ROOT);
        return path.endsWith(file) && !path.contains("/mods/") && !path.contains("/workshop/");
    }

    private static double number(KahluaTable table, String name) {
        Object value = table.rawget(name);
        return value instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    private static Paint color(KahluaTable table, String name) {
        if (!(table.rawget(name) instanceof KahluaTable color) || color.getMetatable() != null) return null;
        double r = number(color, "r"), g = number(color, "g"), b = number(color, "b"), a = number(color, "a");
        return unit(r) && unit(g) && unit(b) && unit(a) ? new Paint(r, g, b, a) : null;
    }

    private static boolean unit(double value) {
        return value >= 0.0 && value <= 1.0;
    }

    private static Object inherited(KahluaTable table, String name) {
        // Walk ordinary ISUI tables without invoking a mod's functional __index.
        for (int i = 0; i < 16; i++) {
            Object value = table.rawget(name);
            if (value != null) return value;
            KahluaTable metatable = table.getMetatable();
            if (metatable == null || !(metatable.rawget("__index") instanceof KahluaTable parent)) return null;
            table = parent;
        }
        return null;
    }

    private static Key key(UIElement element, Object function, Object arg) {
        if (Core.debug || element.getClass() != UIElement.class || !(arg instanceof KahluaTable table)
            || table.rawget("javaObject") != element || !Boolean.TRUE.equals(table.rawget("background"))
            || !builtin(function, "media/lua/client/isui/ispanel.lua")) return null;
        String source = "media/lua/client/isui/isuielement.lua";
        if (!builtin(inherited(table, "drawRectStatic"), source)
            || !builtin(inherited(table, "drawRectBorderStatic"), source)
            || !builtin(inherited(table, "getXScroll"), source)
            || !builtin(inherited(table, "getYScroll"), source)) return null;
        double width = number(table, "width"), height = number(table, "height");
        Paint background = color(table, "backgroundColor"), border = color(table, "borderColor");
        if (!Double.isFinite(width) || !Double.isFinite(height) || background == null || border == null) return null;
        return new Key((LuaClosure) function, element.getAbsoluteX(), element.getAbsoluteY(),
            element.getXScroll(), element.getYScroll(), width, height, background, border);
    }

    public static void prerender(LuaCaller caller, KahluaThread thread, Object function, Object arg, UIElement element) {
        Key key = key(element, function, arg);
        if (key == null) {
            panels.remove(element);
            caller.pcallvoid(thread, function, arg);
            return;
        }
        SpriteRenderer renderer = SpriteRenderer.instance;
        Panel panel = panels.get(element);
        if (panel != null && panel.key.equals(key)) {
            for (Quad quad : panel.quads) quad.draw(renderer);
            return;
        }
        panels.remove(element);
        var state = renderer.states.getPopulatingActiveState();
        int begin = state.numSprites;
        caller.pcallvoid(thread, function, arg);
        if (state != renderer.states.getPopulatingActiveState() || state.numSprites - begin != 5) return;
        Quad[] quads = new Quad[5];
        for (int i = 0; i < quads.length; i++) {
            TextureDraw draw = state.sprite[begin + i];
            if (draw.type != TextureDraw.Type.glDraw || draw.tex != null || draw.tex1 != null || draw.tex2 != null
                || draw.drawer != null || draw.col0 != draw.col1 || draw.col0 != draw.col2 || draw.col0 != draw.col3
                || state.style[begin + i] != state.defaultStyle) return;
            quads[i] = new Quad(draw.x0, draw.y0, draw.x1, draw.y1, draw.x2, draw.y2, draw.x3, draw.y3, draw.col0);
        }
        panels.put(element, new Panel(key, quads));
    }

    static boolean patch(ClassNode node) {
        var method = AsmSupport.findMethod(node, "render", "()V");
        if (method == null) return false;
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(CALLER)
                && call.name.equals("pcallvoid") && call.desc.equals(CALL + "V")) {
                method.instructions.insertBefore(call, new VarInsnNode(Opcodes.ALOAD, 0));
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                    "com/pzoptimizer/RetainedPanelDraw", "prerender", "(L" + CALLER + ";"
                    + CALL.substring(1, CALL.length() - 1) + "Lzombie/ui/UIElement;)V", false));
                return true;
            }
        }
        return false;
    }
}
