package com.pzoptimizer;

import java.util.HashMap;
import zombie.core.opengl.ShaderProgram.Uniform;

public final class AhriShaderUniformTable extends HashMap<String, Uniform> {
    private static final long serialVersionUID = 1L;
    private transient volatile Index index;

    @Override
    public Uniform get(Object key) {
        Index active = index;
        if (active == null || !(key instanceof String name)) return super.get(key);

        int slot = slot(name, active.mask);
        String found;
        while ((found = active.names[slot]) != null) {
            if (found.equals(name)) return active.uniforms[slot];
            slot = (slot + 1) & active.mask;
        }
        return null;
    }

    @Override
    public Uniform put(String name, Uniform uniform) {
        index = null;
        return super.put(name, uniform);
    }

    @Override
    public void clear() {
        index = null;
        super.clear();
    }

    public static void publish(HashMap<String, Uniform> uniforms) {
        // Shader programs instantiated before a late agent attachment still own their original map.
        if (!(uniforms instanceof AhriShaderUniformTable table) || uniforms.isEmpty()) return;
        int capacity = Integer.highestOneBit(uniforms.size()) << 2;
        var next = new Index(new String[capacity], new Uniform[capacity], capacity - 1);
        for (var entry : uniforms.entrySet()) {
            String name = entry.getKey();
            if (name == null) continue;
            int slot = slot(name, next.mask);
            while (next.names[slot] != null) slot = (slot + 1) & next.mask;
            next.names[slot] = name;
            next.uniforms[slot] = entry.getValue();
        }
        table.index = next;
    }

    private static int slot(String name, int mask) {
        int hash = name.hashCode();
        return (hash ^ (hash >>> 16)) & mask;
    }

    private record Index(String[] names, Uniform[] uniforms, int mask) {}
}
