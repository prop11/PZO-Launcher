package com.pzoptimizer.pzoe;

import com.pzoptimizer.AsmSupport;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.FieldNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.TypeInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.Set;
import java.util.function.Consumer;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.TextureDraw;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoObject;
import zombie.iso.fboRenderChunk.FBORenderCell;

public final class RoomVisibility {
    private static final String SELF = "com/pzoptimizer/pzoe/RoomVisibility";
    private static final String CELL = "zombie/iso/fboRenderChunk/FBORenderCell";
    private static final String SQUARE = "Lzombie/iso/IsoGridSquare;";
    private static final String CONSUMER = "Ljava/util/function/Consumer;";
    private static final String SHADER = "zombie/core/skinnedmodel/shader/Shader";
    private static final String VISIBILITY_FIELD = "pzoeRoomVisibility";

    private RoomVisibility() {}

    private static boolean basementBake(IsoGridSquare square) {
        return square != null && square.getZ() < 0 && PixelLight.bakingUnlitOnMainThread();
    }

    public static float visibility(IsoGridSquare square, boolean chunkTexture) {
        if (!chunkTexture || !basementBake(square)) return 1f;
        FBORenderCell cell = FBORenderCell.instance;
        return cell.isBlackedOutBuildingSquare(square) ? 1f - cell.getBlackedOutRoomFadeRatio(square) : 1f;
    }

    // The final sprite modifier applies the fade after the shapers have stripped the baked light.
    public static float fadeBeforeSprite(FBORenderCell cell, IsoGridSquare square) {
        return basementBake(square) ? 0f : cell.getBlackedOutRoomFadeRatio(square);
    }

    public static Consumer<TextureDraw> spriteModifier(Consumer<TextureDraw> modifier, IsoObject object) {
        float visibility = object == null ? 1f : visibility(object.getSquare(), true);
        if (visibility == 1f) return modifier;
        return draw -> {
            if (modifier != null) modifier.accept(draw);
            draw.col0 = shade(draw.col0, visibility);
            draw.col1 = shade(draw.col1, visibility);
            draw.col2 = shade(draw.col2, visibility);
            draw.col3 = shade(draw.col3, visibility);
        };
    }

    static int shade(int abgr, float visibility) {
        return (abgr & 0xff000000)
            | Math.round((abgr & 0xff) * visibility)
            | (Math.round(((abgr >>> 8) & 0xff) * visibility) << 8)
            | (Math.round(((abgr >>> 16) & 0xff) * visibility) << 16);
    }

    public static void modelTint(Shader shader, float red, float green, float blue, float visibility) {
        shader.setTint(red * visibility, green * visibility, blue * visibility);
    }

    static int patch(ClassNode node) {
        return switch (node.name) {
            case "zombie/iso/sprite/IsoSprite" -> patchSprite(node);
            case "zombie/iso/IsoObject" -> moveFade(node, Set.of("prepareToRender",
                "renderAttachedAndOverlaySpritesInternal", "renderOverlaySprites", "renderAnimatedAttachments"));
            case "zombie/iso/IsoGridSquare" -> moveFade(node, Set.of("DoCutawayShader", "DoWallLightingN",
                "DoWallLightingW", "DoWallLightingNW", "renderAttachedSpritesWithNoWallLighting"));
            case CELL -> moveFade(node, Set.of("renderFloor"));
            case "zombie/core/skinnedmodel/model/IsoObjectModelDrawer" -> patchObjectModels(node);
            case "zombie/core/skinnedmodel/model/ItemModelRenderer" -> patchItemModels(node);
            default -> 0;
        };
    }

    private static int moveFade(ClassNode node, Set<String> methods) {
        int changes = 0;
        for (MethodNode method : node.methods) {
            if (methods.contains(method.name)) {
                changes += AsmSupport.redirectCalls(method, CELL, "getBlackedOutRoomFadeRatio", "(" + SQUARE + ")F",
                    SELF, "fadeBeforeSprite", "(L" + CELL + ";" + SQUARE + ")F");
            }
        }
        return changes;
    }

