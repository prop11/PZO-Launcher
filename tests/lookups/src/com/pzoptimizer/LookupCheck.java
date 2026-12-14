package com.pzoptimizer;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.lwjgl.util.vector.Vector4f;
import sun.misc.Unsafe;
import zombie.characters.component.FrameKeeperComponent;
import zombie.characters.ecs.ECSComponent;
import zombie.characters.ecs.ECSEntity;
import zombie.core.rendering.InstancedBuffer;
import zombie.core.rendering.ShaderBufferData;
import zombie.core.rendering.ShaderParameter;
import zombie.core.rendering.ShaderPropertyBlock;
import zombie.core.skinnedmodel.animation.AnimationPlayer;
import zombie.core.skinnedmodel.model.SkinningData;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.iso.IsoObject;

public final class LookupCheck {
    private static final List<Object> values = new ArrayList<>();
    private static boolean enabled;
    private static Unsafe unsafe;

    public static void main(String[] args) {
        try {
            enabled = Boolean.parseBoolean(args[0]);
            for (String owner : LookupAgent.TARGETS) Class.forName(owner.replace('/', '.'), false, LookupCheck.class.getClassLoader());
            unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
            bones();
            shaders();
            ecs();
            System.out.println("RESULT " + values);
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
    }

    private static void bones() throws Exception {
        var player = (AnimationPlayer) unsafe.allocateInstance(AnimationPlayer.class);
        var skinning = field(AnimationPlayer.class, "skinningData");
        var indices = new HashMap<String, Integer>();
        indices.put("root", 1);
        indices.put("hand", 7);
        var data = new SkinningData(new HashMap<>(), List.of(), List.of(), List.of(), List.of(), indices);
        values.add(player.getSkinningBoneIndex("root", 51));
        skinning.set(player, data);
        values.add(player.getSkinningBoneIndex(new String("root"), 52));
        if (enabled) {
            var threadCache = (ThreadLocal<?>) field(LookupMemo.class, "BONES").get(null);
            require(java.util.Arrays.stream((Object[]) threadCache.get()).anyMatch(memo -> memo != null), "bone memo absent");
        }
        indices.replace("root", 2);
        values.add(player.getSkinningBoneIndex("root", 53));
        indices.entrySet().stream().filter(e -> e.getKey().equals("hand")).findFirst().orElseThrow().setValue(8);
        values.add(player.getSkinningBoneIndex("hand", 54));
        indices.remove("root");
        indices.put("neck", 3);
        values.add(player.getSkinningBoneIndex("root", 55));
        values.add(player.getSkinningBoneIndex("neck", 56));
        indices.put(null, 11);
        values.add(player.getSkinningBoneIndex(null, 57));
        indices.put("root", null);
        recordFailure(() -> player.getSkinningBoneIndex("root", 58));
        data.boneIndices = new HashMap<>(java.util.Map.of("root", 5));
        values.add(player.getSkinningBoneIndex("root", 59));
        data.boneIndices.clear();
        values.add(player.getSkinningBoneIndex("root", 5000));
        data.boneIndices = new HashMap<>() {
            @Override public boolean containsKey(Object key) { return true; }
            @Override public Integer get(Object key) { return 61; }
        };
        values.add(player.getSkinningBoneIndex("root", 60));
    }

    @SuppressWarnings("unchecked")
    private static void shaders() throws Exception {
        var block = new ShaderPropertyBlock();
        var source = new ShaderPropertyBlock();
        block.SetVector4("color", 1, 2, 3, 4);
        block.SetVector4(new String("color"), new Vector4f(4, 3, 2, 1));
        checkOwnerMemo(block);
        vector(block.GetParameter("color"));
        var map = (HashMap<String, ShaderParameter>) field(ShaderPropertyBlock.class, "parameters").get(block);
        var replacement = new ShaderParameter("color", new Vector4f(8, 8, 8, 8));
        map.put("color", replacement);
        block.SetVector4("color", 5, 6, 7, 8);
        require(block.GetParameter("color") == replacement, "shader parameter identity changed");
        vector(replacement);
        source.SetVector4("other", 9, 8, 7, 6);
        source.SetVector4("color", 2, 4, 6, 8);
        block.CopyParameters(source);
        vector(block.GetParameter("color"));
        block.SetShader((Shader) unsafe.allocateInstance(Shader.class));
        block.SetVector4("other", new Vector4f(4, 5, 6, 7));
        block.SetShader(null);
        vector(block.GetParameter("other"));
        map.clear();
        block.SetVector4("color", 3, 2, 1, 0);
        vector(block.GetParameter("color"));
        block.SetVector4("color", 7, 8, 9, 10);
        var beforeShader = block.GetParameter("color");
        var shader = (Shader) unsafe.allocateInstance(Shader.class);
        var buffer = (InstancedBuffer) unsafe.allocateInstance(InstancedBuffer.class);
        var layout = (ShaderBufferData) unsafe.allocateInstance(ShaderBufferData.class);
        layout.parameters = new HashMap<>();
        layout.parameters.put("color", new ShaderParameter("color", new Vector4f(1, 3, 5, 7)));
        field(ShaderBufferData.class, "size").setInt(layout, 16);
        field(InstancedBuffer.class, "bufferData").set(buffer, layout);
        field(Shader.class, "instanced").setBoolean(shader, true);
        shader.instancedData = buffer;
        block.SetShader(shader);
        try {
            var afterShader = block.GetParameter("color");
            require(beforeShader != afterShader, "shader change did not replace the parameter");
            block.SetVector4("color", new Vector4f(2, 4, 6, 8));
            vector(afterShader);
            vector(beforeShader);
        } finally {
            block.SetShader(null);
        }
        recordFailure(() -> block.SetVector4(null, 6, 7, 8, 9));
    }

    private static void ecs() throws Exception {
        var owner = (IsoObject) unsafe.allocateInstance(IsoObject.class);
        var map = new HashMap<Class<? extends ECSComponent>, ECSComponent>();
        field(IsoObject.class, "ecsComponentMap").set(owner, map);
        var first = component(1);
        var second = component(2);
        owner.setECSComponent(first);
        values.add(owner.tryGetECSComponent(FrameKeeperComponent.class).getFrameNo());
        checkOwnerMemo(owner);
        owner.setECSComponent(second);
        values.add(owner.tryGetECSComponent(FrameKeeperComponent.class).getFrameNo());
        var third = component(3);
        map.replace(FrameKeeperComponent.class, third);
        require(owner.tryGetECSComponent(FrameKeeperComponent.class) == third, "ECS map replacement was stale");
        values.add(owner.tryGetECSComponent(FrameKeeperComponent.class).getFrameNo());
        values.add(owner.tryGetECSComponent(SpecialFrame.class) == null);
        map.remove(FrameKeeperComponent.class);
        values.add(owner.tryGetECSComponent(FrameKeeperComponent.class) == null);
        owner.setECSComponent(first);
        owner.removeECSComponent(FrameKeeperComponent.class);
        values.add(owner.tryGetECSComponent(FrameKeeperComponent.class) == null);
        recordFailure(() -> owner.tryGetECSComponent(null));
        ECSEntity other = () -> map;
        map.put(FrameKeeperComponent.class, first);
        require(other.tryGetECSComponent(FrameKeeperComponent.class) == first, "non-IsoObject did not fall through");
        recordFailure(() -> ((ECSEntity) () -> null).tryGetECSComponent(FrameKeeperComponent.class));
    }

    private static FrameKeeperComponent component(int frame) {
        var component = new FrameKeeperComponent();
        component.setFrameNo(frame);
        return component;
    }

    private static void checkOwnerMemo(Object owner) throws Exception {
        if (enabled) require(field(owner.getClass(), LookupMemo.FIELD).get(owner) != null, "owner memo absent");
    }

    private static void vector(ShaderParameter parameter) {
        var vector = parameter.GetVector4();
        values.add(List.of(vector.x, vector.y, vector.z, vector.w));
    }

    private static void recordFailure(Runnable call) {
        try {
            call.run();
            values.add("no exception");
        } catch (RuntimeException failure) {
            values.add(failure.getClass().getSimpleName());
        }
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class SpecialFrame extends FrameKeeperComponent {}
}
