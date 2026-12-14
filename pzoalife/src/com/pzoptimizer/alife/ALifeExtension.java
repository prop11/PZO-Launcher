package com.pzoptimizer.alife;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.Extension;
import java.util.HashMap;
import java.util.Set;
import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;

public final class ALifeExtension implements Extension {
    @Override public int apiVersion() { return API; }
    @Override public String name() { return "PZOAmodOptim"; }
    @Override public void init() {}
    @Override public Set<String> earlyTargets() { return Set.of(); }
    @Override public void commit() {}
    @Override public void reset() { ALifeGate.reset(); }
    // Event and footstep patches and Lua rewrites leave model draw data on its existing path.
    @Override public boolean permitsWorkerModelPreparation() { return true; }

    @Override
    public byte[] transform(ClassLoader loader, String internalName, byte[] bytes) {
        return switch (internalName) {
            case "zombie/Lua/Event" -> AsmSupport.transform(bytes, loader, "PZOAmodOptim Event.trigger", EventPatch::patch);
            case "zombie/characters/ZombieFootstepManager" ->
                AsmSupport.transform(bytes, loader, "PZOAmodOptim zombie footsteps", FootstepPatch::patch);
            default -> null;
        };
    }

    @Override
    public Object modApi(String op, Object a, Object b, Object c) {
        if (!"alife.bind".equals(op)) return UNHANDLED;
        KahluaTableImpl bridge = new KahluaTableImpl(new HashMap<>());
        bridge.rawset("shortlist", (JavaFunction) new PerceptionBatch()::shortlist);
        bridge.rawset("nearbyZombies", (JavaFunction) NearbyZombies::query);
        bridge.rawset("opening", (JavaFunction) OpeningQuery::opening);
        NoiseMarks marks = new NoiseMarks();
        bridge.rawset("sweepMarks", (JavaFunction) marks::sweep);
        bridge.rawset("echoMark", (JavaFunction) marks::echo);
        bridge.rawset("skipSquares", (JavaFunction) SquareDrain::skip);
        bridge.rawset("installFlags", (JavaFunction) (frame, n) -> frame.push(
            n > 0 && frame.get(0) instanceof KahluaTable pa && FlagCheck.install(bridge, pa)));
        ALifeGate.bind();
        return bridge;
    }

    @Override
    public boolean readsLuaSource(String path) {
        return SourcePins.of(path) >= 0;
    }

    @Override
    public String rewriteLuaSource(String path, String source) {
        int file = SourcePins.of(path);
        if (file < 0) return source;
        String normalized = source.replace("\r\n", "\n");
        if (!SourcePins.check(file, normalized, path)) return source;
        // Every patch keeps the upstream line numbers in Lua traces
        return switch (file) {
            case SourcePins.PERCEPTION -> patchPerception(normalized);
            case SourcePins.APPROACH -> patchApproach(normalized);
            case SourcePins.ANIMATION_CLIENT -> patchPresentation(normalized);
            case SourcePins.HORDE -> patchHorde(normalized);
            case SourcePins.ANIM_TEST -> patchAnimTest(normalized);
            case SourcePins.INVESTIGATION -> patchInvestigation(normalized);
            case SourcePins.SQUARE_LOAD -> patchSquareLoad(normalized);
            case SourcePins.EDGE_STUCK -> patchNearby(normalized,
                "    local r2 = radius * radius\n    for index = 0, list:size() - 1 do\n        local zombie = list:get(index)",
                "    local r2 = radius * radius", "r2", "0.5", "zombie", "    ");
            case SourcePins.HORDE_RETREAT -> patchNearby(normalized,
                "        local list = getCell():getZombieList()\n        for index = 0, list:size() - 1 do\n            local body = list:get(index)",
                "        local list = getCell():getZombieList()", "reach", "1", "body", "        ");
            default -> source;
        };
    }

    private static String patchNearby(String source, String anchor, String first, String radius, String height,
                                      String variable, String indent) {
        return replaceOnce(source, anchor, first
            + "; local api = PZOAmodOptimBridge; local nearby = api and api.nearbyZombies"
            + " and not api.disableNearbyZombies and api.nearbyZombies(list, sx, sy, sz, " + radius + ", " + height + ")\n"
            + indent + "for index = 0, (nearby and #nearby or list:size()) - 1 do\n"
            + indent + "    local " + variable + " = nearby and nearby[index + 1] or list:get(index)");
    }

    private static String patchAnimTest(String source) {
        String gate = "        return T.allows(name, experiments.animTestBase)\n    end";
        return replaceOnce(source, gate, gate + "; T.pzoAmodEnabled = experiments.enabled");
    }

    private static String patchInvestigation(String source) {
        String patched = replaceOnce(source, "        for _, mark in ipairs(Investigation.marks) do",
            "        local api = PZOAmodOptimBridge; local echo;"
            + " if api and not api.disableMarks then echo = api.echoMark(Investigation.marks, now, x, y, z) end;"
            + " if echo then return false end;"
            + " if echo == nil then for _, mark in ipairs(Investigation.marks) do");
        patched = replaceOnce(patched, "now - mark.atMs < 500 then return false end\n        end",
            "now - mark.atMs < 500 then return false end\n        end end");
        return replaceOnce(patched, "    local inherited\n    for index = #marks, 1, -1 do",
            "    local inherited; local api, swept = PZOAmodOptimBridge, nil\n"
            + "    if api and not api.disableMarks then"
            + " swept, inherited = api.sweepMarks(marks, now, kind, x, y, z, region); count = swept or 0 end;"
            + " for index = swept and 0 or #marks, 1, -1 do");
    }

