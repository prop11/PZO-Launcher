package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.AbstractInsnNode;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.FieldInsnNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.MethodNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.util.Arrays;
import zombie.core.textures.Texture;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunkLevel;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoWorld;
import zombie.iso.fboRenderChunk.FBORenderCutaways;
import zombie.iso.objects.RainManager;

/**
 * Cheaper rain splashes. Vanilla rolls 64 synchronized random checks per chunk level per frame; I jump straight to the
 * next hit with a geometric skip instead, which is the same distribution with about 1% of the random calls. Indoor,
 * vegetation, and air squares are filtered before arming a splash, and invisible splashes skip lighting queries. The 4 splash
 * frame textures are also cached so each splash doesn't do a HashMap lookup and a string concat.
 */
public final class RainSplashGovernor {

    public static volatile boolean active = true;

    private static final Texture[] SPLASH_TEXTURES = new Texture[4];
    private static volatile boolean texturesLoaded = false;

    // Small 64-bit LCG for the splash skips
    private static long rngSeed = 0x5DEECE66DL;
    private static int skipCount = 0;

    private RainSplashGovernor() {}

    private static double nextUniform() {
        rngSeed = (rngSeed * 0x5DEECE66DL + 0xBL) & 0xFFFFFFFFFFFFL;
        return (double) rngSeed / (double) 0x1000000000000L;
    }

    private static int calculateSkip(int divisor) {
        if (divisor <= 1) return 0;
        double u = nextUniform();
        if (u <= 0.0) u = 1e-7;
        double p = 1.0 / divisor;
        int s = (int) (Math.log(u) / Math.log(1.0 - p));
        return Math.max(0, s);
    }

    public static void updateRainSplashes(IsoChunkLevel level) {
        if (level == null) return;

        if (level.rainSplashFrameNum == IsoCamera.frameState.frameCount) {
            return;
        }
        level.rainSplashFrameNum = IsoCamera.frameState.frameCount;

        IsoCell cell = (IsoWorld.instance != null) ? IsoWorld.instance.currentCell : null;
        int cellIntensity = (cell != null) ? cell.getRainIntensity() : 0;
        boolean isRaining = cellIntensity > 0 || (RainManager.isRaining() && RainManager.rainIntensity > 0.0F);

        if (!isRaining) {
            if (level.raining) {
                level.raining = false;
                Arrays.fill(level.rainSplashFrame, -1.0F);
            }
            return;
        }

        level.raining = true;
        if (IsoCamera.frameState.paused) {
            return;
        }

        int intensity = cellIntensity;
        if (intensity <= 0) {
            intensity = Math.min((int) Math.floor(RainManager.rainIntensity / 0.2F) + 1, 5);
        }

        int baseChance = (int) (5.0F / intensity) * 100;
        int lockFPS = AhriFrameCap.lockFps();
        int divisor = (int) (baseChance * (lockFPS / 30.0F));
        if (divisor < 1) divisor = 1;

        float step = 0.08F * (30.0F / lockFPS);
        float[] frames = level.rainSplashFrame;
        byte[] flags = level.rainFlags;
        IsoGridSquare[] squares = level.squares;
        int len = frames.length;

        for (int i = 0; i < len; i++) {
            float f = frames[i];
            if (f < 0.0F) {
                if (skipCount == 0) {
                    // Only arm splashes on exterior solid non-vegetation squares so indoor/air levels never burn render work
                    IsoGridSquare sq = (squares != null && i < squares.length) ? squares[i] : null;
                    if (sq != null && sq.isExteriorCache && !sq.isVegitationCache && sq.isSolidFloorCache) {
                        frames[i] = 0.0F;
                        flags[i] = (byte) (flags[i] | 2);
                    }
                    skipCount = calculateSkip(divisor);
                } else {
                    skipCount--;
                }
            } else {
                f += step;
                if (f >= 1.0F) {
                    frames[i] = -1.0F;
                } else {
                    frames[i] = f;
                }
            }
        }
    }