    private static int patchSprite(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, "performRenderFrame",
            "(Lzombie/iso/sprite/IsoSpriteInstance;Lzombie/iso/IsoObject;Lzombie/iso/IsoDirections;IFFF" + CONSUMER + ")V");
        if (method == null) return 0;
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, 8));
        hook.add(new VarInsnNode(Opcodes.ALOAD, 2));
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "spriteModifier",
            "(" + CONSUMER + "Lzombie/iso/IsoObject;)" + CONSUMER, false));
        hook.add(new VarInsnNode(Opcodes.ASTORE, 8));
        method.instructions.insert(hook);
        return 1;
    }

    private static int patchObjectModels(ClassNode node) {
        int changes = 0;
        for (MethodNode method : node.methods) {
            if (!method.name.equals("renderMain")) continue;
            int drawer = -1;
            int square = -1;
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (insn.getNext() instanceof VarInsnNode store && store.getOpcode() == Opcodes.ASTORE) {
                    if (insn instanceof TypeInsnNode cast && cast.getOpcode() == Opcodes.CHECKCAST && cast.desc.equals(node.name)) {
                        drawer = store.var;
                    } else if (insn instanceof MethodInsnNode call && call.owner.equals("zombie/iso/IsoCell")
                            && call.name.equals("getGridSquare") && call.desc.equals("(DDD)" + SQUARE)) {
                        square = store.var;
                    }
                }
                if (drawer >= 0 && square >= 0 && insn instanceof FieldInsnNode field
                        && field.getOpcode() == Opcodes.PUTFIELD && field.owner.equals(node.name)
                        && field.name.equals("renderToChunkTexture")) {
                    method.instructions.insert(insn, capture(node.name, drawer, square, -1));
                    changes++;
                }
            }
        }
        return changes == 0 ? 0 : patchModelTint(node) + changes;
    }

    private static int patchItemModels(ClassNode node) {
        MethodNode method = AsmSupport.findMethod(node, "init", "(Lzombie/inventory/InventoryItem;" + SQUARE + SQUARE
            + "FFFLzombie/core/skinnedmodel/model/Model;Lzombie/scripting/objects/ModelScript;FLzombie/core/ImmutableColor;FZZ)V");
        if (method == null) return 0;
        method.instructions.insert(capture(node.name, 0, 2, 13));
        return patchModelTint(node) + 1;
    }

    private static InsnList capture(String owner, int drawer, int square, int chunkTexture) {
        InsnList hook = new InsnList();
        hook.add(new VarInsnNode(Opcodes.ALOAD, drawer));
        hook.add(new VarInsnNode(Opcodes.ALOAD, square));
        if (chunkTexture < 0) {
            hook.add(new VarInsnNode(Opcodes.ALOAD, drawer));
            hook.add(new FieldInsnNode(Opcodes.GETFIELD, owner, "renderToChunkTexture", "Z"));
        } else {
            hook.add(new VarInsnNode(Opcodes.ILOAD, chunkTexture));
        }
        hook.add(new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "visibility", "(" + SQUARE + "Z)F", false));
        hook.add(new FieldInsnNode(Opcodes.PUTFIELD, owner, VISIBILITY_FIELD, "F"));
        return hook;
    }

    private static int patchModelTint(ClassNode node) {
        node.fields.add(new FieldNode(Opcodes.ACC_PRIVATE, VISIBILITY_FIELD, "F", null, null));
        int changes = 0;
        for (MethodNode method : node.methods) {
            if (!method.name.equals("renderModel")) continue;
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(SHADER)
                        || !call.name.equals("setTint") || !call.desc.equals("(FFF)V")) continue;
                InsnList hook = new InsnList();
                hook.add(new VarInsnNode(Opcodes.ALOAD, 0));
                hook.add(new FieldInsnNode(Opcodes.GETFIELD, node.name, VISIBILITY_FIELD, "F"));
                method.instructions.insertBefore(call, hook);
                method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, SELF, "modelTint",
                    "(L" + SHADER + ";FFFF)V", false));
                changes++;
            }
        }
        return changes;
    }
}
