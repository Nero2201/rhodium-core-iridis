package dev.iridis.shaderpack.pack;

import dev.rhodium.nativebridge.MetalConst;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts OptiFine/Iris comment and {@code const} directives from shader sources
 * ({@code DRAWBUFFERS}, {@code RENDERTARGETS}, buffer formats, clear flags, shadow resolution,
 * sun path rotation, and compute workgroup dimensions).
 */
public final class ShaderDirectives {
    private static final Pattern DRAWBUFFERS =
        Pattern.compile("/\\*\\s*(DRAWBUFFERS|RENDERTARGETS)\\s*:\\s*([0-9,Nn ]+)\\s*\\*/");
    private static final Pattern CONST_INT =
        Pattern.compile("\\bconst\\s+int\\s+(\\w+)\\s*=\\s*([+-]?\\s*[A-Za-z0-9_]+)\\s*;");
    private static final Pattern CONST_FLOAT =
        Pattern.compile("\\bconst\\s+float\\s+(\\w+)\\s*=\\s*([+-]?\\s*[0-9]+(?:\\.[0-9]*)?(?:[eE][+-]?[0-9]+)?)[fF]?\\s*;");
    private static final Pattern CONST_BOOL =
        Pattern.compile("\\bconst\\s+bool\\s+(\\w+)\\s*=\\s*(true|false)\\s*;");
    private static final Pattern CONST_VEC4 =
        Pattern.compile("\\bconst\\s+vec4\\s+(\\w+)\\s*=\\s*vec4\\s*\\(([^)]+)\\)\\s*;");
    private static final Pattern CONST_WORK_GROUPS =
        Pattern.compile("\\bconst\\s+ivec3\\s+workGroups\\s*=\\s*ivec3\\s*\\(([^;]+)\\)\\s*;");
    private static final Pattern CONST_WORK_GROUPS_RENDER =
        Pattern.compile("\\bconst\\s+vec2\\s+workGroupsRender\\s*=\\s*vec2\\s*\\(([^;]+)\\)\\s*;");
    private static final Pattern LOCAL_SIZE =
        Pattern.compile("layout\\s*\\(([^)]*local_size_x[^)]*)\\)\\s*in\\s*;");
    private static final Pattern LOCAL_SIZE_X = Pattern.compile("\\blocal_size_x\\s*=\\s*([^,)]+)");
    private static final Pattern LOCAL_SIZE_Y = Pattern.compile("\\blocal_size_y\\s*=\\s*([^,)]+)");
    private static final Pattern LOCAL_SIZE_Z = Pattern.compile("\\blocal_size_z\\s*=\\s*([^,)]+)");

    public record BufferDirective(
        int index,
        int metalFormat,
        boolean clear,
        float[] clearColor,
        boolean mipmapEnabled
    ) {}

    private int[] drawBuffers = new int[] { 0 };
    private int shadowMapResolution = 1024;
    private float shadowDistance = 128.0F;
    private float shadowDistanceRenderMul = -1.0F;
    private float entityShadowDistanceMul = 1.0F;
    private boolean hasEntityShadowDistanceMul = false;
    private float shadowIntervalSize = 2.0F;
    private boolean hasShadowIntervalSize = false;
    private float sunPathRotation = 0.0F;
    private int noiseTextureResolution = 256;
    private float ambientOcclusionLevel = 1.0F;
    private int localSizeX = 8;
    private int localSizeY = 8;
    private int localSizeZ = 1;
    private int[] workGroups;
    private float[] workGroupsRender;
    private final Map<Integer, Integer> bufferFormats = new LinkedHashMap<>();
    private final Map<Integer, Boolean> bufferClears = new LinkedHashMap<>();
    private final Map<Integer, float[]> bufferClearColors = new LinkedHashMap<>();
    private final Map<Integer, Boolean> bufferMipmaps = new LinkedHashMap<>();

    public static ShaderDirectives parse(String glslSource) {
        ShaderDirectives d = new ShaderDirectives();
        if (glslSource == null || glslSource.isEmpty()) {
            return d;
        }
        d.parseDrawBuffers(glslSource);
        d.parseConsts(glslSource);
        d.parseComputeDirectives(glslSource);
        return d;
    }