    public static void renderRainSplashes(IsoChunkLevel level, int playerIndex) {
        if (level == null || !level.raining) return;
        float[] frames = level.rainSplashFrame;
        byte[] flags = level.rainFlags;
        IsoGridSquare[] squares = level.squares;
        FBORenderCutaways.ChunkLevelData cutawayLevel = null;

        for (int i = 0, len = frames.length; i < len; i++) {
            float f = frames[i];
            if (f < 0.0F) continue;
            IsoGridSquare sq = (squares != null && i < squares.length)
                ? squares[i]
                : (level.chunk != null ? level.chunk.getGridSquare(i & 7, i >>> 3, level.level) : null);
            if (sq == null) continue;
            if (cutawayLevel == null) {
                cutawayLevel = level.chunk.getCutawayDataForLevel(level.level);
            }
            if (cutawayLevel != null && cutawayLevel.shouldRenderSquare(playerIndex, sq)) {
                if (sq.isExteriorCache && !sq.isVegitationCache && sq.isSolidFloorCache && sq.isCouldSee(playerIndex)) {
                    sq.renderRainSplash(playerIndex, sq.getLightInfo(playerIndex), f, (flags[i] & 2) != 0);
                }
                // Stock consumes the new-position flag after cutaway accepts the square, even if its splash is invisible.
                flags[i] = (byte) (flags[i] & -3);
            }
        }
    }

    public static Texture getSplashTexture(String name) {
        if (!active) {
            return Texture.getSharedTexture(name);
        }
        if (!texturesLoaded) {
            for (int i = 0; i < 4; i++) {
                SPLASH_TEXTURES[i] = Texture.getSharedTexture("RainSplash_00_" + i);
            }
            texturesLoaded = true;
        }
        if (name != null && name.startsWith("RainSplash_00_") && name.length() == 15) {
            int frame = name.charAt(14) - '0';
            if (frame >= 0 && frame < 4) {
                Texture t = SPLASH_TEXTURES[frame];
                if (t != null) return t;
            }
        }
        return Texture.getSharedTexture(name);
    }

    /** Transformer for IsoChunkLevel: hooks updateRainSplashes() and renderRainSplashes(int). */
    public static boolean patchChunkLevel(ClassNode node) {
        boolean changed = false;
        MethodNode m = AsmSupport.findMethod(node, "updateRainSplashes", "()V");
        if (m != null) {
            var stock = new LabelNode();
            InsnList list = new InsnList();
            list.add(new FieldInsnNode(Opcodes.GETSTATIC, "com/pzoptimizer/RainSplashGovernor", "active", "Z"));
            list.add(new JumpInsnNode(Opcodes.IFEQ, stock));
            list.add(new VarInsnNode(Opcodes.ALOAD, 0));
            list.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "com/pzoptimizer/RainSplashGovernor",
                "updateRainSplashes",
                "(Lzombie/iso/IsoChunkLevel;)V",
                false
            ));
            list.add(new InsnNode(Opcodes.RETURN));
            list.add(stock);
            m.instructions.insert(list);
            changed = true;
        }
        MethodNode r = AsmSupport.findMethod(node, "renderRainSplashes", "(I)V");
        if (r != null) {
            var stock = new LabelNode();
            InsnList list = new InsnList();
            list.add(new FieldInsnNode(Opcodes.GETSTATIC, "com/pzoptimizer/RainSplashGovernor", "active", "Z"));
            list.add(new JumpInsnNode(Opcodes.IFEQ, stock));
            list.add(new VarInsnNode(Opcodes.ALOAD, 0));
            list.add(new VarInsnNode(Opcodes.ILOAD, 1));
            list.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "com/pzoptimizer/RainSplashGovernor",
                "renderRainSplashes",
                "(Lzombie/iso/IsoChunkLevel;I)V",
                false
            ));
            list.add(new InsnNode(Opcodes.RETURN));
            list.add(stock);
            r.instructions.insert(list);
            changed = true;
        }
        return changed;
    }

    /** Transformer for IsoGridSquare: sends Texture.getSharedTexture in renderRainSplash to getSplashTexture. */
    public static boolean patchGridSquare(ClassNode node) {
        boolean changed = false;
        for (MethodNode m : node.methods) {
            if ("renderRainSplash".equals(m.name)) {
                for (AbstractInsnNode insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                    if (insn instanceof MethodInsnNode mi && mi.getOpcode() == Opcodes.INVOKESTATIC
                            && "zombie/core/textures/Texture".equals(mi.owner)
                            && "getSharedTexture".equals(mi.name)
                            && "(Ljava/lang/String;)Lzombie/core/textures/Texture;".equals(mi.desc)) {
                        mi.owner = "com/pzoptimizer/RainSplashGovernor";
                        mi.name = "getSplashTexture";
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }
}
