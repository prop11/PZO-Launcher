package com.pzoptimizer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds an instanced copy of the live character shader (basicEffect.vert / .frag with every mod and PZOE patch
 * applied), so zombies can be drawn in instanced batches without losing what those patches add.
 *
 * Every non-sampler uniform moves into the per-instance struct of the instancedData buffer (the layout the game's
 * util/instancing include uses, so its ShaderBufferData fills the struct from each draw's property block by name).
 * References read straight from the buffer: no copies per vertex. The five stock light pairs map onto the game's
 * LightDirection[5] / LightColour[5] arrays and ModelViewProjection onto mvp * transform, as in the game's own
 * instanced shader. The diffuse texture comes from the instance texture array.
 *
 * Anything it can't place for sure (a uniform block, an odd declaration, a local or parameter with a uniform's name,
 * other uses of the diffuse sampler, compatibility built-ins) returns null, and characters keep stock drawing.
 */
public final class InstancedModelShader {

    /** Names kept as plain uniforms: the same for every zombie in a batch. */
    static final java.util.Set<String> SHARED = java.util.Set.of("PZOModelLightInfo", "PZOMoreLights");

    public static final class Member {
        public final String type, name;
        public final int length;      // 0 = not an array
        public final String initial;  // GLSL default from the declaration, or null

        Member(String type, String name, int length, String initial) {
            this.type = type;
            this.name = name;
            this.length = length;
            this.initial = initial;
        }

        String decl() {
            return type + " " + name + (length > 0 ? "[" + length + "]" : "") + ";";
        }
    }