    private void parseDrawBuffers(String src) {
        Matcher m = DRAWBUFFERS.matcher(src);
        int[] latest = null;
        while (m.find()) {
            String kind = m.group(1);
            String spec = m.group(2).strip();
            List<Integer> list = new ArrayList<>();
            if ("RENDERTARGETS".equals(kind) || spec.contains(",")) {
                for (String tok : spec.split("[,\\s]+")) {
                    if (tok.isEmpty()) continue;
                    if ("N".equalsIgnoreCase(tok)) list.add(-1);
                    else list.add(Integer.parseInt(tok));
                }
            } else {
                for (int i = 0; i < spec.length(); i++) {
                    char c = spec.charAt(i);
                    if (c >= '0' && c <= '9') list.add(c - '0');
                    else if (c == 'N' || c == 'n') list.add(-1);
                }
            }
            if (!list.isEmpty()) {
                latest = list.stream().mapToInt(Integer::intValue).toArray();
            }
        }
        if (latest != null) {
            this.drawBuffers = latest;
        }
    }

    private void parseConsts(String src) {
        Matcher mi = CONST_INT.matcher(src);
        while (mi.find()) {
            String name = mi.group(1);
            String val = mi.group(2).replaceAll("\\s+", "");
            if (name.equals("shadowMapResolution")) {
                shadowMapResolution = parseIntOrDefault(val, shadowMapResolution);
            } else if (name.equals("noiseTextureResolution")) {
                noiseTextureResolution = parseIntOrDefault(val, noiseTextureResolution);
            } else if (name.endsWith("Format")) {
                int idx = parseColortexIndex(name.substring(0, name.length() - "Format".length()));
                if (idx >= 0) {
                    bufferFormats.put(idx, parseOptiFineFormat(val));
                }
            }
        }

        Matcher mf = CONST_FLOAT.matcher(src);
        while (mf.find()) {
            String name = mf.group(1);
            float val = Float.parseFloat(mf.group(2).replaceAll("\\s+", ""));
            switch (name) {
                case "shadowDistance" -> shadowDistance = val;
                case "shadowDistanceRenderMul" -> shadowDistanceRenderMul = val;
                case "entityShadowDistanceMul" -> {
                    entityShadowDistanceMul = val;
                    hasEntityShadowDistanceMul = true;
                }
                case "shadowIntervalSize" -> {
                    shadowIntervalSize = val;
                    hasShadowIntervalSize = true;
                }
                case "sunPathRotation" -> sunPathRotation = val;
                case "ambientOcclusionLevel" -> ambientOcclusionLevel = val;
                default -> {}
            }
        }

        Matcher mb = CONST_BOOL.matcher(src);
        while (mb.find()) {
            String name = mb.group(1);
            boolean val = Boolean.parseBoolean(mb.group(2));
            if (name.endsWith("Clear")) {
                int idx = parseColortexIndex(name.substring(0, name.length() - "Clear".length()));
                if (idx >= 0) bufferClears.put(idx, val);
            } else if (name.endsWith("MipmapEnabled")) {
                int idx = parseColortexIndex(name.substring(0, name.length() - "MipmapEnabled".length()));
                if (idx >= 0) bufferMipmaps.put(idx, val);
            }
        }

        Matcher mv = CONST_VEC4.matcher(src);
        while (mv.find()) {
            String name = mv.group(1);
            if (name.endsWith("ClearColor")) {
                int idx = parseColortexIndex(name.substring(0, name.length() - "ClearColor".length()));
                if (idx >= 0) {
                    String[] parts = mv.group(2).split(",");
                    float[] rgba = new float[4];
                    if (parts.length == 1) {
                        float v = Float.parseFloat(parts[0].strip().replace("f", ""));
                        rgba[0] = rgba[1] = rgba[2] = rgba[3] = v;
                    } else if (parts.length >= 4) {
                        for (int i = 0; i < 4; i++) {
                            rgba[i] = Float.parseFloat(parts[i].strip().replace("f", ""));
                        }
                    }
                    bufferClearColors.put(idx, rgba);
                }
            }
        }
    }

