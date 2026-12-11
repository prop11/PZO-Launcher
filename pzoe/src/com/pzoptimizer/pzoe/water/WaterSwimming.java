package com.pzoptimizer.pzoe.water;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.joml.Vector2f;
import zombie.GameTime;
import zombie.WorldSoundManager;
import zombie.characters.CharacterStat;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.skills.PerkFactory;
import zombie.inventory.types.Clothing;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoWaterFlow;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.areas.SafeHouse;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.packets.INetworkPacket;
import zombie.pathfind.PolygonalMap2;

public final class WaterSwimming {
    public static final String MOVING_OBJECT = "zombie/iso/IsoMovingObject";
    public static final String FOOTSTEP = "zombie/audio/parameters/ParameterFootstepMaterial";
    private static final String OWNER = "com/pzoptimizer/pzoe/water/WaterSwimming";
    private static final String OPTION = "PZOEWater.Swimming";
    private static final int DROWN_DELAY = 20;
    private static final float STEP = 0.5f;
    private static final Map<IsoPlayer, Swimmer> swimmers = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Vector2f FLOW = new Vector2f();

    private static final class Swimmer {
        float lastX, lastY, endurance;
        float clock, flowClock = STEP, exhausted, xp;
        // Velocity carried after letting go of the keys, and how far a stroke start has built up.
        float glideX, glideY, push = 0.55f, carry;
        volatile float flowX, flowY;
        boolean moving;

        Swimmer(IsoPlayer player) {
            lastX = player.getX();
            lastY = player.getY();
            endurance = player.getStats().get(CharacterStat.ENDURANCE);
            // Walking or running in keeps some of the land speed for a moment instead of stopping dead.
            carry = player.isPlayerMoving() ? 0.75f : 0f;
        }
    }

    private WaterSwimming() {}

    private static boolean canSwim(IsoPlayer player) {
        return !player.isDead() && !player.isAnimal() && !player.isGhostMode() && !player.isNoClip()
            && player.getVehicle() == null && player.getZ() >= 0f && player.getZ() < 0.5f;
    }

    public static boolean openWater(IsoGridSquare square) {
        return square != null && square.z == 0 && square.has(IsoFlagType.water) && !square.hasFloorOverWater();
    }

    private static boolean passable(IsoGridSquare square) {
        return square != null && square.z == 0 && !square.isSolid()
            && (openWater(square) || !square.isSolidTrans() && square.TreatAsSolidFloor())
            && !square.isVehicleIntersecting();
    }

    private static boolean clearEdge(IsoGridSquare from, IsoGridSquare to) {
        int dx = to.x - from.x, dy = to.y - from.y;
        if (dx != 0) {
            IsoGridSquare edge = dx > 0 ? to : from;
            if (edge.has(IsoFlagType.collideW) || edge.has(IsoFlagType.HoppableW)
                    || edge.has(IsoFlagType.DoorWallW) || edge.has(IsoFlagType.WindowW)) return false;
        }
        if (dy != 0) {
            IsoGridSquare edge = dy > 0 ? to : from;
            if (edge.has(IsoFlagType.collideN) || edge.has(IsoFlagType.HoppableN)
                    || edge.has(IsoFlagType.DoorWallN) || edge.has(IsoFlagType.WindowN)) return false;
        }
        return true;
    }

    private static boolean route(IsoMovingObject object, IsoGridSquare from, IsoGridSquare to) {
        if (!openWater(from) && !openWater(to)) return false;
        if (!passable(from) || !passable(to)) return false;
        if (object instanceof IsoPlayer player && (GameClient.client || GameServer.server)
                && !SafeHouse.isSafehouseAllowTrepass(to, player)) return false;
        int dx = to.x - from.x, dy = to.y - from.y;
        if (Math.abs(dx) > 1 || Math.abs(dy) > 1 || !clearEdge(from, to)) return false;
        if (dx == 0 || dy == 0) return true;

        IsoGridSquare xSide = from.getCell().getGridSquare(to.x, from.y, 0);
        IsoGridSquare ySide = from.getCell().getGridSquare(from.x, to.y, 0);
        return passable(xSide) && passable(ySide) && clearEdge(from, xSide) && clearEdge(xSide, to)
            && clearEdge(from, ySide) && clearEdge(ySide, to);
    }

