package com.pzoptimizer;

final class ZombiePaletteShader {
    private static final String UNIFORM = "uniform mat4 MatrixPalette[60];";
    private static final String LOOKUP = "MatrixPalette[int(boneIndices.";
    private static final String[] COMPONENTS = {"x", "y", "z", "w"};

    private ZombiePaletteShader() {}

    static boolean compatible(String source) {
        int declaration = source.indexOf(UNIFORM);
        if (declaration < 0 || declaration != source.lastIndexOf(UNIFORM)) return false;
        for (String component : COMPONENTS) {
            if (!source.contains(LOOKUP + component + ")]")) return false;
        }
        return true;
    }

    static String rewrite(String source, boolean ssbo) {
        if (!compatible(source)) return source;
        String code = source.replace(UNIFORM, UNIFORM + """

            uniform samplerBuffer pzoZombiePalette;
            uniform int pzoZombiePaletteBase;
            uniform vec2 pzoZombiePaletteBlend;
            mat4 pzoReadZombieBone(int p) {
                return transpose(mat4(texelFetch(pzoZombiePalette, p),
                                      texelFetch(pzoZombiePalette, p + 1),
                                      texelFetch(pzoZombiePalette, p + 2),
                                      texelFetch(pzoZombiePalette, p + 3)));
            }
            mat4 pzoLoadZombieBone(int bone) {
                if (pzoZombiePaletteBase == 0) return MatrixPalette[bone];
                int index = bone * 4;
                mat4 first = pzoReadZombieBone(pzoZombiePaletteBase - 1 + index);
                if (pzoZombiePaletteBlend.x == 0.0) return first;
                mat4 second = pzoReadZombieBone(int(pzoZombiePaletteBlend.x) - 1 + index);
                return first * (1.0 - pzoZombiePaletteBlend.y) + second * pzoZombiePaletteBlend.y;
            }
            """);
        for (String component : COMPONENTS) {
            String fetch = LOOKUP + component + ")]";
            code = code.replace(fetch, "pzoLoadZombieBone(int(boneIndices." + component + "))");
        }
        if (ssbo) {
            code = code.replace("#version 330", "#version 430")
                .replace("uniform samplerBuffer pzoZombiePalette;", """
                    layout(std430) readonly buffer PzoZombiePaletteRows {
                        vec4 pzoZombiePalette[];
                    };
                    """);
            for (String offset : new String[]{"p", "p + 1", "p + 2", "p + 3"}) {
                code = code.replace("texelFetch(pzoZombiePalette, " + offset + ")", "pzoZombiePalette[" + offset + "]");
            }
        }
        return code;
    }

}