    private void parseComputeDirectives(String src) {
        Matcher m = LOCAL_SIZE.matcher(src);
        if (m.find()) {
            String args = m.group(1);
            Matcher mx = LOCAL_SIZE_X.matcher(args);
            if (mx.find()) localSizeX = Math.max(1, (int) Math.round(evalConstExpr(mx.group(1), localSizeX)));
            Matcher my = LOCAL_SIZE_Y.matcher(args);
            localSizeY = my.find() ? Math.max(1, (int) Math.round(evalConstExpr(my.group(1), 1))) : 1;
            Matcher mz = LOCAL_SIZE_Z.matcher(args);
            localSizeZ = mz.find() ? Math.max(1, (int) Math.round(evalConstExpr(mz.group(1), 1))) : 1;
        }

        Matcher wg = CONST_WORK_GROUPS.matcher(src);
        while (wg.find()) {
            String[] parts = splitTopLevelArgs(wg.group(1));
            if (parts.length == 1) {
                int v = Math.max(1, (int) Math.round(evalConstExpr(parts[0], 1)));
                workGroups = new int[] { v, v, v };
            } else if (parts.length >= 3) {
                int x = Math.max(1, (int) Math.round(evalConstExpr(parts[0], 1)));
                int y = Math.max(1, (int) Math.round(evalConstExpr(parts[1], 1)));
                int z = Math.max(1, (int) Math.round(evalConstExpr(parts[2], 1)));
                workGroups = new int[] { x, y, z };
            }
        }

        Matcher wgr = CONST_WORK_GROUPS_RENDER.matcher(src);
        while (wgr.find()) {
            String[] parts = splitTopLevelArgs(wgr.group(1));
            if (parts.length == 1) {
                float v = Math.max(0.01f, (float) evalConstExpr(parts[0], 1.0));
                workGroupsRender = new float[] { v, v };
            } else if (parts.length >= 2) {
                float sx = Math.max(0.01f, (float) evalConstExpr(parts[0], 1.0));
                float sy = Math.max(0.01f, (float) evalConstExpr(parts[1], 1.0));
                workGroupsRender = new float[] { sx, sy };
            }
        }
    }

