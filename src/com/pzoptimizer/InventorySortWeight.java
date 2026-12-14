package com.pzoptimizer;

import se.krka.kahlua.integration.expose.LuaJavaInvoker;
import se.krka.kahlua.vm.JavaFunction;
import se.krka.kahlua.vm.KahluaTable;
import zombie.inventory.InventoryItem;
import zombie.inventory.types.Clothing;
import zombie.inventory.types.DrainableComboItem;
import zombie.inventory.types.Food;
import zombie.inventory.types.HandWeapon;
import zombie.inventory.types.InventoryContainer;

final class InventorySortWeight {
    private InventorySortWeight() {}

    static void install(KahluaTable env) {
        env.rawset("PZOInventorySortWeight", (JavaFunction) (frame, n) -> {
            if (n != 2 || !(frame.get(1) instanceof LuaJavaInvoker)
                    || !(frame.get(0) instanceof InventoryItem item) || !canCache(item, 0)) return 0;
            return frame.push((double) item.getUnequippedWeight());
        });
    }

    private static boolean canCache(InventoryItem item, int depth) {
        if (item == null) return false;
        Class<?> type = item.getClass();
        if (type == InventoryItem.class || type == Clothing.class || type == HandWeapon.class
                || type == DrainableComboItem.class) return true;
        // Composed foods create ingredient items while weighing them, which advances the game's RNG.
        if (type == Food.class) return !item.haveExtraItems();
        if (type != InventoryContainer.class || depth >= 16) return false;
        var bag = (InventoryContainer) item;
        if (bag.getInventory() == null) return false;
        var contents = bag.getInventory().getItems();
        if (contents == null) return false;
        for (int i = 0; i < contents.size(); i++) {
            if (!canCache(contents.get(i), depth + 1)) return false;
        }
        return true;
    }
}
