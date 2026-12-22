package com.pzoptimizer.pzoe;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.skinnedmodel.visual.ItemVisual;

/**
 * Which held and worn models have metal on them, by clothing item name (for armour and helmets that share a mesh with
 * non-metal versions) or model name (for held items). The items' own MetalValue is about scrap: katanas have none and
 * the stone axe does. The shader only treats the grey parts as metal, so handles and straps stay non-metal.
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
    // Worn metal armour and helmets (clothing item names). Exclusions run first so wood/bone/leather variants stay 0.
    private static final String[] CLOTHING_METAL = {"chainmail", "coatofplates", "metalarmour", "metalarmor",
        "metalhelmet", "metalscrap", "scrapmetal", "fullmetal", "articmetal", "thighmetal",
        "cuirass_metal", "gorget_metal", "codpiece_metal", "shoulderpad_metal", "shoulderpad_articulated_l_metal",
        "shoulderpad_articulated_r_metal", "shinkneeguard_l_metal", "shinkneeguard_r_metal",
        "shinkneeguardspike_l_metal", "shinkneeguardspike_r_metal", "greave_left", "greave_right",
        "greavescrap", "greavespike", "vambrace_left", "vambrace_right", "vambracescrap", "vambracespike",
        "hat_army", "hat_swat", "hat_tinfoil", "hat_weldersmask", "weldinggoggles",
        "hockeymask_metal", "hockeymask_copper", "hockeymask_gold", "hockeymask_silver"};
    private static final String[] NOT_CLOTHING_METAL = {"hair", "bone", "wood", "tire", "magazine", "leather",
        "burlap", "denim", "rag", "hide", "cloth", "cap", "beret", "baseball", "peaked"};
    // Main thread only. Models stay loaded for the session; clothing names are a small fixed set.
    private static final Map<Model, Float> known = new WeakHashMap<>();
    private static final Map<String, Float> knownClothing = new HashMap<>();

    private MetalModels() {}

    static float of(ModelInstance mi) {
        Model model = mi.model;
        if (model == null) return 0f;
        ItemVisual visual = mi.getItemVisual();
        if (visual != null) {
            String item = visual.getClothingItemName();
            if (item == null || item.isEmpty()) item = visual.getItemType();
            if (item != null && !item.isEmpty()) {
                Float metal = knownClothing.get(item);
                if (metal == null) {
                    if (knownClothing.size() > 2048) knownClothing.clear();
                    metal = clothingNamed(item) ? 1f : 0f;
                    knownClothing.put(item, metal);
                }
                if (metal > 0f) return metal;
            }
        }
        if (!model.isStatic || mi.parent == null) return 0f;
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

    static boolean clothingNamed(String item) {
        if (item == null) return false;
        String name = item.toLowerCase(Locale.ROOT);
        for (String no : NOT_CLOTHING_METAL) if (name.contains(no)) return false;
        for (String yes : CLOTHING_METAL) if (name.contains(yes)) return true;
        return false;
    }
}
