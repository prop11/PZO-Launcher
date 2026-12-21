package com.pzoptimizer.pzoe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoZombie;
import zombie.core.skinnedmodel.ModelManager.ModelSlot;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.iso.IsoCamera;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.SpriteDetails.IsoFlagType;

public final class MoreLightsCheck {
    private static final float X = 10000.4f, Y = 9000.7f;
    // Lamps round the character, nearest first, each with its own colour
    private static final int[][] AT = {{1, 1}, {-3, 1}, {2, -4}, {-4, -4}, {6, 3}};
    private static final float[][] COLOUR = {{.9f, .2f, .1f}, {.1f, .8f, .2f}, {.2f, .1f, .7f}, {.6f, .6f, .1f}, {.1f, .5f, .6f}};
    private static sun.misc.Unsafe unsafe;
    private static Method collect, update;
    private static List<IsoGridSquare.ResultLight> near = new ArrayList<>();

    public static void main(String[] args) throws Throwable {
        unsafe = (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
        collect = Class.forName("com.pzoptimizer.AhriModelLighting").getDeclaredMethod("collect", ModelSlotRenderData.class, float[].class);
        collect.setAccessible(true);
        update = ModelInstance.PlayerData.class.getDeclaredMethod("updateLights", IsoGameCharacter.class, boolean.class);
        update.setAccessible(true);
        Class.forName(ModelSlotRenderData.class.getName());
        int patched = field(Class.forName("com.pzoptimizer.pzoe.MoreLightsAgent", true, ClassLoader.getSystemClassLoader()), "patched").getInt(null);
        require(patched == 2, "hooks installed in " + patched + " of 2 classes");

        IsoCamera.frameState.playerIndex = 0;
        var zombie = (IsoZombie) unsafe.allocateInstance(IsoZombie.class);
        var square = (IsoGridSquare) unsafe.allocateInstance(IsoGridSquare.class);
        field(IsoGridSquare.class, "lighting").set(square, new IsoGridSquare.ILighting[] {lighting()});
        fill(square, "properties");
        field(IsoMovingObject.class, "current").set(zombie, square);
        zombie.setX(X);
        zombie.setY(Y);
        zombie.setZ(0f);
        square.getProperties().set(IsoFlagType.exterior);
        require(square.isOutside(), "the test square should be outside");

        int orders = 0, stockMissesNearest = 0;
        for (int[] order : permutations()) {
            near.clear();
            for (int i : order) near.add(light(i));
            for (float angle : new float[] {0f, 1.3f, -2.6f}) {
                MoreLights.wanted = true;
                var data = build(zombie, angle);
                float[] shown = new float[30], pack = ModelSnow.packOf(data.modelData.get(0), true);
                int games = (int) collect.invoke(null, data, shown);
                int more = (int) pack[ModelSnow.P_MORE + 3];
                require(more == 2, "expected the two overwritten lights, got " + more);
                var seen = new ArrayList<String>();
                for (int i = 0; i < games; i++) seen.add(text(shown, i * 6, i * 6 + 3));
                for (int i = 0; i < more; i++) seen.add(text(pack, ModelSnow.P_MORE + i * 8, ModelSnow.P_MORE + i * 8 + 4));
                for (int i = 0; i < AT.length; i++) {
                    String want = alone(data, i, angle);
                    require(java.util.Collections.frequency(seen, want) == 1, "lamp " + i + " reached the shader "
                        + java.util.Collections.frequency(seen, want) + " times: " + want + " in " + seen);
                }
                // The game's own three slots hold the nearest three
                for (int i = 0; i < 3; i++) require(seen.get(i).equals(alone(data, i, angle)), "slot " + i + " isn't the nearest lamp left");
                var second = ModelSnow.packOf(data.modelData.get(1), true);
                require(java.util.Arrays.equals(pack, ModelSnow.P_MORE, ModelSnow.P_MORE + MoreLights.FLOATS, second, ModelSnow.P_MORE,
                    ModelSnow.P_MORE + MoreLights.FLOATS), "clothing got other lights than the body");

                MoreLights.wanted = false;
                data = build(zombie, angle);
                require((int) collect.invoke(null, data, shown) == 5, "the game's own count changed with the card off");
                if (angle == 0f) {
                    var stock = new ArrayList<String>();
                    for (int i = 0; i < 5; i++) stock.add(text(shown, i * 6, i * 6 + 3));
                    if (!stock.contains(alone(data, 0, angle))) stockMissesNearest++;
                }
            }
            orders++;
        }
        MoreLights.wanted = true;
        near.clear();
        for (int i = 0; i < 5; i++) near.add(light(i));
        var pooled = build(zombie, 0f);
        require(ModelSnow.packOf(pooled.modelData.get(0), false)[ModelSnow.P_MORE + 3] == 2f, "expected two extra lights");
        near.clear();
        for (int i = 0; i < 3; i++) near.add(light(i));
        require(ModelSnow.packOf(build(zombie, 0f).modelData.get(0), false) == null, "no extra lights should allocate no pack");
        var reused = build(zombie, 0f, pooled);
        for (var part : reused.modelData) {
            float[] pack = ModelSnow.packOf(part, false);
            for (int i = ModelSnow.P_MORE; i < ModelSnow.PACK_LENGTH; i++) require(pack[i] == 0f, "stale extra light in pooled model");
        }
        System.out.println("PASS: all 5 lights reach a character once in " + orders + " orders and 3 facings; with the card off the game"
            + " leaves out the nearest lamp in " + stockMissesNearest + " of " + orders);
    }

    private static ModelSlotRenderData build(IsoZombie zombie, float angle) throws Exception {
        return build(zombie, angle, null);
    }

    private static ModelSlotRenderData build(IsoZombie zombie, float angle, ModelSlotRenderData reuse) throws Exception {
        var lights = new ModelInstance.PlayerData();
        update.invoke(lights, zombie, true);
        var model = (ModelInstance) unsafe.allocateInstance(ModelInstance.class);
        model.playerData = new ModelInstance.PlayerData[] {lights, null, null, null};
        var slot = new ModelSlot(1, model, zombie);
        var data = new ModelSlotRenderData();
        data.character = zombie;
        data.x = X;
        data.y = Y;
        data.z = 0f;
        data.animPlayerAngle = angle;
        for (int i = 0; i < 5; i++) {
            var from = lights.effectLightsMain[i];
            data.effectLights[i].set(from.x, from.y, from.z, from.r, from.g, from.b, from.radius);
        }
        for (int i = 0; i < 2; i++) {
            data.modelData.add(reuse == null ? new ModelInstanceRenderData() : reuse.modelData.get(i));
        }
        MoreLights.slot(data, slot);
        return data;
    }

    // What Ahri would send for this lamp if it were the only one
    private static String alone(ModelSlotRenderData like, int lamp, float angle) throws Exception {
        var data = new ModelSlotRenderData();
        data.x = like.x;
        data.y = like.y;
        data.z = like.z;
        data.animPlayerAngle = angle;
        for (var l : data.effectLights) l.clear();
        data.effectLights[0].set(10000 + AT[lamp][0] + .5f, 9000 + AT[lamp][1] + .5f, .5f, COLOUR[lamp][0] * .7f,
            COLOUR[lamp][1] * .7f, COLOUR[lamp][2] * .7f, 12);
        float[] out = new float[30];
        require((int) collect.invoke(null, data, out) == 1, "reference lamp out of reach");
        return text(out, 0, 3);
    }

    private static String text(float[] v, int direction, int colour) {
        var s = new StringBuilder();
        for (int i = 0; i < 6; i++) s.append(String.format("%.4f ", v[(i < 3 ? direction : colour - 3) + i] + 0f));
        return s.toString().replace("-0.0000", "0.0000");
    }

    private static IsoGridSquare.ResultLight light(int i) {
        var l = new IsoGridSquare.ResultLight();
        l.id = 50 + i;
        l.x = 10000 + AT[i][0];
        l.y = 9000 + AT[i][1];
        l.radius = 12;
        l.r = COLOUR[i][0];
        l.g = COLOUR[i][1];
        l.b = COLOUR[i][2];
        return l;
    }

    private static IsoGridSquare.ILighting lighting() {
        return (IsoGridSquare.ILighting) Proxy.newProxyInstance(MoreLightsCheck.class.getClassLoader(),
            new Class<?>[] {IsoGridSquare.ILighting.class}, (proxy, method, a) -> {
                if (method.getName().equals("resultLightCount")) return near.size();
                if (method.getName().equals("getResultLight")) return near.get((int) a[0]);
                if (method.getName().equals("lightInfo")) return new zombie.core.textures.ColorInfo(.3f, .3f, .3f, 1f);
                Class<?> type = method.getReturnType();
                if (type == boolean.class) return false;
                if (type == float.class) return .3f;
                return type == int.class ? (Object) 0xff4d4d4d : null;
            });
    }

    private static List<int[]> permutations() {
        var all = new ArrayList<int[]>();
        permute(new int[] {0, 1, 2, 3, 4}, 0, all);
        return all;
    }

    private static void permute(int[] v, int at, List<int[]> out) {
        if (at == v.length) {
            out.add(v.clone());
            return;
        }
        for (int i = at; i < v.length; i++) {
            int t = v[at];
            v[at] = v[i];
            v[i] = t;
            permute(v, at + 1, out);
            v[i] = v[at];
            v[at] = t;
        }
    }

    private static void fill(Object target, String name) throws Exception {
        Field f = field(IsoGridSquare.class, name);
        var make = f.getType().getDeclaredConstructors()[0];
        for (var c : f.getType().getDeclaredConstructors()) if (c.getParameterCount() == 0) make = c;
        make.setAccessible(true);
        Object[] a = new Object[make.getParameterCount()];
        for (int i = 0; i < a.length; i++) if (make.getParameterTypes()[i] == int.class) a[i] = 4;
        f.set(target, make.newInstance(a));
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                var f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException up) {
            }
        }
        throw new NoSuchFieldException(owner + "." + name);
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
