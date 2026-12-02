package com.pzoptimizer.alife;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.Extension;
import java.util.HashMap;
import java.util.Set;
import se.krka.kahlua.j2se.KahluaTableImpl;
import se.krka.kahlua.vm.JavaFunction;

public final class ALifeExtension implements Extension {
    @Override public int apiVersion() { return API; }
    @Override public String name() { return "PZOAmodOptim"; }
    @Override public void init() {}
    @Override public Set<String> earlyTargets() { return Set.of(); }
    @Override public void commit() {}
    @Override public void reset() {}

    @Override
    public byte[] transform(ClassLoader loader, String internalName, byte[] bytes) {
        if (!"zombie/Lua/Event".equals(internalName)) return null;
        return AsmSupport.transform(bytes, loader, "PZOAmodOptim Event.trigger", EventPatch::patch);
    }

    @Override
    public Object modApi(String op, Object a, Object b, Object c) {
        if (!"alife.bind".equals(op)) return UNHANDLED;
        KahluaTableImpl bridge = new KahluaTableImpl(new HashMap<>());
        bridge.rawset("shortlist", (JavaFunction) new PerceptionBatch()::shortlist);
        bridge.rawset("opening", (JavaFunction) OpeningQuery::opening);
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
            default -> source;
        };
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
            + "local pzoAmodCellOrder, pzoAmodBuildCells = Perception.cellOrder, Perception.buildCells\n" + marker);
        String order = "                local order = Perception.cellOrder(snapshot, ox, oy, oz, range)";
        patched = replaceOnce(patched, order,
            "                local api = PZOAmodOptimBridge; local batch;"
            + " if api and not api.disablePerception and Perception.cellOrder == pzoAmodCellOrder"
            + " and Perception.buildCells == pzoAmodBuildCells then"
            + " batch = api.shortlist(snapshot, shell, ox, oy, oz, range, Perception.maximumZombieCandidates) end;"
            + " if batch then for slot = 1, #batch, 2 do local body, distance = bodies[batch[slot]].body, batch[slot + 1];"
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