    public static boolean allowTransition(IsoMovingObject object, IsoGridSquare from, IsoGridSquare to) {
        if (!openWater(from) && !openWater(to)) return false;
        if (object instanceof IsoPlayer player) {
            if (!canSwim(player)) return false;
            boolean iceCrossing = WaterIce.active() && (WaterIce.supports(to) || openWater(from) && !openWater(to));
            return (iceCrossing || WaterGameplay.enabled(OPTION)) && route(player, from, to);
        }
        return object instanceof IsoZombie zombie && WaterZombies.canCross(zombie, from) && route(zombie, from, to);
    }

    public static Vector2f resolve(PolygonalMap2 map, IsoGameCharacter character, float x, float y, Vector2f out) {
        Vector2f vanilla = map.resolveCollision(character, x, y, out);
        if (vanilla.x == x && vanilla.y == y || character.getZ() >= 0.5f || character.getZ() < 0f) return vanilla;
        var from = character.getCurrentSquare();
        if (from == null || !(character instanceof IsoPlayer || character instanceof IsoZombie)) return vanilla;
        var to = from.getCell().getGridSquare(x, y, 0f);
        return allowTransition(character, from, to) ? out.set(x, y) : vanilla;
    }

    public static float movement(float vanilla, IsoPlayer player) {
        if (!isSwimming(player)) return vanilla;
        float load = load(player);
        float endurance = Math.max(0f, Math.min(1f, player.getStats().get(CharacterStat.ENDURANCE)));
        float swim = (0.23f + 0.43f * endurance) / (1f + 0.2f * load);
        // Sprint is a hard front crawl, not double speed.
        if (player.isSprinting()) swim *= 0.8f;
        Swimmer state = swimmers.get(player);
        if (state != null) swim = mix(swim * state.push, 1f, state.carry);
        // The breaststroke's surge and glide are in the clip's root motion (WaterAnimation).
        return vanilla * swim;
    }

    private static float load(IsoPlayer player) {
        return Math.min(2f, Math.max(0f, player.getInventoryWeight()) / Math.max(1, player.getMaxWeight()));
    }

    private static float mix(float a, float b, float weight) {
        return a + (b - a) * weight;
    }

    // River current at the player, in squares per second. Zero for players this client doesn't simulate.
    static float flowX(IsoPlayer player) {
        Swimmer state = swimmers.get(player);
        return state == null ? 0f : state.flowX;
    }

    static float flowY(IsoPlayer player) {
        Swimmer state = swimmers.get(player);
        return state == null ? 0f : state.flowY;
    }

    public static boolean isSwimming(IsoPlayer player) {
        var square = player.getCurrentSquare();
        return canSwim(player) && openWater(square) && !WaterIce.supports(square)
            && (WaterGameplay.enabled(OPTION) || WaterIce.active());
    }

    public static float submersion(IsoPlayer player) {
        if (player == null || !canSwim(player) || !openWater(player.getCurrentSquare())
                || !WaterGameplay.enabled("PZOEWater.Drowning") || WaterIce.supports(player.getCurrentSquare())) return 0f;
        Swimmer state = swimmers.get(player);
        return state == null ? 0f : Math.min(1f, state.exhausted / 1.5f);
    }

