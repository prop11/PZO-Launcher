package com.pzoptimizer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.NVPrimitiveRestart;
import zombie.core.VBO.GLVertexBufferObject;
import zombie.core.opengl.VBORenderer;
import zombie.core.opengl.VBORendererCommands;

public final class AhriVboSubmission {
    // Leave the fixed primitive restart index (0xffff) on the indexed path.
    private static final int SEQUENTIAL_COUNT = 0xffff;
    private static final ThreadLocal<Submission> CURRENT = ThreadLocal.withInitial(Submission::new);

    private AhriVboSubmission() {}

    public static void submit(VBORendererCommands commands, GLVertexBufferObject ibo, ByteBuffer indices,
                              ArrayList<?> finished, Object current) {
        var context = CURRENT.get();
        boolean arrays = !context.arrays && RunFields.ACCESS != null && canDrawArrays()
            && context.sequential(indices, finished, current);
        if (!arrays) {
            ibo.bufferData(indices);
        } else if (!context.announced) {
            context.announced = true;
            PZOLogger.info("[Ahri] Using array draws for sequential VBORenderer batches");
        }
        invoke(commands, context, arrays);
    }

    public static void submitEmpty(VBORendererCommands commands) {
        invoke(commands, CURRENT.get(), false);
    }

    private static void invoke(VBORendererCommands commands, Submission context, boolean arrays) {
        boolean previous = context.arrays;
        context.arrays = arrays;
        try {
            commands.invoke();
        } finally {
            context.arrays = previous;
        }
    }

    public static void draw(int mode, int first, int end, int count, int type, long offset) {
        if (CURRENT.get().arrays) {
            GL11C.glDrawArrays(mode, first, count);
        } else {
            GL12.glDrawRangeElements(mode, first, end, count, type, offset);
        }
    }

    private static org.lwjgl.opengl.GLCapabilities restartContext;
    private static long restartCheckedNs;
    private static boolean restartOff;

    private static boolean canDrawArrays() {
        var capabilities = GL.getCapabilities();
        if (!capabilities.OpenGL31 || AhriBenchSwitches.stockWorld || ViewpointStanddownGovernor.ownViewNow()) return false;
        // A state query on every flush can make a threaded driver wait. Neither the game nor PZO turns primitive
        // restart on, so I only look again once a second, in case another mod does.
        long now = System.nanoTime();
        if (capabilities != restartContext || now - restartCheckedNs > 1_000_000_000L) {
            restartContext = capabilities;
            restartCheckedNs = now;
            restartOff = !GL11C.glIsEnabled(GL31.GL_PRIMITIVE_RESTART)
                && (!capabilities.GL_NV_primitive_restart || !GL11C.glIsEnabled(NVPrimitiveRestart.GL_PRIMITIVE_RESTART_NV));
        }
        return restartOff;
    }

    private static final class Submission {
        boolean arrays;
        boolean announced;
        ByteBuffer sequence;

        boolean sequential(ByteBuffer indices, ArrayList<?> finished, Object current) {
            if (indices.position() != 0 || indices.order() != ByteOrder.nativeOrder()) return false;
            int limit = indices.limit();
            if (limit == 0) return false;
            try {
                for (int i = 0; i < finished.size(); i++) {
                    if (!sequentialRun(indices, limit, finished.get(i))) return false;
                }
                return current == null || sequentialRun(indices, limit, current);
            } finally {
                indices.limit(limit).position(0);
            }
        }

        private boolean sequentialRun(ByteBuffer indices, int limit, Object run) {
            var fields = RunFields.ACCESS;
            int count = (int) fields.count.get(run);
            if (count == 0) return true;
            int first = (int) fields.first.get(run);
            int offset = (int) fields.offset.get(run);
            if (count < 0 || first < 0 || count > SEQUENTIAL_COUNT - first
                    || offset < 0 || offset > limit / Short.BYTES - count) return false;

            if (sequence == null) {
                sequence = ByteBuffer.allocateDirect(SEQUENTIAL_COUNT * Short.BYTES).order(ByteOrder.nativeOrder());
                for (int i = 0; i < SEQUENTIAL_COUNT; i++) sequence.putShort(i * Short.BYTES, (short) i);
            }
            // The same vertex numbers must reach the shader, even for batches with several formats and strides.
            sequence.clear().position(first * Short.BYTES).limit((first + count) * Short.BYTES);
            indices.limit(limit).position(offset * Short.BYTES).limit((offset + count) * Short.BYTES);
            return indices.mismatch(sequence) == -1;
        }
    }

    private record RunFields(VarHandle first, VarHandle offset, VarHandle count) {
        static final RunFields ACCESS = resolve();

        private static RunFields resolve() {
            try {
                Class<?> run = Class.forName("zombie.core.opengl.VBORenderer$Run", false, VBORenderer.class.getClassLoader());
                var lookup = MethodHandles.privateLookupIn(run, MethodHandles.lookup());
                return new RunFields(lookup.findVarHandle(run, "startVertex", int.class),
                    lookup.findVarHandle(run, "startIndex", int.class), lookup.findVarHandle(run, "vertexCount", int.class));
            } catch (ReflectiveOperationException | LinkageError failure) {
                PZOLogger.info("[Ahri] VBORenderer run fields unavailable, using indexed draws");
                return null;
            }
        }
    }
}