    private static String[] splitTopLevelArgs(String raw) {
        List<String> out = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') depth = Math.max(0, depth - 1);
            else if (c == ',' && depth == 0) {
                out.add(raw.substring(start, i).strip());
                start = i + 1;
            }
        }
        String tail = raw.substring(start).strip();
        if (!tail.isEmpty()) out.add(tail);
        return out.toArray(new String[0]);
    }

    private static double evalConstExpr(String expr, double fallback) {
        if (expr == null || expr.isBlank()) return fallback;
        // Strip outer GLSL casts like int(...) / uint(...) / float(...)
        String cleaned = expr.replaceAll("\\b(?:int|uint|float)\\s*\\(", "(");
        try {
            return new ConstArithParser(cleaned).parseAdd();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static final class ConstArithParser {
        private final String s;
        private int pos;

        ConstArithParser(String s) { this.s = s; }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private boolean match(char ch) {
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ch) {
                pos++;
                return true;
            }
            return false;
        }

        double parseAdd() {
            double v = parseMul();
            while (true) {
                if (match('+')) v += parseMul();
                else if (match('-')) v -= parseMul();
                else break;
            }
            return v;
        }

        private double parseMul() {
            double v = parseUnary();
            while (true) {
                if (match('*')) v *= parseUnary();
                else if (match('/')) {
                    double d = parseUnary();
                    v = Math.abs(d) > 1e-9 ? v / d : 0.0;
                } else break;
            }
            return v;
        }

        private double parseUnary() {
            if (match('-')) return -parseUnary();
            if (match('+')) return parseUnary();
            return parsePrimary();
        }

        private double parsePrimary() {
            skipWs();
            if (match('(')) {
                double v = parseAdd();
                match(')');
                return v;
            }
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (Character.isDigit(c) || c == '.' || c == 'e' || c == 'E' || c == 'f' || c == 'F' || c == 'u' || c == 'U') {
                    pos++;
                } else {
                    break;
                }
            }
            if (pos > start) {
                String tok = s.substring(start, pos).replaceAll("[fFuU]$", "");
                return Double.parseDouble(tok);
            }
            throw new IllegalArgumentException("Unexpected token in const expr: " + s);
        }
    }

    public static int parseColortexIndex(String name) {
        return switch (name) {
            case "gcolor", "colortex0" -> 0;
            case "gdepth", "colortex1" -> 1;
            case "gnormal", "colortex2" -> 2;
            case "composite", "colortex3" -> 3;
            case "gaux1", "colortex4" -> 4;
            case "gaux2", "colortex5" -> 5;
            case "gaux3", "colortex6" -> 6;
            case "gaux4", "colortex7" -> 7;
            default -> {
                if (name.startsWith("colortex")) {
                    try {
                        int n = Integer.parseInt(name.substring("colortex".length()));
                        yield (n >= 0 && n < 16) ? n : -1;
                    } catch (NumberFormatException e) {
                        yield -1;
                    }
                }
                yield -1;
            }
        };
    }

    public static int parseOptiFineFormat(String fmtName) {
        if (fmtName == null) return MetalConst.FMT_RGBA8_UNORM;
        return switch (fmtName.strip().toUpperCase()) {
            case "R8" -> MetalConst.FMT_R8_UNORM;
            case "R8_SNORM" -> MetalConst.FMT_R8_SNORM;
            case "R8UI" -> MetalConst.FMT_R8_UINT;
            case "R8I" -> MetalConst.FMT_R8_SINT;
            case "RG8" -> MetalConst.FMT_RG8_UNORM;
            case "RG8_SNORM" -> MetalConst.FMT_RG8_SNORM;
            case "RG8UI" -> MetalConst.FMT_RG8_UINT;
            case "RG8I" -> MetalConst.FMT_RG8_SINT;
            case "RGB8", "RGBA", "RGBA8" -> MetalConst.FMT_RGBA8_UNORM;
            case "RGBA8_SNORM", "RGB8_SNORM" -> MetalConst.FMT_RGBA8_SNORM;
            case "RGBA8UI", "RGB8UI" -> MetalConst.FMT_RGBA8_UINT;
            case "RGBA8I", "RGB8I" -> MetalConst.FMT_RGBA8_SINT;
            case "R16" -> MetalConst.FMT_R16_UNORM;
            case "R16_SNORM" -> MetalConst.FMT_R16_SNORM;
            case "R16UI" -> MetalConst.FMT_R16_UINT;
            case "R16I" -> MetalConst.FMT_R16_SINT;
            case "RG16" -> MetalConst.FMT_RG16_UNORM;
            case "RG16_SNORM" -> MetalConst.FMT_RG16_SNORM;
            case "RG16UI" -> MetalConst.FMT_RG16_UINT;
            case "RG16I" -> MetalConst.FMT_RG16_SINT;
            case "RGB16", "RGBA16" -> MetalConst.FMT_RGBA16_UNORM;
            case "RGBA16_SNORM", "RGB16_SNORM" -> MetalConst.FMT_RGBA16_SNORM;
            case "RGBA16UI", "RGB16UI" -> MetalConst.FMT_RGBA16_UINT;
            case "RGBA16I", "RGB16I" -> MetalConst.FMT_RGBA16_SINT;
            case "R16F" -> MetalConst.FMT_R16_FLOAT;
            case "RG16F" -> MetalConst.FMT_RG16_FLOAT;
            case "RGB16F", "RGBA16F" -> MetalConst.FMT_RGBA16_FLOAT;
            case "R32F" -> MetalConst.FMT_R32_FLOAT;
            case "RG32F" -> MetalConst.FMT_RG32_FLOAT;
            case "RGB32F", "RGBA32F" -> MetalConst.FMT_RGBA32_FLOAT;
            case "R11F_G11F_B10F" -> MetalConst.FMT_RG11B10_FLOAT;
            case "RGB10_A2" -> MetalConst.FMT_RGB10A2_UNORM;
            case "RGB10_A2UI" -> MetalConst.FMT_RGB10A2_UINT;
            case "RGB9_E5" -> MetalConst.FMT_RGB9E5_FLOAT;
            case "R32UI" -> MetalConst.FMT_R32_UINT;
            case "R32I" -> MetalConst.FMT_R32_SINT;
            case "RG32UI" -> MetalConst.FMT_RG32_UINT;
            case "RG32I" -> MetalConst.FMT_RG32_SINT;
            case "RGBA32UI", "RGB32UI" -> MetalConst.FMT_RGBA32_UINT;
            case "RGBA32I", "RGB32I" -> MetalConst.FMT_RGBA32_SINT;
            default -> MetalConst.FMT_RGBA8_UNORM;
        };
    }

    /** Returns the canonical GLSL 450 {@code layout(<fmt>)} image format qualifier matching an OptiFine/Iris internal format. */
    public static String canonicalGlslImageFormat(String fmtName) {
        if (fmtName == null) return "rgba8";
        return switch (fmtName.strip().toUpperCase()) {
            case "R8" -> "r8";
            case "R8_SNORM" -> "r8_snorm";
            case "R8UI" -> "r8ui";
            case "R8I" -> "r8i";
            case "RG8" -> "rg8";
            case "RG8_SNORM" -> "rg8_snorm";
            case "RG8UI" -> "rg8ui";
            case "RG8I" -> "rg8i";
            case "RGB8", "RGBA", "RGBA8" -> "rgba8";
            case "RGBA8_SNORM", "RGB8_SNORM" -> "rgba8_snorm";
            case "RGBA8UI", "RGB8UI" -> "rgba8ui";
            case "RGBA8I", "RGB8I" -> "rgba8i";
            case "R16" -> "r16";
            case "R16_SNORM" -> "r16_snorm";
            case "R16UI" -> "r16ui";
            case "R16I" -> "r16i";
            case "RG16" -> "rg16";
            case "RG16_SNORM" -> "rg16_snorm";
            case "RG16UI" -> "rg16ui";
            case "RG16I" -> "rg16i";
            case "RGB16", "RGBA16" -> "rgba16";
            case "RGBA16_SNORM", "RGB16_SNORM" -> "rgba16_snorm";
            case "RGBA16UI", "RGB16UI" -> "rgba16ui";
            case "RGBA16I", "RGB16I" -> "rgba16i";
            case "R16F" -> "r16f";
            case "RG16F" -> "rg16f";
            case "RGB16F", "RGBA16F" -> "rgba16f";
            case "R32F" -> "r32f";
            case "RG32F" -> "rg32f";
            case "RGB32F", "RGBA32F" -> "rgba32f";
            case "R11F_G11F_B10F" -> "r11f_g11f_b10f";
            case "RGB10_A2" -> "rgb10_a2";
            case "RGB10_A2UI" -> "rgb10_a2ui";
            case "R32UI" -> "r32ui";
            case "R32I" -> "r32i";
            case "RG32UI" -> "rg32ui";
            case "RG32I" -> "rg32i";
            case "RGBA32UI", "RGB32UI" -> "rgba32ui";
            case "RGBA32I", "RGB32I" -> "rgba32i";
            default -> "rgba8";
        };
    }

    public static boolean isIntegerMetalFormat(int metalFmt) {
        return switch (metalFmt) {
            case MetalConst.FMT_R8_UINT, MetalConst.FMT_R8_SINT,
                 MetalConst.FMT_RG8_UINT, MetalConst.FMT_RG8_SINT,
                 MetalConst.FMT_RGBA8_UINT, MetalConst.FMT_RGBA8_SINT,
                 MetalConst.FMT_R16_UINT, MetalConst.FMT_R16_SINT,
                 MetalConst.FMT_RG16_UINT, MetalConst.FMT_RG16_SINT,
                 MetalConst.FMT_RGBA16_UINT, MetalConst.FMT_RGBA16_SINT,
                 MetalConst.FMT_R32_UINT, MetalConst.FMT_R32_SINT,
                 MetalConst.FMT_RG32_UINT, MetalConst.FMT_RG32_SINT,
                 MetalConst.FMT_RGBA32_UINT, MetalConst.FMT_RGBA32_SINT,
                 MetalConst.FMT_RGB10A2_UINT -> true;
            default -> false;
        };
    }

    private static int parseIntOrDefault(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public int[] drawBuffers() { return drawBuffers.clone(); }
    public int shadowMapResolution() { return shadowMapResolution; }
    public float shadowDistance() { return shadowDistance; }
    public float shadowDistanceRenderMul() { return shadowDistanceRenderMul; }
    public float entityShadowDistanceMul() { return entityShadowDistanceMul; }
    public boolean hasEntityShadowDistanceMul() { return hasEntityShadowDistanceMul; }
    public float shadowIntervalSize() { return shadowIntervalSize; }
    public boolean hasShadowIntervalSize() { return hasShadowIntervalSize; }
    public float sunPathRotation() { return sunPathRotation; }
    public int noiseTextureResolution() { return noiseTextureResolution; }
    public float ambientOcclusionLevel() { return ambientOcclusionLevel; }
    public int localSizeX() { return localSizeX; }
    public int localSizeY() { return localSizeY; }
    public int localSizeZ() { return localSizeZ; }
    public int[] workGroups() { return workGroups != null ? workGroups.clone() : null; }
    public float[] workGroupsRender() { return workGroupsRender != null ? workGroupsRender.clone() : null; }

    public Map<Integer, Integer> bufferFormats() { return Collections.unmodifiableMap(bufferFormats); }
    public Map<Integer, Boolean> bufferClears() { return Collections.unmodifiableMap(bufferClears); }
    public Map<Integer, float[]> bufferClearColors() { return Collections.unmodifiableMap(bufferClearColors); }
    public Map<Integer, Boolean> bufferMipmaps() { return Collections.unmodifiableMap(bufferMipmaps); }
}
