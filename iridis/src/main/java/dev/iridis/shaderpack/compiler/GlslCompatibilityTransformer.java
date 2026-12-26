package dev.iridis.shaderpack.compiler;

import dev.rhodium.nativebridge.MetalConst;
import dev.iridis.shaderpack.pack.ShaderDirectives;
import dev.iridis.shaderpack.pack.ShaderProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Clean-room Apache-2.0 OptiFine/Iris GLSL compatibility transformer (zero AGPL dependencies).
 *
 * <p>Transforms legacy GLSL 120/130/150/330 and Iris core-profile GLSL into strict Vulkan 1.2
 * GLSL 450 ready for {@link ShadercCompiler} → {@code SPIRV-Cross} → Apple Metal 3.1:
 * <ol>
 *   <li>Preserves active {@code DRAWBUFFERS}/{@code RENDERTARGETS} directives via preprocessor
 *       sentinels before running Shaderc's C/GLSL preprocessor with OptiFine/Iris + user macros.</li>
 *   <li>Escapes C++/Metal reserved identifiers (e.g. {@code new}, {@code class}, {@code template},
 *       {@code operator}, {@code bias}) safely.</li>
 *   <li>Lowers {@code attribute}/{@code varying}, legacy {@code gl_Vertex}/{@code gl_MultiTexCoord*}
 *       and Iris core names ({@code vaPosition}, {@code vaUV0}, {@code modelViewMatrix}, ...),
 *       {@code ftransform()}, {@code gl_FragData[n]}/{@code gl_FragColor}, and legacy texture calls
 *       ({@code texture2D}, {@code texture2DLod}, {@code shadow2D}, {@code texelFetch2D}).</li>
 *   <li>Packs all active scalar/vector/matrix uniforms into a single {@code std140} UBO at
 *       {@code binding = 0} with deterministic {@link Std140Layout} byte offsets, and assigns
 *       explicit {@code layout(binding = 1..)} slots to all samplers and images.</li>
 * </ol>
 */
public final class GlslCompatibilityTransformer {
    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^[ \\t]*#version[^\\r\\n]*");
    private static final Pattern EXTENSION_LINE = Pattern.compile("(?m)^[ \\t]*#extension[^\\r\\n]*");
    private static final Pattern LINE_DIRECTIVE = Pattern.compile("(?m)^[ \\t]*#line[^\\r\\n]*");
    private static final Pattern DRAW_COMMENT = Pattern.compile("/\\*\\s*(DRAWBUFFERS|RENDERTARGETS)\\s*:\\s*([0-9,Nn ]+)\\s*\\*/");
    // OptiFine/Iris also reads `const int colortex*Format = ...;` and shadow/clear/mipmap directives inside /* ... */ comments!
    private static final Pattern DIRECTIVE_BLOCK_COMMENT = Pattern.compile(
        "/\\*(?:(?!\\*/)[\\s\\S])*?\\bconst\\s+(?:int|float|bool|vec4)\\s+(?:(?:colortex\\d+|gcolor|gdepth|gnormal|composite|gaux[1-4]|shadowcolor\\d*)(?:Format|Clear|ClearColor|MipmapEnabled)|shadowMapResolution|shadowDistance|shadowIntervalSize|sunPathRotation|noiseTextureResolution|ambientOcclusionLevel)\\b(?:(?!\\*/)[\\s\\S])*?\\*/"
    );
    private static final Pattern DRAW_SENTINEL = Pattern.compile("const\\s+int\\s+iridis_draw_sentinel_(\\d+)\\s*=\\s*0\\s*;");

    private static final Pattern OPTIFINE_FORMAT_DIRECTIVE = Pattern.compile(
        "(?m)^[ \\t]*const\\s+int\\s+(?:colortex\\d+|gcolor|gdepth|gnormal|composite|gaux[1-4]|shadowcolor\\d*)Format\\s*=\\s*[A-Za-z0-9_]+\\s*;"
    );