    public static void update(IsoPlayer player) {
        if (GameTime.isGamePaused() || (!GameServer.server && !player.isLocalPlayer())) return;
        var square = player.getCurrentSquare();
        if (!canSwim(player) || !openWater(square) || !(WaterGameplay.enabled(OPTION) || WaterIce.active())) {
            if (!swimmers.isEmpty()) swimmers.remove(player);
            return;
        }
        if (WaterIce.supports(square)) {
            WaterIce.step(player, square);
            if (!swimmers.isEmpty()) swimmers.remove(player);
            return;
        }
        Swimmer state = swimmers.get(player);
        if (state == null) {
            swimmers.put(player, new Swimmer(player));
            return;
        }
        // Sim seconds, so fast-forward drains endurance at the same rate per game minute.
        float dt = Math.max(0f, Math.min(0.1f, GameTime.getInstance().getTimeDelta()));
        float x = player.getX(), y = player.getY();
        float mx = x - state.lastX, my = y - state.lastY;
        state.lastX = x;
        state.lastY = y;
        if (mx * mx + my * my > 4f) {
            mx = my = 0f;
            state.glideX = state.glideY = 0f;
        }
        boolean input = player.isPlayerMoving();
        if (dt > 0f) {
            state.push = approach(state.push, input ? 1f : 0.55f, dt * (input ? 0.9f : 1.5f));
            state.carry = Math.max(0f, state.carry - dt * 1.4f);
            boolean local = player.isLocalPlayer() && !GameServer.server;
            if (local) drift(player, state, mx, my, dt, input);
            // The server only sees remote swimmers' positions; a river current alone stays under this speed.
            state.moving |= input || !local && (mx * mx + my * my) > 0.25f * dt * dt;
        }
        state.flowClock += dt;
        if (state.flowClock >= STEP) {
            state.flowClock = 0f;
            current(square, state);
        }
        state.clock += dt;
        if (state.clock < STEP) return;
        float step = state.clock;
        state.clock = 0f;
        boolean moving = state.moving;
        state.moving = false;
        stamina(player, state, step, moving);
        if (!GameClient.client) {
            soak(player, step);
            noise(player, moving, x, y);
            if (moving && (state.xp += step) >= 6f) {
                state.xp = 0f;
                if (GameServer.server) GameServer.addXp(player, PerkFactory.Perks.Fitness, 1f);
                else player.getXp().AddXP(PerkFactory.Perks.Fitness, 1f);
            }
        }
    }

    private static float approach(float value, float target, float limit) {
        return value + Math.max(-limit, Math.min(limit, target - value));
    }

    // Keeps some speed after the keys are let go and lets rivers carry the swimmer, through the stock impulse
    // that postupdate adds before collision, so banks and walls still stop it.
    private static void drift(IsoPlayer player, Swimmer state, float mx, float my, float dt, boolean input) {
        float vx = mx / dt - state.flowX, vy = my / dt - state.flowY;
        if (input) {
            float k = 1f - (float) Math.exp(-dt * 6f);
            state.glideX += (vx - state.glideX) * k;
            state.glideY += (vy - state.glideY) * k;
            float speed = state.glideX * state.glideX + state.glideY * state.glideY;
            if (speed > 2.56f) {
                float scale = 1.6f / (float) Math.sqrt(speed);
                state.glideX *= scale;
                state.glideY *= scale;
            }
        } else {
            float glide = state.glideX * state.glideX + state.glideY * state.glideY;
            float decay = (float) Math.exp(-dt * 1.6f);
            // Ran into a bank or a wall: the glide stops there.
            if (glide < 0.0016f || vx * vx + vy * vy < glide * 0.04f) decay = 0f;
            state.glideX *= decay;
            state.glideY *= decay;
        }
        float ix = state.flowX + (input ? 0f : state.glideX), iy = state.flowY + (input ? 0f : state.glideY);
        if (ix == 0f && iy == 0f) return;
        player.setImpulsex(player.getImpulsex() + ix * dt);
        player.setImpulsey(player.getImpulsey() + iy * dt);
    }

    private static void current(IsoGridSquare square, Swimmer state) {
        if (IsoWaterFlow.getPoints().isEmpty()) {
            state.flowX = state.flowY = 0f;
            return;
        }
        // getFlow already slows the current near the banks.
        var flow = IsoWaterFlow.getFlow(square, 0, 0, FLOW);
        float speed = Math.min(0.35f, Math.max(0f, flow.y) * 0.12f);
        state.flowX = (float) Math.sin(flow.x) * speed;
        state.flowY = (float) Math.cos(flow.x) * speed;
    }

