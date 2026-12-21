package com.pzoptimizer;

import zombie.core.ShaderHelper;
import zombie.core.SpriteRenderer;
import zombie.core.opengl.Shader;
import zombie.core.sprite.GenericSpriteRenderState;
import zombie.core.textures.TextureDraw;
import zombie.viewCone.ChunkRenderShader;

public final class ChunkOpenGLBackend {
    private static final String PZOE_CHUNK_LIGHT_DATA = "com.pzoptimizer.pzoe.PixelLight$ChunkLightData";
    private static ChunkEnd lastProgram;
    private static ChunkEnd sameProgram;
    private static boolean announced;

    private ChunkOpenGLBackend() {}

    public static GenericSpriteRenderState activeState() {
        return SpriteRenderer.instance.states.getPopulatingActiveState();
    }

    public static void finishChunk(GenericSpriteRenderState state, int first) {
        if (ChunkOpenGLBackendPatch.commandReady && !AhriBenchSwitches.stockWorld && state == activeState() && !ViewpointStanddownGovernor.ownViewNow()) {
            markChunk(state, first);
        }
    }

    static void markChunk(GenericSpriteRenderState state, int first) {
        if (state.numSprites - first < 3) return;
        TextureDraw start = state.sprite[first];
        TextureDraw end = state.sprite[state.numSprites - 1];
        if (start.type != TextureDraw.Type.StartShader || start.a <= 0 || start.tex1 == null
                || start.future != null || !isEnd(end) || end.drawer != null) return;
        // PZOE stores lighting coordinates on the shader command and reads them in the unchanged start callback.
        if (start.drawer != null && !start.drawer.getClass().getName().equals(PZOE_CHUNK_LIGHT_DATA)) return;

        if (lastProgram == null || lastProgram.program != start.a) {
            lastProgram = new ChunkEnd(start.a, false);
            sameProgram = new ChunkEnd(start.a, true);
        }
        if (first > 0) {
            TextureDraw previous = state.sprite[first - 1];
            if (isEnd(previous) && previous.drawer == lastProgram) {
                previous.drawer = sameProgram;
            }
        }
        end.drawer = lastProgram;
        // EndShader commands normally omit this list. Clear the marker before the slot is reused.
        state.postRender.add(end);
    }

    public static void useProgram(int program, TextureDraw command) {
        if (program != 0 || !(command.drawer instanceof ChunkEnd end) || !end.continues
                || !knownChunkProgram(end.program) || Shader.ShaderMap.containsKey(0)) {
            ShaderHelper.glUseProgramObjectARB(program);
        } else {
            Extensions.ahriChunkKept(end.program);
            if (!announced) {
                announced = true;
                PZOLogger.info("[ChunkOpenGLBackend] Keeping the chunk shader bound across adjacent chunk draws");
            }
        }
    }

    public static boolean releaseEnd(TextureDraw command) {
        if (!(command.drawer instanceof ChunkEnd)) return false;
        command.drawer = null;
        return true;
    }

    private static boolean isEnd(TextureDraw command) {
        return command.type == TextureDraw.Type.StartShader && command.a == 0 && command.future == null;
    }

    private static boolean knownChunkProgram(int program) {
        Shader shader = Shader.ShaderMap.get(program);
        return shader != null && shader.getClass() == ChunkRenderShader.class;
    }

    private static final class ChunkEnd extends TextureDraw.GenericDrawer {
        final int program;
        final boolean continues;

        ChunkEnd(int program, boolean continues) {
            this.program = program;
            this.continues = continues;
        }

        @Override
        public void render() {}
    }
}
