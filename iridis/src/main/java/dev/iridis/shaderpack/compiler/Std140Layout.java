package dev.iridis.shaderpack.compiler;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Computes deterministic GLSL {@code std140} byte offsets and total block size for uniform
 * declarations packed into Iridis's shaderpack uniform buffer.
 */
public final class Std140Layout {
    public record Field(String name, String glslType, int arrayLength, int byteOffset, int byteSize) {
        public boolean isArray() {
            return arrayLength > 0;
        }
    }

    private final Map<String, Field> fields;
    private final int totalBytes;

    private Std140Layout(Map<String, Field> fields, int totalBytes) {
        this.fields = Collections.unmodifiableMap(fields);
        this.totalBytes = totalBytes;
    }

    public static Std140Layout compute(List<UniformDecl> decls) {
        Map<String, Field> map = new LinkedHashMap<>();
        int cursor = 0;
        for (UniformDecl d : decls) {
            if (map.containsKey(d.name())) continue;
            int align = baseAlignment(d.glslType(), d.arrayLength() > 0);
            int size = byteSize(d.glslType(), d.arrayLength());
            cursor = alignUp(cursor, align);
            map.put(d.name(), new Field(d.name(), d.glslType(), d.arrayLength(), cursor, size));
            cursor += size;
        }
        int total = alignUp(Math.max(16, cursor), 16);
        return new Std140Layout(map, total);
    }

    public record UniformDecl(String name, String glslType, int arrayLength) {}

    public Field field(String name) {
        return fields.get(name);
    }

    public Map<String, Field> fields() {
        return fields;
    }

    public int totalBytes() {
        return totalBytes;
    }

    public static int baseAlignment(String glslType, boolean isArray) {
        int a = switch (glslType) {
            case "float", "int", "uint", "bool" -> 4;
            case "vec2", "ivec2", "uvec2", "bvec2" -> 8;
            case "vec3", "ivec3", "uvec3", "bvec3",
                 "vec4", "ivec4", "uvec4", "bvec4",
                 "mat2", "mat3", "mat4" -> 16;
            default -> 16;
        };
        return isArray ? Math.max(16, a) : a;
    }

    public static int byteSize(String glslType, int arrayLength) {
        int elemSize = switch (glslType) {
            case "float", "int", "uint", "bool" -> 4;
            case "vec2", "ivec2", "uvec2", "bvec2" -> 8;
            case "vec3", "ivec3", "uvec3", "bvec3" -> 12;
            case "vec4", "ivec4", "uvec4", "bvec4" -> 16;
            case "mat2" -> 32; // 2 vec4 columns in std140
            case "mat3" -> 48; // 3 vec4 columns in std140
            case "mat4" -> 64; // 4 vec4 columns in std140
            default -> 16;
        };
        if (arrayLength > 0) {
            int stride = alignUp(elemSize, 16);
            return stride * arrayLength;
        }
        return elemSize;
    }

    private static int alignUp(int value, int alignment) {
        int rem = value % alignment;
        return rem == 0 ? value : value + (alignment - rem);
    }
}