    private static String patchSquareLoad(String source) {
        String patched = replaceOnce(source, "    while SquareLoad.count > 0 do\n",
            "    local api = gated and PZOAmodOptimBridge or nil;"
            + " local skipSquares = api and not api.disableSquareDrain and SquareLoad.runGated == SquareLoad.pzoAmodRunGated"
            + " and ProjectALife.Profiler.sampling ~= true and api.skipSquares or nil;"
            + " while SquareLoad.count > 0 do"
            + " local skipped = skipSquares and skipSquares(SquareLoad, done, minPerFrame, checkEvery) or 0;"
            + " done = done + skipped; if skipped == 0 then\n");
        patched = replaceOnce(patched, "        if not unlimited and done >= minPerFrame",
            "        end; if not unlimited and done >= minPerFrame");
        return replaceOnce(patched, "\nlocal Handlers = ProjectALife.Handlers\n",
            "\nlocal Handlers = ProjectALife.Handlers; SquareLoad.pzoAmodRunGated = SquareLoad.runGated\n");
    }

    private static String patchHorde(String source) {
        String callback = "local guardedZombie = Horde.fastEntry(Horde.guard(\"onZombieUpdate\", Horde.zombieEntry))";
        return replaceOnce(source, callback, callback + "; Horde.pzoAmodZombieCallback = guardedZombie");
    }

    private static String patchPresentation(String source) {
        // Native descriptor updates can overwrite the model after the same presentation has already been applied.
        String patched = replaceOnce(source, "\n\nlocal function applyPresentation(shell, message)",
            "\nlocal function pzoRepairSkin(shell, message)"
            + " if not PZOAmodOptimBridge or Client.presented[shell] == nil then return end;"
            + " pcall(function() local data = shell:getModData();"
            + " if data.ProjectALifeOwned ~= true or data.ProjectALifeUID ~= message.uid"
            + " or data.ProjectALifeGeneration ~= tonumber(message.generation) or shell:isDead() then return end;"
            + " local visual, skin = shell:getHumanVisual(), data.ProjectALifeSkinTexture;"
            + " if visual ~= nil and type(skin) == \"string\" and visual:getSkinTexture() ~= skin then"
            + " visual:setSkinTextureName(skin); shell:resetModelNextFrame() end end) end"
            + "\nlocal function applyPresentation(shell, message)");
        patched = replaceOnce(patched, "    local presentation = message.presentation\n    if type(presentation) ~= \"table\" then return end",
            "    local presentation = message.presentation\n    if type(presentation) ~= \"table\" then pzoRepairSkin(shell, message); return end");
        patched = replaceOnce(patched, "    if Client.presented[shell] == signature then return end",
            "    if Client.presented[shell] == signature then pzoRepairSkin(shell, message); return end");
        return replaceOnce(patched, "        if visual ~= nil then\n            visual:clear()",
            "        if visual == nil and PZOAmodOptimBridge then complete = false; return end; if visual ~= nil then\n            visual:clear()");
    }

    private static String patchApproach(String source) {
        String opening = "function Combat.openingWithin(cell, sx, sy, z, building, radius)";
        return replaceOnce(source, opening, opening
            + " local api = PZOAmodOptimBridge; if api and not api.disableOpening then"
            + " local answer = api.opening(cell, sx, sy, z, building, radius);"
            + " if answer ~= nil then return answer end end");
    }

    private static String patchPerception(String source) {
        String patched = replaceOnce(source, "    Perception.zombieSnapshot = snapshot",
            "    if PZOAmodOptimBridge then snapshot.pzoAmodRevision = {} end; Perception.zombieSnapshot = snapshot");
        String marker = "function Perception.nearbyActors(actor, shell, range, stance)";
        patched = replaceOnce(patched, "\n\n" + marker, "\n"
            + "local pzoAmodCellOrder, pzoAmodBuildCells, pzoAmodTakeRow, pzoAmodGiveRow = "
            + "Perception.cellOrder, Perception.buildCells, Perception.takeRow, Perception.giveRow\n" + marker);
        String order = "                local order = Perception.cellOrder(snapshot, ox, oy, oz, range)";
        patched = replaceOnce(patched, order,
            "                local api = PZOAmodOptimBridge; local batch;"
            + " if api and not api.disablePerception and Perception.cellOrder == pzoAmodCellOrder"
            + " and Perception.buildCells == pzoAmodBuildCells"
            + " and (not recycle or (Perception.takeRow == pzoAmodTakeRow and Perception.giveRow == pzoAmodGiveRow)) then"
            + " batch = api.shortlist(snapshot, shell, ox, oy, oz, range, Perception.maximumZombieCandidates) end;"
            + " if batch then for slot = 1, #batch, 2 do local body, distance = batch[slot], batch[slot + 1];"
            + " shortlistCount = shortlistCount + 1;"
            + " if recycle then shortlist[shortlistCount] = Perception.takeRow(body, distance)"
            + " else shortlist[shortlistCount] = { body = body, flat = distance } end end else " + order.stripLeading());
        String end = "\n                end\n            end)\n        end\n        table.sort(shortlist, Perception.nearerFirst)";
        return replaceOnce(patched, end, "\n                end end\n            end)\n        end\n"
            + "        table.sort(shortlist, Perception.nearerFirst)");
    }

    private static String replaceOnce(String source, String old, String replacement) {
        int at = source.indexOf(old);
        if (at < 0 || source.indexOf(old, at + old.length()) >= 0) {
            throw new IllegalStateException("A-Life Lua anchor did not match uniquely");
        }
        return source.substring(0, at) + replacement + source.substring(at + old.length());
    }
}
