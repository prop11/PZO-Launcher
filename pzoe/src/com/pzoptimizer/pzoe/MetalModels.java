package com.pzoptimizer.pzoe;

import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstance;

/**
 * Which held and worn models have metal on them, by model name. The items' own MetalValue is about scrap: katanas
 * have none and the stone axe does. The shader only treats the grey parts as metal, so handles stay wood.
 */
final class MetalModels {
    private static final String[] METAL = {"knife", "axe", "crowbar", "hammer", "wrench", "machete", "katana", "sword",
        "cleaver", "scissors", "screwdriver", "golfclub", "tireiron", "sickle", "scythe", "saucepan", "fryingpan",
        "gridlepan", "pipe", "shovel", "spade", "handgun", "pistol", "revolver", "rifle", "shotgun", "carbine",
        "chisel", "scalpel", "spoon", "fork", "barbell", "dumbbell", "ironbar", "steelbar", "steelrod", "poker",
        "trowel", "mace", "morningstar", "multitool", "letteropener", "boltcutters", "trumpet", "saxophone", "saw",
        "hatchet", "icepick", "dagger", "bat_metal",
        "metalbar", "steel_rod", "railroad_spike", "scrapmetal", "sheetmetal", "spear_forged", "spearforged", "firearm"};
    private static final String[] NOT_METAL = {"stone", "bone", "flint", "wooden", "_wood", "pickaxehandle", "handle_pickaxe",
        "capgun", "glass", "plastic", "toy"};
    // Main thread only. Models stay loaded for the session
    private static final Map<Model, Float> known = new WeakHashMap<>();

    private MetalModels() {}

    static float of(ModelInstance mi) {
        Model model = mi.model;
        if (model == null || !model.isStatic || mi.parent == null) return 0f;
        Float metal = known.get(model);
        if (metal == null) known.put(model, metal = named(model.name) ? 1f : 0f);
        return metal;
    }

    static boolean named(String model) {
        if (model == null) return false;
        String name = model.toLowerCase(Locale.ROOT);
        for (String no : NOT_METAL) if (name.contains(no)) return false;
        for (String yes : METAL) if (name.contains(yes)) return true;
        return false;
    }
}