    private static void stamina(IsoPlayer player, Swimmer state, float step, boolean moving) {
        var stats = player.getStats();
        float drain;
        if (!moving) drain = 0.006f;
        else if (player.isSprinting()) drain = 0.034f;
        else if (player.isRunning()) drain = 0.022f;
        else drain = 0.013f;
        drain += 0.012f * load(player);
        drain *= 1.3f - 0.06f * Math.max(0, Math.min(10, player.getPerkLevel(PerkFactory.Perks.Fitness)));
        float endurance = Math.max(0f, Math.min(stats.get(CharacterStat.ENDURANCE), state.endurance) - drain * step);
        stats.set(CharacterStat.ENDURANCE, endurance);
        state.endurance = endurance;
        state.exhausted = endurance <= 0f ? state.exhausted + step : 0f;
        if (endurance < 0.1f && stats.get(CharacterStat.PANIC) < 70f) stats.add(CharacterStat.PANIC, 8f * step);
        if (!GameClient.client && state.exhausted >= DROWN_DELAY && !player.isInvulnerable()
                && WaterGameplay.enabled("PZOEWater.Drowning")) {
            player.getBodyDamage().ReduceGeneralHealth(7f * step);
            if (GameServer.server) INetworkPacket.send(player, PacketTypes.PacketType.PlayerDamage, player);
        }
    }

    // Everything worn soaks through within a few seconds; the body follows, which the thermoregulator turns into cold.
    private static void soak(IsoPlayer player, float step) {
        var worn = player.getWornItems();
        if (worn != null) {
            for (int i = 0; i < worn.size(); i++) {
                if (worn.get(i).getItem() instanceof Clothing clothing && clothing.getWetness() < 100f) {
                    clothing.setWetness(Math.min(100f, clothing.getWetness() + 40f * step));
                }
            }
        }
        float wet = player.getStats().get(CharacterStat.WETNESS);
        if (wet < 100f) player.getBodyDamage().increaseBodyWetness(Math.min(100f - wet, 30f * step));
    }

    private static void noise(IsoPlayer player, boolean moving, float x, float y) {
        if (WorldSoundManager.instance == null) return;
        int radius;
        if (player.getStats().get(CharacterStat.ENDURANCE) < 0.05f) radius = 9;
        else if (!moving) return;
        else if (player.isSprinting()) radius = 9;
        else if (player.isRunning()) radius = 7;
        else radius = 4;
        WorldSoundManager.instance.addSound(player, (int) Math.floor(x), (int) Math.floor(y), 0, radius, radius);
    }

    // IsoPlayer.DoFootstepSound(String): the land animation's footsteps go quiet in open water; strokes splash instead.
    public static boolean muteFeet(IsoPlayer player) {
        return isSwimming(player);
    }

    // ParameterFootstepMaterial: a swimmer's footstep event plays as water (Puddle) so stroke splashes sound wet.
    public static float footstepMaterial(float stock, IsoGameCharacter character) {
        return character instanceof IsoPlayer player && isSwimming(player) ? 5f : stock;
    }

    // Sharp direction changes start the stock turn-around and turn-90 animations, which pivot on the spot with no
    // forward motion; hidden under the swim pose they just froze the swimmer facing the old way. In open water the
    // swimmer steers round instead (WaterAnimation.turnStep).
    public static boolean turnState(boolean stock, IsoGameCharacter character) {
        return stock && !(character instanceof IsoPlayer player && isSwimming(player));
    }

