package com.pzoptimizer.alife;

import se.krka.kahlua.vm.KahluaTable;
import zombie.Lua.LuaManager;
import zombie.characters.IsoZombie;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;

// Kept apart from ALifeGate so the offline parity check never loads game classes
final class GameHost implements ALifeGate.Host {
    @Override public int frame() {
        IsoWorld world = IsoWorld.instance;
        return world != null ? world.getFrameNo() : -1;
    }

    @Override public KahluaTable env() { return IsoWorld.instance != null ? LuaManager.env : null; }
    @Override public boolean isZombie(Object o) { return o instanceof IsoZombie; }
    @Override public boolean isSquare(Object o) { return o instanceof IsoGridSquare; }
    @Override public boolean hasTarget(Object zombie) { return ((IsoZombie) zombie).getTarget() != null; }
}