    /** The numbers of a scalar or vecN(...) initializer, or null when it is anything else. */
    public static float[] parseInitial(String text) {
        if (text == null) return null;
        String t = text.trim();
        java.util.regex.Matcher m = Pattern.compile("^(?:vec[234]\\s*\\((.*)\\)|(.*))$").matcher(t);
        if (!m.matches()) return null;
        String body = m.group(1) != null ? m.group(1) : m.group(2);
        String[] parts = body.split(",");
        float[] out = new float[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) out[i] = Float.parseFloat(parts[i].trim());
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    public static final class Result {
        public final String vert, frag;
        public final List<Member> members;
        public final String failure;

        Result(String vert, String frag, List<Member> members, String failure) {
            this.vert = vert;
            this.frag = frag;
            this.members = members;
            this.failure = failure;
        }
    }

    private static final Pattern UNIFORM = Pattern.compile(
        "^\\s*uniform\\s+(\\w+)\\s+(\\w+)\\s*(?:\\[\\s*(\\d+)\\s*\\])?\\s*(?:=\\s*([^;]+?))?\\s*;\\s*(?://.*)?$");
    private static final Pattern LIGHT = Pattern.compile("Light([0-4])(Direction|Colour)");
    private static final String INST = "instancedStructs[instanceID]";
    private static final int INSTANCE_MAX = 128;

    // what the game's instanced struct carries besides the shader's own uniforms
    private static final String[][] FIXED = {
        {"vec3", "LightDirection", "5"}, {"vec3", "LightColour", "5"}, {"mat4", "transform", "0"}, {"mat4", "mvp", "0"},
    };

    private InstancedModelShader() {}

    public static Result generate(String vert, String frag) {
        return generate(vert, frag, false);
    }

    static Result generate(String vert, String frag, boolean ordered) {
        try {
            Map<String, Member> members = new LinkedHashMap<>();
            for (String[] f : FIXED) members.put(f[1], new Member(f[0], f[1], Integer.parseInt(f[2]), null));
            String v = strip(vert, members, false);
            String f = strip(frag, members, true);
            members.remove("ModelViewProjection");
            for (int i = 0; i < 5; i++) {
                members.remove("Light" + i + "Direction");
                members.remove("Light" + i + "Colour");
            }
            if (ordered) {
                members.remove("MatrixPalette");
                members.put("PzoPaletteBase", new Member("int", "PzoPaletteBase", 0, null));
                v = v.replaceAll("MatrixPalette\\[(int\\(boneIndices\\.[xyzw]\\))\\]", "pzoOrderedBone($1)");
                if (v.contains("MatrixPalette")) throw new Unsupported("unknown ordered bone lookup");
            }
            String block = block(members.values());
            v = vertex(v, block, members);
            if (ordered) {
                int main = v.indexOf("void main");
                v = v.substring(0, main) + """
                    layout(std430) readonly buffer PzoZombiePaletteRows { vec4 pzoPaletteRows[]; };
                    mat4 pzoOrderedBone(int bone) {
                        int p = instancedStructs[instanceID].PzoPaletteBase + bone * 4;
                        return transpose(mat4(pzoPaletteRows[p], pzoPaletteRows[p + 1],
                                              pzoPaletteRows[p + 2], pzoPaletteRows[p + 3]));
                    }
                    """ + v.substring(main);
            }
            f = fragment(f, block, members);
            return new Result(v, f, new ArrayList<>(members.values()), null);
        } catch (Unsupported e) {
            return new Result(null, null, List.of(), e.getMessage());
        }
    }

    private static final class Unsupported extends RuntimeException {
        Unsupported(String why) {
            super(why, null, false, false);
        }
    }

    // Takes the uniform declarations out, into members; samplers and shared names stay
    private static String strip(String src, Map<String, Member> members, boolean frag) {
        StringBuilder out = new StringBuilder();
        for (String line : src.split("\n", -1)) {
            if (!line.contains("uniform")) {
                out.append(line).append('\n');
                continue;
            }
            Matcher m = UNIFORM.matcher(line.stripTrailing());
            if (!m.matches()) throw new Unsupported("unreadable uniform line: " + line.trim());
            String type = m.group(1), name = m.group(2);
            int length = m.group(3) == null ? 0 : Integer.parseInt(m.group(3));
            if (type.startsWith("sampler") || SHARED.contains(name)) {
                if (frag && name.equals("Texture")) continue; // the instance texture array replaces it
                out.append(line).append('\n');
                continue;
            }
            Member known = members.get(name);
            if (known != null) {
                if (!known.type.equals(type) || known.length != length) throw new Unsupported("uniform " + name + " declared two ways");
                continue;
            }
            members.put(name, new Member(type, name, length, m.group(4) == null ? null : m.group(4).trim()));
        }
        return out.toString();
    }

    private static String block(Iterable<Member> members) {
        StringBuilder b = new StringBuilder("struct InstancedStruct {\n    vec2 textureSize;\n    int textureIndex;\n");
        for (Member m : members) b.append("    ").append(m.decl()).append('\n');
        b.append("};\nlayout (std430) buffer instancedData {\n    InstancedStruct instancedStructs[").append(INSTANCE_MAX)
            .append("];\n};\n");
        return b.toString();
    }

    private static String vertex(String src, String block, Map<String, Member> members) {
        String body = references(src, members);
        body = header(body, "#version 430 core\n", "flat out int instanceID;\n" + block);
        return enterMain(body, "    instanceID = gl_InstanceID;\n");
    }

    private static String fragment(String src, String block, Map<String, Member> members) {
        if (src.contains("gl_FragData") || src.contains("gl_TexCoord") || src.contains("gl_FrontColor")) {
            throw new Unsupported("compatibility built-ins in the fragment shader");
        }
        String head = "flat in int instanceID;\nuniform sampler2DArray InstTexArr;\nuniform vec2 TextureDimensions;\n"
            + "out vec4 pzoFragColour;\n" + block
            + "vec4 pzoInstTex(vec2 uv) {\n    return texture(InstTexArr, vec3(uv * " + INST + ".textureSize / TextureDimensions, float("
            + INST + ".textureIndex)));\n}\n";
        String body = src.replaceAll("\\bvarying\\b", "in");
        body = body.replaceAll("\\btexture2D\\s*\\(\\s*Texture\\s*,", "pzoInstTex(");
        if (Pattern.compile("\\bTexture\\b").matcher(body).find()) throw new Unsupported("the diffuse sampler is used another way");
        body = body.replaceAll("\\btexture2D\\s*\\(", "texture(").replaceAll("\\btexture2DLod\\s*\\(", "textureLod(");
        body = body.replaceAll("\\bgl_FragColor\\b", "pzoFragColour");
        body = references(body, members);
        return header(body, "#version 430 core\n", head);
    }

    // Swaps the #version line and puts the instancing declarations right after it (and any #extension lines)
    private static String header(String src, String version, String declarations) {
        String[] lines = src.split("\n", -1);
        int i = 0;
        while (i < lines.length && lines[i].trim().isEmpty()) i++;
        if (i >= lines.length || !lines[i].trim().startsWith("#version")) throw new Unsupported("no #version line");
        StringBuilder out = new StringBuilder(version);
        int j = i + 1;
        while (j < lines.length && lines[j].trim().startsWith("#extension")) out.append(lines[j++]).append('\n');
        out.append(declarations);
        for (; j < lines.length; j++) {
            out.append(lines[j]);
            if (j < lines.length - 1) out.append('\n');
        }
        return out.toString();
    }

    private static String references(String src, Map<String, Member> members) {
        // A local or parameter named like a member would be rewritten too
        for (String name : members.keySet()) {
            if (Pattern.compile("\\b(?:float|int|bool|vec[234]|ivec[234]|mat[234])\\s+" + name + "\\b").matcher(src).find()) {
                throw new Unsupported(name + " is also declared in code");
            }
        }
        String out = src;
        for (String name : members.keySet()) {
            out = out.replaceAll("(?<![.\\w])" + name + "\\b", Matcher.quoteReplacement(INST + "." + name));
        }
        out = LIGHT.matcher(out).replaceAll(r -> Matcher.quoteReplacement(INST + ".Light" + r.group(2) + "[" + r.group(1) + "]"));
        out = out.replaceAll("(?<![.\\w])ModelViewProjection\\b",
            Matcher.quoteReplacement("(" + INST + ".mvp * " + INST + ".transform)"));
        return out;
    }

    private static String enterMain(String src, String first) {
        Matcher m = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)\\s*\\{").matcher(src);
        if (!m.find()) throw new Unsupported("no main()");
        int at = m.end();
        if (m.find()) throw new Unsupported("two main()");
        return src.substring(0, at) + "\n" + first + src.substring(at);
    }
}