    public static boolean patchTurning(ClassNode node) {
        int patched = 0;
        for (String name : new String[] {"shouldBeTurningAround", "shouldBeTurning90"}) {
            var method = AsmSupport.findMethod(node, name, "()Z");
            if (method == null) continue;
            for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn.getOpcode() != Opcodes.IRETURN) continue;
                InsnList call = new InsnList();
                call.add(new VarInsnNode(Opcodes.ALOAD, 0));
                call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "turnState",
                    "(ZLzombie/characters/IsoGameCharacter;)Z", false));
                method.instructions.insertBefore(insn, call);
            }
            patched++;
        }
        return patched == 2;
    }

    public static boolean patchFootstep(ClassNode node) {
        var method = AsmSupport.findMethod(node, "calculateCurrentValue", "()F");
        if (method == null) return false;
        int returns = 0;
        for (var insn = method.instructions.getFirst(); insn != null; insn = insn.getNext()) {
            if (insn.getOpcode() != Opcodes.FRETURN) continue;
            InsnList call = new InsnList();
            call.add(new VarInsnNode(Opcodes.ALOAD, 0));
            call.add(new FieldInsnNode(Opcodes.GETFIELD, FOOTSTEP, "character", "Lzombie/characters/IsoGameCharacter;"));
            call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "footstepMaterial",
                "(FLzombie/characters/IsoGameCharacter;)F", false));
            method.instructions.insertBefore(insn, call);
            returns++;
        }
        return returns > 0;
    }

    public static boolean patchSquare(ClassNode node) {
        var method = AsmSupport.findMethod(node, "testCollideAdjacent", "(Lzombie/iso/IsoMovingObject;III)Z");
        if (method == null) return false;
        for (var insn : method.instructions) {
            if (!(insn instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.GETSTATIC
                    || !field.owner.equals("zombie/iso/IsoGridSquare") || !field.name.equals("useSlowCollision")) continue;
            // The destination local is available here, after vanilla safehouse and special-object checks.
            InsnList call = new InsnList();
            LabelNode useStock = new LabelNode();
            call.add(new VarInsnNode(Opcodes.ALOAD, 1));
            call.add(new VarInsnNode(Opcodes.ALOAD, 0));
            call.add(new VarInsnNode(Opcodes.ALOAD, 5));
            call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "allowTransition",
                "(Lzombie/iso/IsoMovingObject;Lzombie/iso/IsoGridSquare;Lzombie/iso/IsoGridSquare;)Z", false));
            call.add(new JumpInsnNode(Opcodes.IFEQ, useStock));
            call.add(new InsnNode(Opcodes.ICONST_0));
            call.add(new InsnNode(Opcodes.IRETURN));
            call.add(useStock);
            method.instructions.insertBefore(field, call);
            return true;
        }
        return false;
    }

    public static boolean patchMovingObject(ClassNode node) {
        var method = AsmSupport.findMethod(node, "postupdate", "()V");
        if (method == null) return false;
        MethodInsnNode collision = null, movement = null;
        for (var insn : method.instructions) {
            if (!(insn instanceof MethodInsnNode call)) continue;
            if (call.owner.equals("zombie/pathfind/PolygonalMap2") && call.name.equals("resolveCollision")
                    && call.desc.equals("(Lzombie/characters/IsoGameCharacter;FFLorg/joml/Vector2f;)Lorg/joml/Vector2f;")) collision = call;
            if (call.owner.equals(MOVING_OBJECT) && call.name.equals("getGlobalMovementMod") && call.desc.equals("()F")) movement = call;
        }
        if (collision == null || movement == null) return false;
        method.instructions.set(collision, new MethodInsnNode(Opcodes.INVOKESTATIC, OWNER, "resolve",
            "(Lzombie/pathfind/PolygonalMap2;Lzombie/characters/IsoGameCharacter;FFLorg/joml/Vector2f;)Lorg/joml/Vector2f;", false));
        InsnList call = new InsnList();
        call.add(new VarInsnNode(Opcodes.ALOAD, 0));
        call.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/pzoe/water/WaterZombies", "movement",
            "(FLzombie/iso/IsoMovingObject;)F", false));
        method.instructions.insert(movement, call);
        return true;
    }
}
