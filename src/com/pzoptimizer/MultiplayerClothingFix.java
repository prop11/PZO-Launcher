package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.List;
import zombie.core.skinnedmodel.population.Outfit;
import zombie.core.skinnedmodel.population.OutfitManager;
import zombie.network.GameServer;

public final class MultiplayerClothingFix {
    static final String WORN_ITEMS = "zombie/characters/WornItems/WornItems";
    static final String OUTFIT_MANAGER = "zombie/core/skinnedmodel/population/OutfitManager";

    private MultiplayerClothingFix() {}

    static boolean patchWornItems(ClassNode node) {
        MethodNode save = AsmSupport.findMethod(node, "save", "(Ljava/nio/ByteBuffer;)V");
        if (save == null) return false;

        MethodInsnNode shortType = null;
        for (AbstractInsnNode instruction : save.instructions) {
            if (instruction instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && call.owner.equals("zombie/inventory/InventoryItem") && call.name.equals("getType")
                    && call.desc.equals("()Ljava/lang/String;")) {
                if (shortType != null) return false;
                shortType = call;
            }
        }
        if (shortType == null) return false;

        // The stock reader accepts a qualified type in the same string field.
        shortType.name = "getFullType";
        return true;
    }

    static boolean patchOutfitManager(ClassNode node) {
        MethodNode loaded = AsmSupport.findMethod(node, "loaded", "()V");
        if (loaded == null) return false;

        MethodInsnNode loadItems = null;
        for (AbstractInsnNode instruction : loaded.instructions) {
            if (instruction instanceof MethodInsnNode call && call.owner.equals(OUTFIT_MANAGER)
                    && call.name.equals("loadAllClothingItems") && call.desc.equals("()V")) {
                if (loadItems != null) return false;
                loadItems = call;
            }
        }
        if (loadItems == null) return false;

        InsnList preload = new InsnList();
        preload.add(new VarInsnNode(Opcodes.ALOAD, 0));
        preload.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "com/pzoptimizer/MultiplayerClothingFix",
            "preloadModOutfits", "(L" + OUTFIT_MANAGER + ";)V", false));
        loaded.instructions.insert(loadItems, preload);
        return true;
    }

    public static void preloadModOutfits(OutfitManager manager) {
        if (!GameServer.server) return;

        // Server startup drains the asset queue after OutfitManager.init, before zombies can die.
        preloadModOutfits(manager.maleOutfits);
        preloadModOutfits(manager.femaleOutfits);
    }

    private static void preloadModOutfits(List<Outfit> outfits) {
        for (Outfit outfit : outfits) {
            if (outfit.modId != null && !outfit.modId.equals("game")) {
                outfit.loadItems();
            }
        }
    }
}