    private static final Pattern UNIFORM_DECL = Pattern.compile(
        "(?m)^[ \\t]*(?:layout\\s*\\(([^)]*)\\)\\s*)?((?:(?:lowp|mediump|highp|readonly|writeonly|coherent|volatile|restrict)\\s+)*)"
            + "uniform\\s+((?:(?:lowp|mediump|highp|readonly|writeonly|coherent|volatile|restrict)\\s+)*)"
            + "([A-Za-z_][A-Za-z0-9_]*)\\s+([^;{}]+);"
    );
    private static final Pattern SSBO_DECL = Pattern.compile(
        "(?m)^([ \\t]*)((?:(?:readonly|writeonly|coherent|volatile|restrict)\\s+)*)layout\\s*\\(([^)]*)\\)\\s*((?:(?:readonly|writeonly|coherent|volatile|restrict)\\s+)*)buffer\\s+([A-Za-z_][A-Za-z0-9_]*)"
    );
    private static final Pattern LAYOUT_BINDING = Pattern.compile("\\bbinding\\s*=\\s*(\\d+)");
    private static final Pattern VARYING_DECL = Pattern.compile(
        "(?m)^[ \\t]*((?:(?:flat|smooth|noperspective|centroid|sample)\\s+)*)(varying|attribute)\\s+(?:(lowp|mediump|highp)\\s+)?"
            + "([A-Za-z_][A-Za-z0-9_]*)\\s+([^;{}()]+);"
    );
    private static final Pattern MODERN_IO_DECL = Pattern.compile(
        "(?m)^[ \\t]*((?:(?:flat|smooth|noperspective|centroid|sample)\\s+)*)(in|out)\\s+(?:(lowp|mediump|highp)\\s+)?"
            + "([A-Za-z_][A-Za-z0-9_]*)\\s+([^;{}()]+);"
    );
    private static final Pattern NAME_AND_ARRAY = Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[\\s*(\\d+)\\s*])?(?:\\s*=[^,]*)?");
    private static final Pattern OPTION_DEFINE_LINE = Pattern.compile(
        "(?m)^([ \\t]*)(//[ \\t]*)?#define[ \\t]+([A-Za-z_][A-Za-z0-9_]*)([ \\t]+[^/\\r\\n]*)?(.*)$"
    );
    private static final Pattern SHADOWED_GLSL_BUILTIN_FN = Pattern.compile(
        "(?m)^[ \\t]*(?:(?:lowp|mediump|highp)[ \\t]+)?(?:float|vec[234]|int|ivec[234]|uint|uvec[234]|bool|bvec[234]|mat[234](?:x[234])?)[ \\t]+"
            + "(tanh|sinh|cosh|asinh|acosh|atanh|fma|round|roundEven|trunc|isnan|isinf|inverse|transpose|determinant|outerProduct|"
            + "floatBitsToInt|floatBitsToUint|intBitsToFloat|uintBitsToFloat|packUnorm2x16|unpackUnorm2x16|packHalf2x16|unpackHalf2x16)[ \\t]*\\("
    );
    private static final Pattern OPTION_CONST_LINE = Pattern.compile(
        "(?m)^([ \\t]*const\\s+(?:int|float|bool)\\s+)([A-Za-z_][A-Za-z0-9_]*)(\\s*=\\s*)([^;\\r\\n]+)(;[^\\r\\n]*)$"
    );

    private static final Map<String, String> BUILTIN_GL_UNIFORM_RENAMES = Map.of(
        "gl_ModelViewMatrix", "iridis_ModelViewMatrix",
        "gl_ModelViewMatrixInverse", "iridis_ModelViewMatrixInverse",
        "gl_ProjectionMatrix", "iridis_ProjectionMatrix",
        "gl_ProjectionMatrixInverse", "iridis_ProjectionMatrixInverse",
        "gl_ModelViewProjectionMatrix", "iridis_ModelViewProjectionMatrix",
        "gl_NormalMatrix", "iridis_NormalMatrix",
        "gl_TextureMatrix", "iridis_TextureMatrix"
    );

    private static final Set<String> OPAQUE_PREFIXES = Set.of(
        "sampler", "isampler", "usampler", "image", "iimage", "uimage", "atomic_uint"
    );

    // Identifiers valid in GLSL 120..330 that collide with C++/MSL or Vulkan GLSL 450 keywords.
    private static final Set<String> METAL_RESERVED_KEYWORDS = Set.of(
        "new", "delete", "operator", "template", "class", "namespace", "using", "this",
        "alignas", "alignof", "catch", "decltype", "explicit", "friend", "mutable",
        "noexcept", "nullptr", "private", "protected", "public", "reinterpret_cast",
        "static_assert", "thread_local", "throw", "try", "typeid", "typename", "virtual", "wchar_t",
        "sampler"
    );

    /** Dedicated Metal vertex storage buffer slot (device const uint4*) for MC 26.4 indirect terrain vertices. */
    public static final int TERRAIN_VERTEX_BUFFER_BINDING = 15;

    public enum VertexInputMode {
        FULLSCREEN,
        TERRAIN_INDIRECT,
        GENERIC_GEOMETRY
    }

    private static final Pattern MAIN_FUNCTION = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)");

    private static final Set<String> TERRAIN_SYNTHETIC_ATTRS = Set.of(
        "mc_Entity", "mc_midTexCoord", "at_tangent", "at_midBlock"
    );
    // Iris core-profile vertex inputs aliased directly onto iridis_Vertex/Color/TexCoord0/TexCoord1/Normal
    // by rewriteLegacyBuiltins(); skip explicit attribute/in declarations (e.g. Bliss world-1/world1 shadow.vsh).
    private static final Set<String> IRIS_CORE_ALIAS_ATTRS = Set.of(
        "vaPosition", "vaColor", "vaUV0", "vaUV2", "vaNormal"
    );

    public record SamplerBinding(
        String name,
        String glslType,
        int binding,
        int stageMask,
        String imageFormat,
        String memoryQualifiers
    ) {
        public SamplerBinding(String name, String glslType, int binding) {
            this(name, glslType, binding, MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT, null, "");
        }

        public SamplerBinding(String name, String glslType, int binding, int stageMask) {
            this(name, glslType, binding, stageMask, null, "");
        }

        public boolean isImage() {
            return isImageType(glslType);
        }
    }

    public record SsboBinding(int irisIndex, int metalBinding, int stageMask) {}

    public record TransformedProgram(
        String label,
        String vertexGlsl450,
        String fragmentGlsl450,
        String computeGlsl450,
        Std140Layout uniformLayout,
        List<SamplerBinding> samplerBindings,
        List<SsboBinding> ssboBindings,
        int[] drawBuffers,
        ShaderDirectives directives,
        boolean fullscreen,
        VertexInputMode vertexInputMode
    ) {
        public boolean isCompute() {
            return computeGlsl450 != null;
        }
    }

    private GlslCompatibilityTransformer() {}

    public static Map<String, String> defaultEnvironmentMacros() {
        Map<String, String> macros = new LinkedHashMap<>();
        macros.put("MC_VERSION", "260400");
        macros.put("MC_GL_VERSION", "460");
        macros.put("MC_GLSL_VERSION", "460");
        // Omit legacy OpenGL-4.1-only MC_OS_MAC so shaderpacks unlock compute shaders, 3D custom
        // storage images (LPV / Floodfill / ACT), and SSBOs natively on Apple Silicon Metal 3.2.
        macros.put("MC_GL_VENDOR_APPLE", "1");
        macros.put("MC_GL_RENDERER_APPLE", "1");
        macros.put("MC_GL_ARB_compute_shader", "1");
        macros.put("MC_GL_ARB_shader_image_load_store", "1");
        macros.put("MC_GL_EXT_shader_image_load_store", "1");
        macros.put("MC_GL_ARB_shader_storage_buffer_object", "1");
        macros.put("MC_GL_ARB_shading_language_packing", "1");
        macros.put("MC_GL_ARB_gpu_shader5", "1");
        macros.put("MC_RENDER_QUALITY", "1.0");
        macros.put("MC_SHADOW_QUALITY", "1.0");
        macros.put("MC_HAND_DEPTH", "0.125");
        macros.put("MC_NORMAL_MAP", "1");
        macros.put("MC_SPECULAR_MAP", "1");
        macros.put("IS_IRIS", "1");
        macros.put("IRIS_VERSION", "10815");
        macros.put("IRIDIS_METAL", "1");
        // Standard Iris render stage constants (MC_RENDER_STAGE_*)
        macros.put("MC_RENDER_STAGE_NONE", "0");
        macros.put("MC_RENDER_STAGE_SKY", "1");
        macros.put("MC_RENDER_STAGE_SUNSET", "2");
        macros.put("MC_RENDER_STAGE_CUSTOM_SKY", "3");
        macros.put("MC_RENDER_STAGE_SUN", "4");
        macros.put("MC_RENDER_STAGE_MOON", "5");
        macros.put("MC_RENDER_STAGE_STARS", "6");
        macros.put("MC_RENDER_STAGE_VOID", "7");
        macros.put("MC_RENDER_STAGE_TERRAIN_SOLID", "8");
        macros.put("MC_RENDER_STAGE_TERRAIN_CUTOUT_MIPPED", "9");
        macros.put("MC_RENDER_STAGE_TERRAIN_CUTOUT", "10");
        macros.put("MC_RENDER_STAGE_ENTITIES", "11");
        macros.put("MC_RENDER_STAGE_BLOCK_ENTITIES", "12");
        macros.put("MC_RENDER_STAGE_DESTROY", "13");
        macros.put("MC_RENDER_STAGE_OUTLINE", "14");
        macros.put("MC_RENDER_STAGE_DEBUG", "15");
        macros.put("MC_RENDER_STAGE_HAND_SOLID", "16");
        macros.put("MC_RENDER_STAGE_TERRAIN_TRANSLUCENT", "17");
        macros.put("MC_RENDER_STAGE_TRIPWIRE", "18");
        macros.put("MC_RENDER_STAGE_PARTICLES", "19");
        macros.put("MC_RENDER_STAGE_CLOUDS", "20");
        macros.put("MC_RENDER_STAGE_RAIN_SNOW", "21");
        macros.put("MC_RENDER_STAGE_WORLD_BORDER", "22");
        macros.put("MC_RENDER_STAGE_HAND_TRANSLUCENT", "23");
        return macros;
    }

    private static final Pattern FRAG_DATA_USE = Pattern.compile("\\bgl_FragData\\s*\\[\\s*(\\d+)\\s*]");

    private static String applyOptionOverrides(String source, Map<String, String> overrides) {
        if (overrides == null || overrides.isEmpty()) return source;
        Matcher m = OPTION_DEFINE_LINE.matcher(source);
        StringBuilder sb = new StringBuilder(source.length());
        int last = 0;
        while (m.find()) {
            String name = m.group(3);
            if (!overrides.containsKey(name)) {
                sb.append(source, last, m.end());
                last = m.end();
                continue;
            }
            sb.append(source, last, m.start());
            String indent = m.group(1);
            String val = overrides.get(name);
            String trailing = m.group(5) != null ? m.group(5) : "";
            if ("false".equalsIgnoreCase(val) || "0".equals(val) && m.group(4) == null) {
                sb.append(indent).append("//#define ").append(name).append(trailing);
            } else if ("true".equalsIgnoreCase(val) || ("1".equals(val) && m.group(4) == null)) {
                sb.append(indent).append("#define ").append(name).append(trailing);
            } else {
                sb.append(indent).append("#define ").append(name).append(' ').append(val).append(trailing);
            }
            last = m.end();
        }
        sb.append(source, last, source.length());
        String afterDefines = sb.toString();

        // Also apply overrides for `const int/float/bool` options (e.g. shadowDistance, shadowMapResolution).
        Matcher cm = OPTION_CONST_LINE.matcher(afterDefines);
        StringBuilder sb2 = new StringBuilder(afterDefines.length());
        int last2 = 0;
        boolean matchedConst = false;
        while (cm.find()) {
            String name = cm.group(2);
            if (!overrides.containsKey(name)) {
                sb2.append(afterDefines, last2, cm.end());
                last2 = cm.end();
                continue;
            }
            matchedConst = true;
            sb2.append(afterDefines, last2, cm.start());
            sb2.append(cm.group(1)).append(name).append(cm.group(3)).append(overrides.get(name)).append(cm.group(5));
            last2 = cm.end();
        }
        if (!matchedConst) return afterDefines;
        sb2.append(afterDefines, last2, afterDefines.length());
        return sb2.toString();
    }

    public static TransformedProgram transformGraphics(
        ShadercCompiler shaderc,
        String label,
        String rawVertex,
        String rawFragment,
        boolean fullscreen,
        Map<String, String> extraMacros
    ) {
        return transformGraphics(
            shaderc, label, rawVertex, rawFragment,
            fullscreen ? VertexInputMode.FULLSCREEN : VertexInputMode.GENERIC_GEOMETRY,
            extraMacros
        );
    }

    public static TransformedProgram transformGraphics(
        ShadercCompiler shaderc,
        String label,
        String rawVertex,
        String rawFragment,
        VertexInputMode inputMode,
        Map<String, String> extraMacros
    ) {
        return transformGraphics(shaderc, label, rawVertex, rawFragment, inputMode, extraMacros, false, true, false);
    }

    public static TransformedProgram transformGraphics(
        ShadercCompiler shaderc,
        String label,
        String rawVertex,
        String rawFragment,
        VertexInputMode inputMode,
        Map<String, String> extraMacros,
        boolean separateAo,
        boolean oldLighting,
        boolean netherCardinal
    ) {
        return transformGraphics(
            shaderc, label, rawVertex, rawFragment, inputMode, extraMacros,
            separateAo, oldLighting, netherCardinal, Set.of(), Map.of()
        );
    }

    public static TransformedProgram transformGraphics(
        ShadercCompiler shaderc,
        String label,
        String rawVertex,
        String rawFragment,
        VertexInputMode inputMode,
        Map<String, String> extraMacros,
        boolean separateAo,
        boolean oldLighting,
        boolean netherCardinal,
        Set<String> enabledIrisFeatures,
        Map<String, ShaderProperties.CustomImageDecl> customImages
    ) {
        boolean fullscreen = inputMode == VertexInputMode.FULLSCREEN;
        boolean terrainIndirect = inputMode == VertexInputMode.TERRAIN_INDIRECT;
        Map<String, String> macros = buildStageMacros(enabledIrisFeatures);
        Map<String, ShaderProperties.CustomImageDecl> imgMap = customImages != null ? customImages : Map.of();

        // Apply OptiFine/Iris option overrides directly onto source #define lines (avoids macro redefinition errors).
        String vWithOpts = applyOptionOverrides(stripVersionAndExt(rawVertex), extraMacros);
        String fWithOpts = applyOptionOverrides(stripVersionAndExt(rawFragment), extraMacros);

        // Preserve comment directives through preprocessing using sentinel declarations.
        List<String> capturedDirectives = new ArrayList<>();
        String vPrepInput = injectDrawSentinels(vWithOpts, capturedDirectives);
        String fPrepInput = injectDrawSentinels(fWithOpts, capturedDirectives);

        String vPre = shaderc.preprocess("#version 450 core\n" + vPrepInput, ShadercCompiler.Stage.VERTEX, label + ".vsh", macros);
        String fPre = shaderc.preprocess("#version 450 core\n" + fPrepInput, ShadercCompiler.Stage.FRAGMENT, label + ".fsh", macros);

        // Extract directives from surviving sentinels + preprocessed consts.
        StringBuilder directiveText = new StringBuilder();
        vPre = collectSurvivingSentinels(vPre, capturedDirectives, directiveText);
        fPre = collectSurvivingSentinels(fPre, capturedDirectives, directiveText);
        directiveText.append('\n').append(fPre).append('\n').append(vPre);
        ShaderDirectives directives = ShaderDirectives.parse(directiveText.toString());
        int[] drawBuffers = directives.drawBuffers();

        vPre = escapeMetalKeywords(OPTIFINE_FORMAT_DIRECTIVE.matcher(stripVersionAndExt(vPre)).replaceAll(""));
        fPre = escapeMetalKeywords(OPTIFINE_FORMAT_DIRECTIVE.matcher(stripVersionAndExt(fPre)).replaceAll(""));

        // Shared uniform, sampler/image, and SSBO tables across vertex + fragment stages.
        Map<String, Std140Layout.UniformDecl> uniformMap = new LinkedHashMap<>();
        Set<String> vStageUniforms = new LinkedHashSet<>();
        Set<String> fStageUniforms = new LinkedHashSet<>();
        Map<String, SamplerBinding> samplerMap = new LinkedHashMap<>();
        Map<Integer, SsboBinding> ssboMap = new LinkedHashMap<>();
        int[] nextBinding = new int[] { 1 }; // binding 0 is reserved for the shared UBO

        // Extract uniforms from both stages first, recording per-stage declarations to avoid
        // cross-stage global variable collisions (e.g. Bliss deferred.vsh `vec3 sunVec = ...`
        // while deferred.fsh declares `uniform vec3 sunVec;`).
        String vNoUniforms = extractUniforms(vPre, uniformMap, vStageUniforms, samplerMap, nextBinding, imgMap);
        String fNoUniforms = extractUniforms(fPre, uniformMap, fStageUniforms, samplerMap, nextBinding, imgMap);

        // Remap user SSBOs (`layout(std430, binding = N) buffer ...`) into dedicated Metal buffer slots 1..14 / 16..19.
        vNoUniforms = rewriteUserSsbos(vNoUniforms, ssboMap, MetalConst.STAGE_VERTEX);
        fNoUniforms = rewriteUserSsbos(fNoUniforms, ssboMap, MetalConst.STAGE_FRAGMENT);

        // In GLSL 450, a sampler uniform named `texture` shadows the built-in `texture(...)` function
        // (common in GLSL 120/Chocapic13/Bliss packs). Rename the GLSL identifier to `iridis_smp_texture`
        // while keeping SamplerBinding.name() == "texture" for runtime atlas binding!
        if (samplerMap.containsKey("texture")) {
            vNoUniforms = vNoUniforms.replaceAll("\\btexture\\b(?!\\s*\\()", "iridis_smp_texture");
            fNoUniforms = fNoUniforms.replaceAll("\\btexture\\b(?!\\s*\\()", "iridis_smp_texture");
        }

        prioritizeSamplerBindings(samplerMap, imgMap);

        // Detect legacy built-in matrix references and register safe non-gl_* UBO names (GLSL 450 reserves gl_*).
        registerBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "gl_ModelViewMatrix", "iridis_ModelViewMatrix", "mat4", 0);
        registerBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "gl_ProjectionMatrix", "iridis_ProjectionMatrix", "mat4", 0);
        registerBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "gl_ModelViewProjectionMatrix", "iridis_ModelViewProjectionMatrix", "mat4", 0);
        registerBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "gl_NormalMatrix", "iridis_NormalMatrix", "mat3", 0);
        registerBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "gl_TextureMatrix", "iridis_TextureMatrix", "mat4", 4);
        registerBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "gl_ModelViewMatrixInverse", "iridis_ModelViewMatrixInverse", "mat4", 0);
        registerBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "gl_ProjectionMatrixInverse", "iridis_ProjectionMatrixInverse", "mat4", 0);
        // Iris core-profile implicit matrix & entity uniforms (may be referenced without explicit uniform decl)
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "modelViewMatrix", "mat4");
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "modelViewMatrixInverse", "mat4");
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "projectionMatrix", "mat4");
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "projectionMatrixInverse", "mat4");
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "normalMatrix", "mat3");
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "entityId", "int");
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "blockEntityId", "int");
        registerCoreBuiltinUniformIfUsed(vNoUniforms, fNoUniforms, uniformMap, vStageUniforms, fStageUniforms, "currentRenderedItemId", "int");
        if (!fullscreen && (vNoUniforms.contains("ftransform") || fNoUniforms.contains("ftransform"))) {
            uniformMap.putIfAbsent("iridis_ModelViewMatrix", new Std140Layout.UniformDecl("iridis_ModelViewMatrix", "mat4", 0));
            uniformMap.putIfAbsent("iridis_ProjectionMatrix", new Std140Layout.UniformDecl("iridis_ProjectionMatrix", "mat4", 0));
            vStageUniforms.add("iridis_ModelViewMatrix");
            vStageUniforms.add("iridis_ProjectionMatrix");
        }
        if (vNoUniforms.contains("gl_Fog") || fNoUniforms.contains("gl_Fog")) {
            uniformMap.putIfAbsent("iridis_FogColor", new Std140Layout.UniformDecl("iridis_FogColor", "vec4", 0));
            uniformMap.putIfAbsent("iridis_FogParams", new Std140Layout.UniformDecl("iridis_FogParams", "vec4", 0));
            vStageUniforms.add("iridis_FogColor");
            vStageUniforms.add("iridis_FogParams");
            fStageUniforms.add("iridis_FogColor");
            fStageUniforms.add("iridis_FogParams");
        }

        if (terrainIndirect) {
            uniformMap.putIfAbsent("iridis_CameraBlockPos", new Std140Layout.UniformDecl("iridis_CameraBlockPos", "ivec3", 0));
            uniformMap.putIfAbsent("iridis_CameraOffset", new Std140Layout.UniformDecl("iridis_CameraOffset", "vec3", 0));
            vStageUniforms.add("iridis_CameraBlockPos");
            vStageUniforms.add("iridis_CameraOffset");
        }

        Std140Layout uboLayout = Std140Layout.compute(new ArrayList<>(uniformMap.values()));

        // Shared varying locations assigned identically in vertex (out) and fragment (in).
        Map<String, Integer> varyingLocations = new LinkedHashMap<>();
        int[] nextVaryingLoc = new int[] { 0 };
        Map<String, Integer> attributeLocations = new LinkedHashMap<>();
        attributeLocations.put("iridis_Vertex", 0);
        attributeLocations.put("iridis_Color", 1);
        attributeLocations.put("iridis_TexCoord0", 2);
        attributeLocations.put("iridis_TexCoord1", 3);
        attributeLocations.put("iridis_Normal", 4);
        attributeLocations.put("mc_Entity", 5);
        attributeLocations.put("mc_midTexCoord", 6);
        attributeLocations.put("at_tangent", 7);
        int[] nextAttrLoc = new int[] { 8 };
        Map<String, String> syntheticAttrTypes = new LinkedHashMap<>();

        String vBody = rewriteStageVaryingsAndAttrs(
            vNoUniforms, true, terrainIndirect, attributeLocations, nextAttrLoc, varyingLocations, nextVaryingLoc, syntheticAttrTypes
        );
        String fBody = rewriteStageVaryingsAndAttrs(
            fNoUniforms, false, false, attributeLocations, nextAttrLoc, varyingLocations, nextVaryingLoc, null
        );

        vBody = renameShadowedGlslBuiltins(rewriteLegacyBuiltins(vBody, true, fullscreen));
        fBody = renameShadowedGlslBuiltins(rewriteLegacyBuiltins(fBody, false, fullscreen));

        // Rewrite fragment outputs according to DRAWBUFFERS / RENDERTARGETS.
        Set<Integer> usedOutputs = new LinkedHashSet<>();
        fBody = rewriteFragmentOutputs(fBody, drawBuffers, usedOutputs);

        String vertexHeader = buildSharedHeader(uboLayout, samplerMap, vStageUniforms);
        String fragmentHeader = buildSharedHeader(uboLayout, samplerMap, fStageUniforms);
        String vertexGlsl = buildVertexShader(vertexHeader, vBody, inputMode, separateAo, oldLighting, netherCardinal, syntheticAttrTypes);
        // Iris/OptiFine enforces fixed-function alpha test on terrain cutout (> 0.1) and entity/hand/particle
        // stages (> 0.004) so transparent sprite borders (torches, swords, mobs, particles) never write depth.
        float alphaTestRef = -1.0f;
        if (inputMode == VertexInputMode.TERRAIN_INDIRECT && label != null
            && (label.startsWith("gbuffers_terrain") || label.equals("shadow"))) {
            alphaTestRef = 0.1f;
        } else if (inputMode == VertexInputMode.GENERIC_GEOMETRY && label != null
            && (label.startsWith("gbuffers_hand") || label.startsWith("gbuffers_entities")
                || label.startsWith("gbuffers_block") || label.startsWith("gbuffers_textured")
                || label.equals("gbuffers_damagedblock") || label.equals("gbuffers_spidereyes")
                || label.startsWith("shadow"))) {
            alphaTestRef = 0.004f;
        }
        String fragmentGlsl = buildFragmentShader(fragmentHeader, fBody, usedOutputs, alphaTestRef);

        return new TransformedProgram(
            label,
            vertexGlsl,
            fragmentGlsl,
            null,
            uboLayout,
            List.copyOf(samplerMap.values()),
            List.copyOf(ssboMap.values()),
            drawBuffers,
            directives,
            fullscreen,
            inputMode
        );
    }

    public static TransformedProgram transformCompute(
        ShadercCompiler shaderc,
        String label,
        String rawCompute,
        Map<String, String> extraMacros
    ) {
        return transformCompute(shaderc, label, rawCompute, extraMacros, Set.of(), Map.of());
    }

    public static TransformedProgram transformCompute(
        ShadercCompiler shaderc,
        String label,
        String rawCompute,
        Map<String, String> extraMacros,
        Set<String> enabledIrisFeatures,
        Map<String, ShaderProperties.CustomImageDecl> customImages
    ) {
        Map<String, String> macros = buildStageMacros(enabledIrisFeatures);
        Map<String, ShaderProperties.CustomImageDecl> imgMap = customImages != null ? customImages : Map.of();
        String cWithOpts = applyOptionOverrides(stripVersionAndExt(rawCompute), extraMacros);
        String pre = shaderc.preprocess("#version 450 core\n" + cWithOpts, ShadercCompiler.Stage.COMPUTE, label + ".csh", macros);
        ShaderDirectives directives = ShaderDirectives.parse(pre);
        pre = escapeMetalKeywords(OPTIFINE_FORMAT_DIRECTIVE.matcher(stripVersionAndExt(pre)).replaceAll(""));

        Map<String, Std140Layout.UniformDecl> uniformMap = new LinkedHashMap<>();
        Set<String> computeUniforms = new LinkedHashSet<>();
        Map<String, SamplerBinding> samplerMap = new LinkedHashMap<>();
        Map<Integer, SsboBinding> ssboMap = new LinkedHashMap<>();
        int[] nextBinding = new int[] { 1 };
        String body = extractUniforms(pre, uniformMap, computeUniforms, samplerMap, nextBinding, imgMap);
        body = rewriteUserSsbos(body, ssboMap, MetalConst.STAGE_COMPUTE);
        if (samplerMap.containsKey("texture")) {
            body = body.replaceAll("\\btexture\\b(?!\\s*\\()", "iridis_smp_texture");
        }
        prioritizeSamplerBindings(samplerMap, imgMap);
        body = renameShadowedGlslBuiltins(rewriteLegacyTextureFunctions(body));

        Std140Layout uboLayout = Std140Layout.compute(new ArrayList<>(uniformMap.values()));
        StringBuilder sb = new StringBuilder();
        sb.append("#version 450 core\n");
        sb.append(buildSharedHeader(uboLayout, samplerMap, computeUniforms));
        sb.append(body).append('\n');

        return new TransformedProgram(
            label, null, null, sb.toString(), uboLayout,
            List.copyOf(samplerMap.values()), List.copyOf(ssboMap.values()),
            new int[0], directives, false, VertexInputMode.GENERIC_GEOMETRY
        );
    }

    /**
     * Preprocesses a fragment shader (e.g. a conditionally disabled pass like Bliss {@code composite5.fsh})
     * strictly to extract surviving global {@link ShaderDirectives} ({@code colortex*Format},
     * {@code colortex*Clear}, {@code shadowMapResolution}, etc.).
     */
    public static ShaderDirectives extractDirectivesOnly(
        ShadercCompiler shaderc,
        String label,
        String rawFragment,
        Map<String, String> extraMacros
    ) {
        return extractDirectivesOnly(shaderc, label, rawFragment, extraMacros, Set.of());
    }

    public static ShaderDirectives extractDirectivesOnly(
        ShadercCompiler shaderc,
        String label,
        String rawFragment,
        Map<String, String> extraMacros,
        Set<String> enabledIrisFeatures
    ) {
        Map<String, String> macros = buildStageMacros(enabledIrisFeatures);
        String fWithOpts = applyOptionOverrides(stripVersionAndExt(rawFragment), extraMacros);
        List<String> captured = new ArrayList<>();
        String fPrepInput = injectDrawSentinels(fWithOpts, captured);
        String fPre = shaderc.preprocess("#version 450 core\n" + fPrepInput, ShadercCompiler.Stage.FRAGMENT, label + ".fsh", macros);
        StringBuilder directiveText = new StringBuilder();
        fPre = collectSurvivingSentinels(fPre, captured, directiveText);
        directiveText.append('\n').append(fPre);
        return ShaderDirectives.parse(directiveText.toString());
    }

    private static Map<String, String> buildStageMacros(Set<String> enabledIrisFeatures) {
        Map<String, String> macros = defaultEnvironmentMacros();
        if (enabledIrisFeatures != null) {
            for (String feat : enabledIrisFeatures) {
                if (feat != null && !feat.isEmpty()) {
                    macros.put("IRIS_FEATURE_" + feat, "1");
                }
            }
        }
        return macros;
    }

    private static String stripVersionAndExt(String src) {
        String s = VERSION_LINE.matcher(src).replaceAll("");
        s = EXTENSION_LINE.matcher(s).replaceAll("");
        s = LINE_DIRECTIVE.matcher(s).replaceAll("");
        return s;
    }

    private static String injectDrawSentinels(String src, List<String> captured) {
        String s = replaceCommentWithSentinel(src, DRAW_COMMENT, captured);
        return replaceCommentWithSentinel(s, DIRECTIVE_BLOCK_COMMENT, captured);
    }

    private static String replaceCommentWithSentinel(String src, Pattern pat, List<String> captured) {
        Matcher m = pat.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        int last = 0;
        while (m.find()) {
            sb.append(src, last, m.start());
            int id = captured.size();
            captured.add(m.group(0));
            sb.append("\nconst int iridis_draw_sentinel_").append(id).append(" = 0;\n");
            last = m.end();
        }
        sb.append(src, last, src.length());
        return sb.toString();
    }

    private static boolean isImageType(String glslType) {
        return glslType != null
            && (glslType.startsWith("image") || glslType.startsWith("iimage") || glslType.startsWith("uimage"));
    }

    private static void prioritizeSamplerBindings(
        Map<String, SamplerBinding> samplerMap,
        Map<String, ShaderProperties.CustomImageDecl> customImages
    ) {
        if (samplerMap.size() <= 1) return;
        // Tier 0 (slots 1..): comparison (Shadow), integer (usampler/isampler), and 1D/3D samplers.
        // These MUST stay strictly < 16 so integer/comparison formats never fold into linear constexpr samplers!
        List<SamplerBinding> strictPriority = new ArrayList<>();
        // Tier 1: special 2D samplers (nearest depth/shadow, repeat noise/custom PNG, atlas mip).
        List<SamplerBinding> priority2d = new ArrayList<>();
        // Tier 2: regular linear+clamp 2D samplers (safe to fold into constexpr sampler past slot 15).
        List<SamplerBinding> others = new ArrayList<>();
        // Tier 3 (last): storage images (image*/uimage*/iimage*) which do not consume any hardware sampler slot.
        List<SamplerBinding> images = new ArrayList<>();
        for (SamplerBinding sb : samplerMap.values()) {
            if (sb.isImage()) {
                images.add(sb);
            } else if (isStrictPrioritySampler(sb)) {
                strictPriority.add(sb);
            } else if (isPrioritySampler(sb, customImages)) {
                priority2d.add(sb);
            } else {
                others.add(sb);
            }
        }
        samplerMap.clear();
        int slot = 1;
        for (SamplerBinding sb : strictPriority) {
            samplerMap.put(sb.name(), new SamplerBinding(sb.name(), sb.glslType(), slot++, sb.stageMask(), sb.imageFormat(), sb.memoryQualifiers()));
        }
        for (SamplerBinding sb : priority2d) {
            samplerMap.put(sb.name(), new SamplerBinding(sb.name(), sb.glslType(), slot++, sb.stageMask(), sb.imageFormat(), sb.memoryQualifiers()));
        }
        for (SamplerBinding sb : others) {
            samplerMap.put(sb.name(), new SamplerBinding(sb.name(), sb.glslType(), slot++, sb.stageMask(), sb.imageFormat(), sb.memoryQualifiers()));
        }
        for (SamplerBinding sb : images) {
            samplerMap.put(sb.name(), new SamplerBinding(sb.name(), sb.glslType(), slot++, sb.stageMask(), sb.imageFormat(), sb.memoryQualifiers()));
        }
    }

    private static boolean isStrictPrioritySampler(SamplerBinding sb) {
        String t = sb.glslType();
        return t.contains("Shadow") || t.startsWith("usampler") || t.startsWith("isampler")
            || t.endsWith("1D") || t.endsWith("3D");
    }

    private static boolean isPrioritySampler(
        SamplerBinding sb,
        Map<String, ShaderProperties.CustomImageDecl> customImages
    ) {
        if (customImages != null) {
            for (var decl : customImages.values()) {
                if (decl.hasSampler() && decl.samplerName().equals(sb.name())) {
                    return true;
                }
            }
        }
        return switch (sb.name()) {
            case "tex", "gtexture", "texture", "textureAtlas", "normals", "specular",
                 "depthtex0", "depthtex1", "depthtex2",
                 "shadow", "shadowtex0", "shadowtex1", "watershadow",
                 "noisetex", "colortex3", "gaux4", "cloudWaterTex", "lightmap" -> true;
            default -> false;
        };
    }

    private static String collectSurvivingSentinels(String pre, List<String> captured, StringBuilder directiveText) {
        Matcher m = DRAW_SENTINEL.matcher(pre);
        StringBuilder sb = new StringBuilder(pre.length());
        int last = 0;
        while (m.find()) {
            sb.append(pre, last, m.start());
            int id = Integer.parseInt(m.group(1));
            if (id >= 0 && id < captured.size()) {
                directiveText.append(captured.get(id)).append('\n');
            }
            last = m.end();
        }
        sb.append(pre, last, pre.length());
        return sb.toString();
    }

    private static String escapeMetalKeywords(String src) {
        String out = src;
        for (String kw : METAL_RESERVED_KEYWORDS) {
            if (out.contains(kw)) {
                out = out.replaceAll("\\b" + kw + "\\b", "iridis_kw_" + kw);
            }
        }
        return out;
    }

    /**
     * Renames GLSL >= 1.30 built-in math functions (e.g. {@code tanh}, {@code fma}) that GLSL 120
     * shaderpacks (like Chocapic13/Bliss) define manually as user functions, avoiding Vulkan GLSL
     * 450 overload precision errors against built-in prototypes.
     */
    private static String renameShadowedGlslBuiltins(String src) {
        Matcher m = SHADOWED_GLSL_BUILTIN_FN.matcher(src);
        Set<String> shadowed = null;
        while (m.find()) {
            if (shadowed == null) shadowed = new LinkedHashSet<>();
            shadowed.add(m.group(1));
        }
        if (shadowed == null) return src;
        String out = src;
        for (String fn : shadowed) {
            out = out.replaceAll("\\b" + fn + "\\b", "iridis_user_" + fn);
        }
        return out;
    }

    private static String extractUniforms(
        String src,
        Map<String, Std140Layout.UniformDecl> uniformMap,
        Set<String> stageUniforms,
        Map<String, SamplerBinding> samplerMap,
        int[] nextBinding,
        Map<String, ShaderProperties.CustomImageDecl> customImages
    ) {
        Matcher m = UNIFORM_DECL.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        int last = 0;
        while (m.find()) {
            String fullLine = m.group(0);
            // Leave explicit uniform blocks (`uniform BlockName { ... }`) untouched.
            if (fullLine.contains("{")) {
                sb.append(src, last, m.end());
                last = m.end();
                continue;
            }
            sb.append(src, last, m.start());
            String layoutArgs = m.group(1);
            String preQual = m.group(2);
            String postQual = m.group(3);
            String type = m.group(4);
            String declList = m.group(5);
            boolean opaque = isOpaqueType(type);
            boolean isImg = isImageType(type);
            String explicitImgFmt = isImg ? extractLayoutImageFormat(layoutArgs) : null;
            String memQual = isImg ? extractMemoryQualifiers(preQual, postQual) : "";

            for (String item : declList.split(",")) {
                Matcher nm = NAME_AND_ARRAY.matcher(item.strip());
                if (!nm.find()) continue;
                String name = nm.group(1);
                int arrLen = nm.group(2) != null ? Integer.parseInt(nm.group(2)) : 0;
                if (opaque) {
                    String resolvedFmt = explicitImgFmt;
                    if (isImg && resolvedFmt == null && customImages != null) {
                        var decl = customImages.get(name);
                        if (decl != null) resolvedFmt = decl.glslFormat();
                    }
                    SamplerBinding existing = samplerMap.get(name);
                    if (existing == null) {
                        samplerMap.put(name, new SamplerBinding(
                            name, type, nextBinding[0]++,
                            MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT,
                            resolvedFmt, memQual
                        ));
                    } else if (isImg) {
                        String mergedFmt = existing.imageFormat() != null ? existing.imageFormat() : resolvedFmt;
                        String mergedQual = mergeMemoryQualifiers(existing.memoryQualifiers(), memQual);
                        samplerMap.put(name, new SamplerBinding(
                            existing.name(), existing.glslType(), existing.binding(), existing.stageMask(),
                            mergedFmt, mergedQual
                        ));
                    }
                } else {
                    uniformMap.putIfAbsent(name, new Std140Layout.UniformDecl(name, type, arrLen));
                    if (stageUniforms != null) stageUniforms.add(name);
                }
            }
            last = m.end();
        }
        sb.append(src, last, src.length());
        return sb.toString();
    }

    private static String extractLayoutImageFormat(String layoutArgs) {
        if (layoutArgs == null || layoutArgs.isBlank()) return null;
        for (String tok : layoutArgs.split(",")) {
            String t = tok.strip();
            if (t.isEmpty() || t.contains("=") || t.equalsIgnoreCase("std140") || t.equalsIgnoreCase("std430")) {
                continue;
            }
            return t.toLowerCase();
        }
        return null;
    }

    private static String extractMemoryQualifiers(String pre, String post) {
        Set<String> quals = new LinkedHashSet<>();
        for (String part : new String[] { pre, post }) {
            if (part == null || part.isBlank()) continue;
            for (String tok : part.strip().split("\\s+")) {
                switch (tok) {
                    case "readonly", "writeonly", "coherent", "volatile", "restrict" -> quals.add(tok);
                    default -> {}
                }
            }
        }
        return String.join(" ", quals);
    }

    private static String mergeMemoryQualifiers(String a, String b) {
        if (a == null || a.isEmpty()) return b != null ? b : "";
        if (b == null || b.isEmpty() || a.equals(b)) return a;
        // If one stage declares writeonly and the other readonly (or read-write), drop conflicting
        // access qualifiers so the shared GLSL 450 header compiles cleanly in both stages.
        boolean aRead = a.contains("readonly");
        boolean aWrite = a.contains("writeonly");
        boolean bRead = b.contains("readonly");
        boolean bWrite = b.contains("writeonly");
        Set<String> merged = new LinkedHashSet<>();
        for (String q : (a + " " + b).split("\\s+")) {
            if (q.isEmpty()) continue;
            if ((q.equals("readonly") || q.equals("writeonly")) && (aRead != bRead || aWrite != bWrite)) {
                continue;
            }
            merged.add(q);
        }
        return String.join(" ", merged);
    }

    private static String rewriteUserSsbos(String src, Map<Integer, SsboBinding> ssboMap, int stageFlag) {
        if (!src.contains("buffer")) return src;
        Matcher m = SSBO_DECL.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        int last = 0;
        boolean matched = false;
        while (m.find()) {
            String layoutArgs = m.group(3);
            Matcher bm = LAYOUT_BINDING.matcher(layoutArgs);
            if (!bm.find()) {
                continue;
            }
            matched = true;
            int irisIdx = Integer.parseInt(bm.group(1));
            int metalBinding = (irisIdx < TERRAIN_VERTEX_BUFFER_BINDING - 1) ? (1 + irisIdx) : (2 + irisIdx);
            SsboBinding prev = ssboMap.get(irisIdx);
            int mask = prev != null ? (prev.stageMask() | stageFlag) : stageFlag;
            ssboMap.put(irisIdx, new SsboBinding(irisIdx, metalBinding, mask));

            String rewrittenArgs = LAYOUT_BINDING.matcher(layoutArgs).replaceFirst("binding = " + metalBinding);
            if (!rewrittenArgs.contains("std430") && !rewrittenArgs.contains("std140")) {
                rewrittenArgs = "std430, " + rewrittenArgs;
            }
            sb.append(src, last, m.start());
            sb.append(m.group(1));
            if (m.group(2) != null && !m.group(2).isEmpty()) sb.append(m.group(2));
            sb.append("layout(").append(rewrittenArgs).append(") ");
            if (m.group(4) != null && !m.group(4).isEmpty()) sb.append(m.group(4));
            sb.append("buffer ").append(m.group(5));
            last = m.end();
        }
        if (!matched) return src;
        sb.append(src, last, src.length());
        return sb.toString();
    }

    private static boolean isOpaqueType(String glslType) {
        for (String p : OPAQUE_PREFIXES) {
            if (glslType.startsWith(p)) return true;
        }
        return false;
    }

    private static void registerBuiltinUniformIfUsed(
        String vSrc, String fSrc,
        Map<String, Std140Layout.UniformDecl> map,
        Set<String> vStageUniforms, Set<String> fStageUniforms,
        String legacyName, String uboName, String type, int arrLen
    ) {
        boolean inV = vSrc.contains(legacyName);
        boolean inF = fSrc.contains(legacyName);
        if (inV || inF) {
            map.putIfAbsent(uboName, new Std140Layout.UniformDecl(uboName, type, arrLen));
            if (inV) vStageUniforms.add(uboName);
            if (inF) fStageUniforms.add(uboName);
        }
    }

    private static void registerCoreBuiltinUniformIfUsed(
        String vSrc, String fSrc,
        Map<String, Std140Layout.UniformDecl> map,
        Set<String> vStageUniforms, Set<String> fStageUniforms,
        String name, String type
    ) {
        Pattern declPat = Pattern.compile("\\b(?:mat[234]|vec[234]|float|int|uint|bool)\\s+" + name + "\\b");
        Pattern usePat = Pattern.compile("\\b" + name + "\\b");
        boolean inV = !vStageUniforms.contains(name) && vSrc.contains(name)
            && !declPat.matcher(vSrc).find() && usePat.matcher(vSrc).find();
        boolean inF = !fStageUniforms.contains(name) && fSrc.contains(name)
            && !declPat.matcher(fSrc).find() && usePat.matcher(fSrc).find();
        if (inV || inF) {
            map.putIfAbsent(name, new Std140Layout.UniformDecl(name, type, 0));
            if (inV) vStageUniforms.add(name);
            if (inF) fStageUniforms.add(name);
        }
    }

    private static int locationSlotSpan(String glslType, int arrayLen) {
        int base = switch (glslType) {
            case "mat2", "dmat2" -> 2;
            case "mat3", "dmat3" -> 3;
            case "mat4", "dmat4", "mat2x4", "mat4x2", "mat3x4", "mat4x3" -> 4;
            default -> 1;
        };
        return base * Math.max(1, arrayLen);
    }

    private static String rewriteStageVaryingsAndAttrs(
        String src,
        boolean isVertex,
        boolean terrainIndirect,
        Map<String, Integer> attrLocs,
        int[] nextAttrLoc,
        Map<String, Integer> varyingLocs,
        int[] nextVaryingLoc,
        Map<String, String> syntheticAttrTypes
    ) {
        // 1. Legacy attribute / varying declarations
        Matcher m = VARYING_DECL.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        int last = 0;
        while (m.find()) {
            sb.append(src, last, m.start());
            String interp = m.group(1) != null ? m.group(1).strip() : "";
            String storage = m.group(2);
            String type = m.group(4);
            String names = m.group(5);
            String interpPrefix = interp.isEmpty() ? "" : interp + " ";

            for (String item : names.split(",")) {
                Matcher nm = NAME_AND_ARRAY.matcher(item.strip());
                if (!nm.find()) continue;
                String name = nm.group(1);
                int arrLen = nm.group(2) != null ? Integer.parseInt(nm.group(2)) : 0;
                String arrSuffix = arrLen > 0 ? "[" + arrLen + "]" : "";
                int span = locationSlotSpan(type, arrLen);
                if ("attribute".equals(storage)) {
                    if (IRIS_CORE_ALIAS_ATTRS.contains(name)) {
                        continue;
                    }
                    if (terrainIndirect && TERRAIN_SYNTHETIC_ATTRS.contains(name)) {
                        // Provided as globals by iridis_decodeTerrainVertex() matching exact declared type!
                        if (syntheticAttrTypes != null) syntheticAttrTypes.put(name, type);
                        continue;
                    }
                    Integer knownLoc = attrLocs.get(name);
                    if (!terrainIndirect && knownLoc == null) {
                        // Non-standard terrain-only attributes (e.g. at_midBlock in shadow_entities)
                        // are not present in GENERIC_VAS (locations 0..7); zero-init as a stage global.
                        sb.append(zeroInitGlobalDecl(type, name, arrLen));
                        continue;
                    }
                    int loc = knownLoc != null ? knownLoc : attrLocs.computeIfAbsent(name, k -> {
                        int assigned = nextAttrLoc[0];
                        nextAttrLoc[0] += span;
                        return assigned;
                    });
                    sb.append("layout(location = ").append(loc).append(") in ").append(type).append(' ').append(name).append(arrSuffix).append(";\n");
                } else {
                    int loc = varyingLocs.computeIfAbsent(name, k -> {
                        int assigned = nextVaryingLoc[0];
                        nextVaryingLoc[0] += span;
                        return assigned;
                    });
                    String dir = isVertex ? "out" : "in";
                    sb.append("layout(location = ").append(loc).append(") ").append(interpPrefix).append(dir).append(' ')
                        .append(type).append(' ').append(name).append(arrSuffix).append(";\n");
                }
            }
            last = m.end();
        }
        sb.append(src, last, src.length());

        // 2. Modern `in` / `out` declarations missing `layout(location = ...)` (including multi-var lists)
        String intermediate = sb.toString();
        Matcher m2 = MODERN_IO_DECL.matcher(intermediate);
        StringBuilder sb2 = new StringBuilder(intermediate.length());
        last = 0;
        int nextFragOutLoc = 0;
        while (m2.find()) {
            // Skip lines that already have `layout(...)` immediately preceding or compute `layout(...) in;`
            int lineStart = m2.start() > 0 ? intermediate.lastIndexOf('\n', m2.start() - 1) + 1 : 0;
            String prefixOnLine = intermediate.substring(lineStart, m2.start());
            if (prefixOnLine.contains("layout")) {
                sb2.append(intermediate, last, m2.end());
                last = m2.end();
                continue;
            }
            String interp = m2.group(1) != null ? m2.group(1).strip() : "";
            String dir = m2.group(2);
            String type = m2.group(4);
            String declList = m2.group(5).strip();
            String interpPrefix = interp.isEmpty() ? "" : interp + " ";

            sb2.append(intermediate, last, m2.start());
            for (String item : declList.split(",")) {
                Matcher nm = NAME_AND_ARRAY.matcher(item.strip());
                if (!nm.find()) continue;
                String baseName = nm.group(1);
                int arrLen = nm.group(2) != null ? Integer.parseInt(nm.group(2)) : 0;
                String nameWithArr = arrLen > 0 ? baseName + "[" + arrLen + "]" : baseName;
                int span = locationSlotSpan(type, arrLen);
                if (isVertex && "in".equals(dir)) {
                    if (IRIS_CORE_ALIAS_ATTRS.contains(baseName)) {
                        continue;
                    }
                    if (terrainIndirect && TERRAIN_SYNTHETIC_ATTRS.contains(baseName)) {
                        if (syntheticAttrTypes != null) syntheticAttrTypes.put(baseName, type);
                        continue;
                    }
                    Integer knownLoc = attrLocs.get(baseName);
                    if (!terrainIndirect && knownLoc == null) {
                        sb2.append(zeroInitGlobalDecl(type, baseName, arrLen));
                        continue;
                    }
                    int loc = knownLoc != null ? knownLoc : attrLocs.computeIfAbsent(baseName, k -> {
                        int assigned = nextAttrLoc[0];
                        nextAttrLoc[0] += span;
                        return assigned;
                    });
                    sb2.append("layout(location = ").append(loc).append(") in ").append(type).append(' ').append(nameWithArr).append(";\n");
                } else if ((isVertex && "out".equals(dir)) || (!isVertex && "in".equals(dir))) {
                    int loc = varyingLocs.computeIfAbsent(baseName, k -> {
                        int assigned = nextVaryingLoc[0];
                        nextVaryingLoc[0] += span;
                        return assigned;
                    });
                    sb2.append("layout(location = ").append(loc).append(") ").append(interpPrefix).append(dir).append(' ')
                        .append(type).append(' ').append(nameWithArr).append(";\n");
                } else {
                    // Fragment `out` without explicit location -> assign sequential MRT locations 0, 1, 2...
                    int loc = nextFragOutLoc;
                    nextFragOutLoc += span;
                    sb2.append("layout(location = ").append(loc).append(") out ").append(type).append(' ').append(nameWithArr).append(";\n");
                }
            }
            last = m2.end();
        }
        sb2.append(intermediate, last, intermediate.length());
        return sb2.toString();
    }

    private static String zeroInitGlobalDecl(String type, String name, int arrLen) {
        if (arrLen > 0) {
            return type + " " + name + "[" + arrLen + "];\n";
        }
        String zero = switch (type) {
            case "int", "ivec2", "ivec3", "ivec4" -> type + "(0)";
            case "uint", "uvec2", "uvec3", "uvec4" -> type + "(0u)";
            case "bool", "bvec2", "bvec3", "bvec4" -> type + "(false)";
            default -> type + "(0.0)";
        };
        return type + " " + name + " = " + zero + ";\n";
    }

    private static String rewriteLegacyBuiltins(String src, boolean isVertex, boolean fullscreen) {
        String s = src;
        if (isVertex) {
            if (fullscreen) {
                // Fullscreen quad synthesized from gl_VertexIndex (0..2 triangle or 0..5 quad):
                // uv in [0,1]x[0,1], clip pos in [-1,1]x[-1,1].
                s = s.replaceAll("\\bftransform\\s*\\(\\s*\\)", "iridis_fullscreenPos()");
                s = s.replaceAll("\\bgl_Vertex\\b", "iridis_fullscreenVertex()");
                s = s.replaceAll("\\bgl_MultiTexCoord0\\b", "iridis_fullscreenTexCoord()");
                s = s.replaceAll("\\bgl_MultiTexCoord1\\b", "vec4(0.0, 0.0, 0.0, 1.0)");
                s = s.replaceAll("\\bgl_Color\\b", "vec4(1.0)");
                s = s.replaceAll("\\bgl_Normal\\b", "vec3(0.0, 0.0, 1.0)");
            } else {
                s = s.replaceAll("\\bftransform\\s*\\(\\s*\\)", "(iridis_ProjectionMatrix * (iridis_ModelViewMatrix * iridis_Vertex))");
                s = s.replaceAll("\\bgl_Vertex\\b", "iridis_Vertex");
                s = s.replaceAll("\\bgl_Color\\b", "iridis_Color");
                s = s.replaceAll("\\bgl_MultiTexCoord0\\b", "iridis_TexCoord0");
                s = s.replaceAll("\\bgl_MultiTexCoord1\\b", "iridis_TexCoord1");
                s = s.replaceAll("\\bgl_Normal\\b", "iridis_Normal");
                // Iris core profile aliases
                s = s.replaceAll("\\bvaPosition\\b", "iridis_Vertex.xyz");
                s = s.replaceAll("\\bvaColor\\b", "iridis_Color");
                s = s.replaceAll("\\bvaUV0\\b", "iridis_TexCoord0.xy");
                s = s.replaceAll("\\bvaUV2\\b", "ivec2(iridis_TexCoord1.xy)");
                s = s.replaceAll("\\bvaNormal\\b", "iridis_Normal");
            }
            s = s.replaceAll("\\bgl_VertexID\\b", "gl_VertexIndex");
            s = s.replaceAll("\\bgl_InstanceID\\b", "gl_InstanceIndex");
            s = s.replaceAll("\\bgl_TexCoord\\s*\\[\\s*0\\s*]", "iridis_LegacyTexCoord0");
            s = s.replaceAll("\\bgl_TexCoord\\s*\\[\\s*1\\s*]", "iridis_LegacyTexCoord1");
            s = s.replaceAll("\\bgl_FogFragCoord\\b", "iridis_FogFragCoord_unused");
        } else {
            s = s.replaceAll("\\bgl_VertexID\\b", "gl_VertexIndex");
            s = s.replaceAll("\\bgl_InstanceID\\b", "gl_InstanceIndex");
            s = s.replaceAll("\\bgl_TexCoord\\s*\\[\\s*0\\s*]", "iridis_LegacyTexCoord0");
            s = s.replaceAll("\\bgl_TexCoord\\s*\\[\\s*1\\s*]", "iridis_LegacyTexCoord1");
            s = s.replaceAll("\\bgl_FogFragCoord\\b", "0.0");
        }

        // Rename legacy gl_* matrix uniforms to GLSL 450 compliant UBO member names.
        for (var e : BUILTIN_GL_UNIFORM_RENAMES.entrySet()) {
            if (s.contains(e.getKey())) {
                s = s.replaceAll("\\b" + e.getKey() + "\\b", e.getValue());
            }
        }

        // gl_Fog struct fields
        s = s.replaceAll("\\bgl_Fog\\.color\\b", "iridis_FogColor");
        s = s.replaceAll("\\bgl_Fog\\.start\\b", "iridis_FogParams.x");
        s = s.replaceAll("\\bgl_Fog\\.end\\b", "iridis_FogParams.y");
        s = s.replaceAll("\\bgl_Fog\\.density\\b", "iridis_FogParams.z");
        s = s.replaceAll("\\bgl_Fog\\.scale\\b", "iridis_FogParams.w");

        return rewriteLegacyTextureFunctions(s);
    }

    private static String rewriteLegacyTextureFunctions(String src) {
        String s = src;
        s = s.replaceAll("\\btexture2DProjLod\\s*\\(", "textureProjLod(");
        s = s.replaceAll("\\btexture2DLod\\s*\\(", "textureLod(");
        s = s.replaceAll("\\btexture2DGrad\\s*\\(", "textureGrad(");
        s = s.replaceAll("\\btexture2DGradARB\\s*\\(", "textureGrad(");
        s = s.replaceAll("\\btexture2DProj\\s*\\(", "textureProj(");
        s = s.replaceAll("\\btexture2D\\s*\\(", "texture(");
        s = s.replaceAll("\\btexture1DLod\\s*\\(", "textureLod(");
        s = s.replaceAll("\\btexture1D\\s*\\(", "texture(");
        s = s.replaceAll("\\btexture3DLod\\s*\\(", "textureLod(");
        s = s.replaceAll("\\btexture3D\\s*\\(", "texture(");
        s = s.replaceAll("\\btextureCubeLod\\s*\\(", "textureLod(");
        s = s.replaceAll("\\btextureCube\\s*\\(", "texture(");
        s = s.replaceAll("\\btexelFetch2D\\s*\\(", "texelFetch(");
        s = s.replaceAll("\\bshadow2DProjLod\\s*\\(", "iridis_shadow2DProjLod(");
        s = s.replaceAll("\\bshadow2DProj\\s*\\(", "iridis_shadow2DProj(");
        s = s.replaceAll("\\bshadow2DLod\\s*\\(", "iridis_shadow2DLod(");
        s = s.replaceAll("\\bshadow2D\\s*\\(", "iridis_shadow2D(");
        return s;
    }

    private static String rewriteFragmentOutputs(String src, int[] drawBuffers, Set<Integer> usedOutputs) {
        int maxOutputs = Math.max(1, drawBuffers != null ? drawBuffers.length : 1);
        Matcher m = FRAG_DATA_USE.matcher(src);
        StringBuilder sb = new StringBuilder(src.length());
        int last = 0;
        while (m.find()) {
            sb.append(src, last, m.start());
            int idx = Integer.parseInt(m.group(1));
            if (idx >= 0 && idx < maxOutputs && (drawBuffers == null || drawBuffers[idx] >= 0)) {
                usedOutputs.add(idx);
                sb.append("iridis_FragData_").append(idx);
            } else {
                // Drop writes past active DRAWBUFFERS cleanly using a local sink variable.
                sb.append("iridis_DroppedFragData");
            }
            last = m.end();
        }
        sb.append(src, last, src.length());
        String s = sb.toString();

        if (s.contains("gl_FragColor")) {
            usedOutputs.add(0);
            s = s.replaceAll("\\bgl_FragColor\\b", "iridis_FragData_0");
        }
        return s;
    }

    private static String buildSharedHeader(
        Std140Layout uboLayout,
        Map<String, SamplerBinding> samplerMap,
        Set<String> stageUniforms
    ) {
        StringBuilder sb = new StringBuilder();
        if (!uboLayout.fields().isEmpty()) {
            sb.append("layout(std140, binding = 0) uniform IridisUniforms {\n");
            for (var field : uboLayout.fields().values()) {
                String memberName = (stageUniforms != null && !stageUniforms.contains(field.name()))
                    ? ("_iridis_other_" + field.name())
                    : field.name();
                sb.append("    ").append(field.glslType()).append(' ').append(memberName);
                if (field.isArray()) {
                    sb.append('[').append(field.arrayLength()).append(']');
                }
                sb.append(";\n");
            }
            sb.append("};\n");
        }
        for (var smp : samplerMap.values()) {
            String t = smp.glslType();
            String glslName = "texture".equals(smp.name()) ? "iridis_smp_texture" : smp.name();
            if (smp.isImage()) {
                String fmt = smp.imageFormat() != null && !smp.imageFormat().isEmpty()
                    ? smp.imageFormat()
                    : (t.startsWith("uimage") ? "r32ui" : (t.startsWith("iimage") ? "r32i" : "rgba16f"));
                String quals = (smp.memoryQualifiers() != null && !smp.memoryQualifiers().isEmpty())
                    ? (smp.memoryQualifiers() + " ") : "";
                sb.append("layout(").append(fmt).append(", binding = ").append(smp.binding()).append(") uniform ")
                    .append(quals).append(t).append(' ').append(glslName).append(";\n");
            } else {
                sb.append("layout(binding = ").append(smp.binding()).append(") uniform ")
                    .append(t).append(' ').append(glslName).append(";\n");
            }
        }
        sb.append("""
            vec4 iridis_shadow2D(sampler2DShadow s, vec3 p) { return vec4(texture(s, p)); }
            vec4 iridis_shadow2D(sampler2D s, vec3 p) { return vec4(step(p.z, texture(s, p.xy).r)); }
            vec4 iridis_shadow2DLod(sampler2DShadow s, vec3 p, float lod) { return vec4(textureLod(s, p, lod)); }
            vec4 iridis_shadow2DLod(sampler2D s, vec3 p, float lod) { return vec4(step(p.z, textureLod(s, p.xy, lod).r)); }
            vec4 iridis_shadow2DProj(sampler2DShadow s, vec4 p) { return vec4(textureProj(s, p)); }
            vec4 iridis_shadow2DProj(sampler2D s, vec4 p) { vec3 q = p.xyz / max(abs(p.w), 1e-6); return vec4(step(q.z, texture(s, q.xy).r)); }
            vec4 iridis_shadow2DProjLod(sampler2DShadow s, vec4 p, float lod) { return vec4(textureProjLod(s, p, lod)); }
            vec4 iridis_shadow2DProjLod(sampler2D s, vec4 p, float lod) { vec3 q = p.xyz / max(abs(p.w), 1e-6); return vec4(step(q.z, textureLod(s, q.xy, lod).r)); }
            """);
        return sb.toString();
    }

    private static String buildVertexShader(
        String sharedHeader,
        String body,
        VertexInputMode inputMode,
        boolean separateAo,
        boolean oldLighting,
        boolean netherCardinal,
        Map<String, String> syntheticAttrTypes
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("#version 450 core\n");
        sb.append(sharedHeader);
        if (inputMode == VertexInputMode.FULLSCREEN) {
            sb.append("""
                vec2 iridis_fsUv() {
                    const vec2 pos[6] = vec2[6](
                        vec2(0.0, 0.0), vec2(1.0, 0.0), vec2(1.0, 1.0),
                        vec2(0.0, 0.0), vec2(1.0, 1.0), vec2(0.0, 1.0)
                    );
                    return pos[gl_VertexIndex % 6];
                }
                vec4 iridis_fullscreenVertex() { return vec4(iridis_fsUv(), 0.0, 1.0); }
                vec4 iridis_fullscreenTexCoord() { return vec4(iridis_fsUv(), 0.0, 1.0); }
                vec4 iridis_fullscreenPos() { return vec4(iridis_fsUv() * 2.0 - 1.0, 0.0, 1.0); }
                """);
        } else if (inputMode == VertexInputMode.TERRAIN_INDIRECT) {
            boolean needsNormal = body.contains("iridis_Normal");
            boolean needsColor = body.contains("iridis_Color");
            boolean needsUv0 = body.contains("iridis_TexCoord0");
            boolean needsUv2 = body.contains("iridis_TexCoord1");
            boolean needsEntity = body.contains("mc_Entity");
            boolean needsTangent = body.contains("at_tangent");
            boolean needsMidTex = body.contains("mc_midTexCoord");
            boolean needsMidBlock = body.contains("at_midBlock");
            boolean needsNormalForAo = needsColor && !oldLighting;
            boolean needsFaceNormal = needsNormal || needsNormalForAo || needsTangent || needsMidBlock;
            boolean needsAllUv = needsTangent || needsMidTex;
            boolean needsAllCorners = needsAllUv || needsMidBlock;

            String entityType = syntheticAttrTypes != null ? syntheticAttrTypes.getOrDefault("mc_Entity", "vec4") : "vec4";
            String midTexType = syntheticAttrTypes != null ? syntheticAttrTypes.getOrDefault("mc_midTexCoord", "vec4") : "vec4";
            String tangentType = syntheticAttrTypes != null ? syntheticAttrTypes.getOrDefault("at_tangent", "vec4") : "vec4";
            String midBlockType = syntheticAttrTypes != null ? syntheticAttrTypes.getOrDefault("at_midBlock", "vec4") : "vec4";

            sb.append("""
                layout(location = 0) in ivec3 iridis_ChunkPosition;
                layout(location = 1) in float iridis_ChunkVisibility;
                layout(location = 2) in ivec2 iridis_BufferStartOffsets;
                layout(std430, binding = 15) readonly buffer IridisTerrainVertexBuffer {
                    uvec4 iridis_TerrainData[];
                };

                vec4 iridis_Vertex = vec4(0.0, 0.0, 0.0, 1.0);
                vec4 iridis_Color = vec4(1.0);
                vec4 iridis_TexCoord0 = vec4(0.0, 0.0, 0.0, 1.0);
                vec4 iridis_TexCoord1 = vec4(0.0, 240.0, 0.0, 1.0);
                vec3 iridis_Normal = vec3(0.0, 1.0, 0.0);
                """);
            sb.append(entityType).append(" mc_Entity = ").append(entityType).append("(0.0);\n");
            sb.append(midTexType).append(" mc_midTexCoord = ").append(midTexType).append("(0.0);\n");
            sb.append(tangentType).append(" at_tangent = ").append(tangentType).append("(0.0);\n");
            sb.append(midBlockType).append(" at_midBlock = ").append(midBlockType).append("(0.0);\n");
            sb.append("""

                vec3 iridis_unpackPos(int packed) {
                    return vec3((packed & 0xFF) - 7, ((packed >> 8) & 0xFF) - 7, ((packed >> 16) & 0xFF) - 7) / 15.0;
                }
                vec4 iridis_unpackUnorm(uint packed) {
                    return vec4(packed & 0xFFu, (packed >> 8u) & 0xFFu, (packed >> 16u) & 0xFFu, (packed >> 24u) & 0xFFu) / 255.0;
                }
                void iridis_decodeTerrainVertex() {
                    int faceID = gl_VertexIndex >> 2;
                    int cornerID = gl_VertexIndex & 3;
                    int startOffset = iridis_BufferStartOffsets.x + faceID * 2;
                    uvec4 packedData1 = iridis_TerrainData[startOffset];
                    uvec4 packedData2 = iridis_TerrainData[startOffset + 1];

                    vec3 basePos = iridis_unpackPos(int(packedData1.x));
                    int bakedQuadIndex = int(packedData2.y);
                    int qBase = iridis_BufferStartOffsets.y + bakedQuadIndex * 8;
                """);
            if (needsAllUv) {
                sb.append("""
                        vec4 c0 = uintBitsToFloat(iridis_TerrainData[qBase + 0]);
                        float v0 = uintBitsToFloat(iridis_TerrainData[qBase + 1].r);
                        vec4 c1 = uintBitsToFloat(iridis_TerrainData[qBase + 2]);
                        float v1 = uintBitsToFloat(iridis_TerrainData[qBase + 3].r);
                        vec4 c2 = uintBitsToFloat(iridis_TerrainData[qBase + 4]);
                        float v2 = uintBitsToFloat(iridis_TerrainData[qBase + 5].r);
                        vec4 c3 = uintBitsToFloat(iridis_TerrainData[qBase + 6]);
                        float v3 = uintBitsToFloat(iridis_TerrainData[qBase + 7].r);
                        vec3 lp = (cornerID == 0) ? c0.xyz : ((cornerID == 1) ? c1.xyz : ((cornerID == 2) ? c2.xyz : c3.xyz));
                        vec2 uv0 = (cornerID == 0) ? vec2(c0.w, v0) : ((cornerID == 1) ? vec2(c1.w, v1) : ((cornerID == 2) ? vec2(c2.w, v2) : vec2(c3.w, v3)));
                    """);
            } else if (needsAllCorners) {
                sb.append("""
                        vec4 c0 = uintBitsToFloat(iridis_TerrainData[qBase + 0]);
                        vec4 c1 = uintBitsToFloat(iridis_TerrainData[qBase + 2]);
                        vec4 c2 = uintBitsToFloat(iridis_TerrainData[qBase + 4]);
                        vec4 c3 = uintBitsToFloat(iridis_TerrainData[qBase + 6]);
                        vec4 cMine = (cornerID == 0) ? c0 : ((cornerID == 1) ? c1 : ((cornerID == 2) ? c2 : c3));
                        vec3 lp = cMine.xyz;
                    """);
                if (needsUv0) {
                    sb.append("""
                            float vMine = uintBitsToFloat(iridis_TerrainData[qBase + cornerID * 2 + 1].r);
                            vec2 uv0 = vec2(cMine.w, vMine);
                        """);
                }
            } else if (needsFaceNormal) {
                sb.append("""
                        vec4 c0 = uintBitsToFloat(iridis_TerrainData[qBase + 0]);
                        vec4 c1 = uintBitsToFloat(iridis_TerrainData[qBase + 2]);
                        vec4 c2 = uintBitsToFloat(iridis_TerrainData[qBase + 4]);
                        vec4 cMine = (cornerID == 0) ? c0 : ((cornerID == 1) ? c1 : ((cornerID == 2) ? c2 : uintBitsToFloat(iridis_TerrainData[qBase + 6])));
                        vec3 lp = cMine.xyz;
                    """);
                if (needsUv0) {
                    sb.append("""
                            float vMine = uintBitsToFloat(iridis_TerrainData[qBase + cornerID * 2 + 1].r);
                            vec2 uv0 = vec2(cMine.w, vMine);
                        """);
                }
            } else {
                sb.append("""
                        vec4 cMine = uintBitsToFloat(iridis_TerrainData[qBase + cornerID * 2]);
                        vec3 lp = cMine.xyz;
                    """);
                if (needsUv0) {
                    sb.append("""
                            float vMine = uintBitsToFloat(iridis_TerrainData[qBase + cornerID * 2 + 1].r);
                            vec2 uv0 = vec2(cMine.w, vMine);
                        """);
                }
            }
            sb.append("""
                    vec3 localBlockPos = basePos + lp;
                    vec3 camRelPos = localBlockPos + vec3(iridis_ChunkPosition - iridis_CameraBlockPos) + iridis_CameraOffset;
                    iridis_Vertex = vec4(camRelPos, 1.0);
                """);
            if (needsUv0) {
                sb.append("    iridis_TexCoord0 = vec4(uv0, 0.0, 1.0);\n");
            }
            if (needsUv2) {
                sb.append("""
                        uint lightPair = ((cornerID >> 1) == 1) ? packedData2.x : packedData1.w;
                        uint light16 = (lightPair >> (16u * (uint(cornerID) & 1u))) & 0xFFFFu;
                        vec2 uv2 = clamp(vec2(float(light16 & 0xFFu), float((light16 >> 8u) & 0xFFu)), vec2(0.0), vec2(240.0));
                        iridis_TexCoord1 = vec4(uv2, 0.0, 1.0);
                    """);
            }
            if (needsFaceNormal) {
                sb.append("""
                        vec3 e1 = c1.xyz - c0.xyz;
                        vec3 e2 = c2.xyz - c0.xyz;
                        vec3 nrm = cross(e1, e2);
                        float nLen = length(nrm);
                        nrm = (nLen > 1e-6) ? (nrm / nLen) : vec3(0.0, 1.0, 0.0);
                        iridis_Normal = nrm;
                    """);
            }
            if (needsColor) {
                sb.append("""
                        uint colorPacked = packedData1.y;
                        uint brightByte = (packedData1.z >> (8u * uint(cornerID))) & 0xFFu;
                        float brightness = float(brightByte) / 255.0;
                        vec3 biomeTint = iridis_unpackUnorm(colorPacked).yzw;
                    """);
                if (oldLighting) {
                    sb.append(separateAo
                        ? "    iridis_Color = vec4(biomeTint, brightness);\n"
                        : "    iridis_Color = vec4(biomeTint * brightness, 1.0);\n");
                } else {
                    sb.append("""
                            vec3 an = abs(nrm);
                            float dirShade = (an.y >= an.x && an.y >= an.z) ? (nrm.y >= 0.0 ? __IRIDIS_UP_SHADE__ : __IRIDIS_DOWN_SHADE__) : (an.z >= an.x ? 0.8 : 0.6);
                            float pureAo = clamp(brightness / dirShade, 0.0, 1.0);
                            iridis_Color = __IRIDIS_SEPARATE_AO__ ? vec4(biomeTint, pureAo) : vec4(biomeTint * pureAo, 1.0);
                        """
                        .replace("__IRIDIS_UP_SHADE__", netherCardinal ? "0.9" : "1.0")
                        .replace("__IRIDIS_DOWN_SHADE__", netherCardinal ? "0.9" : "0.5")
                        .replace("__IRIDIS_SEPARATE_AO__", separateAo ? "true" : "false")
                    );
                }
            }
            if (needsEntity) {
                switch (entityType) {
                    case "vec2" -> sb.append("    mc_Entity = vec2(float(int(packedData2.z)), 0.0);\n");
                    case "vec3" -> sb.append("    mc_Entity = vec3(float(int(packedData2.z)), 0.0, 0.0);\n");
                    case "float" -> sb.append("    mc_Entity = float(int(packedData2.z));\n");
                    case "int" -> sb.append("    mc_Entity = int(packedData2.z);\n");
                    default -> sb.append("    mc_Entity = vec4(float(int(packedData2.z)), 0.0, 0.0, 0.0);\n");
                }
            }
            if (needsTangent) {
                sb.append("""
                        vec2 duv1 = vec2(c1.w, v1) - vec2(c0.w, v0);
                        vec2 duv2 = vec2(c2.w, v2) - vec2(c0.w, v0);
                        float det = duv1.x * duv2.y - duv2.x * duv1.y;
                        vec3 tanVec = abs(det) > 1e-8 ? ((e1 * duv2.y - e2 * duv1.y) / det) : vec3(1.0, 0.0, 0.0);
                        vec3 bitVec = abs(det) > 1e-8 ? ((e2 * duv1.x - e1 * duv2.x) / det) : vec3(0.0, 0.0, 1.0);
                        float tLen = length(tanVec);
                        tanVec = (tLen > 1e-6) ? (tanVec / tLen) : (abs(nrm.y) < 0.9 ? normalize(cross(vec3(0.0, 1.0, 0.0), nrm)) : vec3(1.0, 0.0, 0.0));
                        float handed = dot(cross(tanVec, nrm), bitVec) < 0.0 ? -1.0 : 1.0;
                    """);
                if ("vec3".equals(tangentType)) {
                    sb.append("    at_tangent = tanVec;\n");
                } else {
                    sb.append("    at_tangent = vec4(tanVec, handed);\n");
                }
            }
            if (needsMidTex) {
                switch (midTexType) {
                    case "vec2" -> sb.append("    mc_midTexCoord = (vec2(c0.w, v0) + vec2(c1.w, v1) + vec2(c2.w, v2) + vec2(c3.w, v3)) * 0.25;\n");
                    case "vec3" -> sb.append("    mc_midTexCoord = vec3((vec2(c0.w, v0) + vec2(c1.w, v1) + vec2(c2.w, v2) + vec2(c3.w, v3)) * 0.25, 0.0);\n");
                    default -> sb.append("    mc_midTexCoord = vec4((vec2(c0.w, v0) + vec2(c1.w, v1) + vec2(c2.w, v2) + vec2(c3.w, v3)) * 0.25, 0.0, 1.0);\n");
                }
            }
            if (needsMidBlock) {
                // Compute exact enclosing block center from the quad center nudged inward along -normal
                // so top/east/south faces at integer block boundaries map to their owning block cell!
                sb.append("    vec3 iridis_quadCenter = basePos + (c0.xyz + c1.xyz + c2.xyz + c3.xyz) * 0.25 - nrm * 0.002;\n");
                sb.append("    vec3 iridis_midOff = (floor(iridis_quadCenter) + vec3(0.5) - localBlockPos) * 64.0;\n");
                if ("vec3".equals(midBlockType)) {
                    sb.append("    at_midBlock = iridis_midOff;\n");
                } else {
                    sb.append("    at_midBlock = vec4(iridis_midOff, float(packedData2.w & 0xFu));\n");
                }
            }
            sb.append("}\n");
        } else {
            if (body.contains("iridis_Vertex")) sb.append("layout(location = 0) in vec4 iridis_Vertex;\n");
            if (body.contains("iridis_Color")) sb.append("layout(location = 1) in vec4 iridis_Color;\n");
            if (body.contains("iridis_TexCoord0")) sb.append("layout(location = 2) in vec4 iridis_TexCoord0;\n");
            if (body.contains("iridis_TexCoord1")) sb.append("layout(location = 3) in vec4 iridis_TexCoord1;\n");
            if (body.contains("iridis_Normal")) sb.append("layout(location = 4) in vec3 iridis_Normal;\n");
        }
        if (body.contains("iridis_LegacyTexCoord0")) {
            sb.append("layout(location = 28) out vec4 iridis_LegacyTexCoord0;\n");
        }
        if (body.contains("iridis_LegacyTexCoord1")) {
            sb.append("layout(location = 29) out vec4 iridis_LegacyTexCoord1;\n");
        }
        if (body.contains("iridis_FogFragCoord_unused")) {
            sb.append("float iridis_FogFragCoord_unused = 0.0;\n");
        }
        if (inputMode == VertexInputMode.TERRAIN_INDIRECT) {
            Matcher mainMatcher = MAIN_FUNCTION.matcher(body);
            if (mainMatcher.find()) {
                String wrapped = mainMatcher.replaceFirst("void iridis_user_main()");
                sb.append(wrapped).append('\n');
                sb.append("void main() {\n");
                sb.append("    iridis_decodeTerrainVertex();\n");
                sb.append("    iridis_user_main();\n");
                sb.append("    gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5;\n");
                sb.append("}\n");
            } else {
                sb.append(body).append('\n');
            }
        } else if (inputMode == VertexInputMode.GENERIC_GEOMETRY) {
            Matcher mainMatcher = MAIN_FUNCTION.matcher(body);
            if (mainMatcher.find()) {
                String wrapped = mainMatcher.replaceFirst("void iridis_user_main()");
                sb.append(wrapped).append('\n');
                sb.append("""
                    void main() {
                        iridis_user_main();
                        gl_Position.z = gl_Position.z * 0.5 + gl_Position.w * 0.5;
                    }
                    """);
            } else {
                sb.append(body).append('\n');
            }
        } else {
            sb.append(body).append('\n');
        }
        return sb.toString();
    }

    private static String buildFragmentShader(String sharedHeader, String body, Set<Integer> usedOutputs, float alphaTestRef) {
        StringBuilder sb = new StringBuilder();
        sb.append("#version 450 core\n");
        sb.append(sharedHeader);
        if (body.contains("iridis_LegacyTexCoord0")) {
            sb.append("layout(location = 28) in vec4 iridis_LegacyTexCoord0;\n");
        }
        if (body.contains("iridis_LegacyTexCoord1")) {
            sb.append("layout(location = 29) in vec4 iridis_LegacyTexCoord1;\n");
        }
        for (int loc : usedOutputs) {
            sb.append("layout(location = ").append(loc).append(") out vec4 iridis_FragData_").append(loc).append(";\n");
        }
        if (body.contains("iridis_DroppedFragData")) {
            sb.append("vec4 iridis_DroppedFragData = vec4(0.0);\n");
        }
        if (alphaTestRef > 0.0f && usedOutputs.contains(0)) {
            Matcher mainMatcher = MAIN_FUNCTION.matcher(body);
            if (mainMatcher.find()) {
                sb.append(mainMatcher.replaceFirst("void iridis_user_frag_main()")).append('\n');
                sb.append("void main() {\n    iridis_user_frag_main();\n    if (iridis_FragData_0.a < ")
                    .append(alphaTestRef).append(") discard;\n}\n");
                return sb.toString();
            }
        }
        sb.append(body).append('\n');
        return sb.toString();
    }
}
