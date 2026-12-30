package dev.iridis.shaderpack.runtime;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalCommandEncoder;
import dev.rhodium.backend.MetalComputePipeline;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalRenderPipeline;
import dev.rhodium.backend.MetalSampler;
import dev.rhodium.backend.MetalSurface;
import dev.rhodium.backend.MetalTexture;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import dev.iridis.shaderpack.compiler.GlslCompatibilityTransformer;
import dev.iridis.shaderpack.compiler.ShaderPackCompiler;
import dev.iridis.shaderpack.pack.BuiltInShaderPacks;
import dev.iridis.shaderpack.pack.ShaderDirectives;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.pack.ShaderProperties;
import dev.iridis.shaderpack.pack.ShaderStage;
import dev.iridis.shaderpack.rt.IridisRtRenderer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live GPU execution pipeline for an Iris/OptiFine {@link ShaderPack} running natively on
 * {@link MetalDevice}. Compiles translated MSL programs into {@code MTLRenderPipelineState} /
 * {@code MTLComputePipelineState}, manages {@link PackRenderTargets} and {@link FrameUniforms},
 * bridges Minecraft's world color/depth targets into {@code colortex0..15} and {@code depthtex0..1}
 * (including view-space normal synthesis from depth), and executes {@code prepare* → deferred* →
 * composite* → final} plus optional Apple Silicon MetalFX Spatial upscaling.
 */
public final class ShaderPackPipeline implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("Iridis/ShaderPipeline");

    // Row-preserving / Y-flipping color copy shader (handles RGBA8 <-> RGBA16F/RG11B10F + Metal<->OpenGL Y orientation).
    private static final String SCENE_COPY_MSL = """
        #include <metal_stdlib>
        using namespace metal;
        struct CopyOut { float4 pos [[position]]; float2 uv; };
        vertex CopyOut copy_vs(uint vid [[vertex_id]]) {
            float2 uv = float2((vid << 1) & 2, vid & 2);
            CopyOut o;
            o.pos = float4(uv.x * 2.0f - 1.0f, 1.0f - uv.y * 2.0f, 0.0f, 1.0f);
            o.uv = uv;
            return o;
        }
        fragment float4 copy_fs(CopyOut in [[stage_in]], texture2d<float> src [[texture(0)]]) {
            constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::linear);
            return src.sample(s, in.uv);
        }
        fragment float4 copy_flip_y_fs(CopyOut in [[stage_in]], texture2d<float> src [[texture(0)]]) {
            constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::linear);
            return src.sample(s, float2(in.uv.x, 1.0f - in.uv.y));
        }
        """;

    // Depth copy/resample shader (supports MetalFX scale, Y-flip to OpenGL orientation, and
    // MC 26.4 reversed-Z [1..0] -> standard Iris/OptiFine OpenGL depth [0..1] conversion).
    private static final String DEPTH_COPY_MSL = """
        #include <metal_stdlib>
        using namespace metal;
        struct CopyOut { float4 pos [[position]]; float2 uv; };
        struct DepthOut { float depth [[depth(any)]]; };
        vertex CopyOut copy_vs(uint vid [[vertex_id]]) {
            float2 uv = float2((vid << 1) & 2, vid & 2);
            CopyOut o;
            o.pos = float4(uv.x * 2.0f - 1.0f, 1.0f - uv.y * 2.0f, 0.0f, 1.0f);
            o.uv = uv;
            return o;
        }
        fragment DepthOut copy_depth_fs(CopyOut in [[stage_in]], texture2d<float> src [[texture(0)]]) {
            constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::nearest);
            DepthOut o;
            o.depth = src.sample(s, in.uv).r;
            return o;
        }
        fragment DepthOut copy_depth_rev_fs(CopyOut in [[stage_in]], texture2d<float> src [[texture(0)]]) {
            constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::nearest);
            DepthOut o;
            o.depth = 1.0f - src.sample(s, in.uv).r;
            return o;
        }
        fragment DepthOut copy_depth_flip_fs(CopyOut in [[stage_in]], texture2d<float> src [[texture(0)]]) {
            constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::nearest);
            DepthOut o;
            o.depth = src.sample(s, float2(in.uv.x, 1.0f - in.uv.y)).r;
            return o;
        }
        """;

    // Reconstructs smooth right-handed OpenGL view-space normals from OpenGL-oriented depthtex0
    // (uv.y=0 bottom, uv.y=1 top) + gbufferProjectionInverse.
    private static final String NORMAL_SEED_MSL = """
        #include <metal_stdlib>
        using namespace metal;
        struct SeedOut { float4 pos [[position]]; float2 uv; };
        struct SeedUniforms {
            float4x4 projInv;
            float2 invSize;
            float2 _pad;
        };
        vertex SeedOut seed_vs(uint vid [[vertex_id]]) {
            float2 uv = float2((vid << 1) & 2, vid & 2);
            SeedOut o;
            o.pos = float4(uv.x * 2.0f - 1.0f, 1.0f - uv.y * 2.0f, 0.0f, 1.0f);
            o.uv = uv;
            return o;
        }
        static float3 viewPosFromDepth(float2 uv, float depth, float4x4 projInv) {
            // depthtex0 is in OpenGL orientation: uv.y=0 is BOTTOM (-1 NDC), uv.y=1 is TOP (+1 NDC).
            float4 clip = float4(uv.x * 2.0f - 1.0f, uv.y * 2.0f - 1.0f, depth * 2.0f - 1.0f, 1.0f);
            float4 v = projInv * clip;
            return v.xyz / max(abs(v.w), 1e-5f);
        }
        fragment float4 seed_fs(
            SeedOut in [[stage_in]],
            constant SeedUniforms &u [[buffer(0)]],
            texture2d<float> depthTex [[texture(0)]]
        ) {
            constexpr sampler s(coord::normalized, address::clamp_to_edge, filter::nearest);
            float d0 = depthTex.sample(s, in.uv).r;
            if (d0 >= 0.99999f) {
                return float4(0.5f, 0.5f, 1.0f, 1.0f);
            }
            float dx = depthTex.sample(s, clamp(in.uv + float2(u.invSize.x, 0.0f), 0.0f, 1.0f)).r;
            float dy = depthTex.sample(s, clamp(in.uv + float2(0.0f, u.invSize.y), 0.0f, 1.0f)).r;
            float3 p0 = viewPosFromDepth(in.uv, d0, u.projInv);
            float3 px = viewPosFromDepth(in.uv + float2(u.invSize.x, 0.0f), dx, u.projInv);
            float3 py = viewPosFromDepth(in.uv + float2(0.0f, u.invSize.y), dy, u.projInv);
            float3 n = normalize(cross(px - p0, py - p0));
            if (any(isnan(n)) || length(n) < 0.01f) n = float3(0.0f, 1.0f, 0.0f);
            return float4(n * 0.5f + 0.5f, 1.0f);
        }
        """;

    // Computes per-pixel GPU motion vectors (RG16F, in input texels pointing current -> previous)
    // and reactive mask (R8Unorm) for Apple Silicon hardware MTLFXTemporalScaler.
    // Handles static terrain reprojection, sky rotation-only reprojection, camera-locked hand
    // (depth <= 0.1255), translucent water/glass reactivity (depthtex0 < depthtex1), and borders.
    private static final String MOTION_VECTOR_MSL = """
        #include <metal_stdlib>
        using namespace metal;
        struct MvOut { float4 pos [[position]]; float2 uv; };
        struct MvFragOut {
            float4 motion [[color(0)]];
            float4 reactive [[color(1)]];
        };
        struct MvUniforms {
            float4x4 currClipToWorldRel;
            float4x4 prevWorldRelToClip;
            float4x4 skyCurrToPrevClip;
            float4 cameraDelta; // xyz = currCam - prevCam, w = resetFlag
            float4 texSize;     // xy = (W, H), zw = (1/W, 1/H)
        };
        vertex MvOut mv_vs(uint vid [[vertex_id]]) {
            float2 uv = float2((vid << 1) & 2, vid & 2);
            MvOut o;
            o.pos = float4(uv.x * 2.0f - 1.0f, 1.0f - uv.y * 2.0f, 0.0f, 1.0f);
            o.uv = uv;
            return o;
        }
        fragment MvFragOut mv_fs(
            MvOut in [[stage_in]],
            constant MvUniforms &u [[buffer(0)]],
            texture2d<float> depth0Tex [[texture(0)]],
            texture2d<float> depth1Tex [[texture(1)]]
        ) {
            constexpr sampler ns(coord::normalized, address::clamp_to_edge, filter::nearest);
            MvFragOut out;
            if (u.cameraDelta.w > 0.5f) {
                out.motion = float4(0.0f);
                out.reactive = float4(1.0f, 0.0f, 0.0f, 1.0f);
                return out;
            }
            float d0 = depth0Tex.sample(ns, in.uv).r;
            // First-person hand rendered in MC_HAND_DEPTH [0..0.125]: camera-locked, fully reactive so sway never ghosts.
            if (d0 <= 0.1255f) {
                out.motion = float4(0.0f);
                out.reactive = float4(1.0f, 0.0f, 0.0f, 1.0f);
                return out;
            }
            float2 ndc = in.uv * 2.0f - 1.0f;
            float4 prevClip;
            float reactive = 0.0f;
            if (d0 >= 0.9999f) {
                // Infinite sky/clouds: pure camera rotation reprojection + mild reactivity for moving clouds.
                prevClip = u.skyCurrToPrevClip * float4(ndc.x, ndc.y, 1.0f, 1.0f);
                reactive = 0.35f;
            } else {
                float4 worldRelH = u.currClipToWorldRel * float4(ndc.x, ndc.y, d0 * 2.0f - 1.0f, 1.0f);
                float3 worldRel = worldRelH.xyz / max(abs(worldRelH.w), 1e-5f);
                float3 prevWorldRel = worldRel + u.cameraDelta.xyz;
                prevClip = u.prevWorldRelToClip * float4(prevWorldRel, 1.0f);
                float d1 = depth1Tex.sample(ns, in.uv).r;
                if (d0 < d1 - 1e-5f) {
                    // Translucent water / glass / particles: keep reflections & wave motion crisp without trails.
                    reactive = 0.65f;
                }
            }
            if (prevClip.w <= 1e-5f) {
                out.motion = float4(0.0f);
                out.reactive = float4(1.0f, 0.0f, 0.0f, 1.0f);
                return out;
            }
            float2 prevUv = (prevClip.xy / prevClip.w) * 0.5f + 0.5f;
            float2 mv = (prevUv - in.uv) * u.texSize.xy;
            if (any(isnan(mv)) || any(isinf(mv))) {
                out.motion = float4(0.0f);
                out.reactive = float4(1.0f, 0.0f, 0.0f, 1.0f);
                return out;
            }
            if (prevUv.x < 0.0f || prevUv.x > 1.0f || prevUv.y < 0.0f || prevUv.y > 1.0f) {
                reactive = max(reactive, 0.85f);
            }
            out.motion = float4(mv.x, mv.y, 0.0f, 0.0f);
            out.reactive = float4(reactive, 0.0f, 0.0f, 1.0f);
            return out;
        }
        """;

    // Depth-tested entity/mob/chest/hand overlay: merges foreground non-terrain pixels from MC's
    // sceneColor/sceneDepth into OpenGL-oriented colortex0 + depthtex0 while discarding vanilla sky
    // and rejecting terrain/water already shaded by gbuffers_terrain + gbuffers_water.
    private static final String ENTITY_OVERLAY_MSL = """
        #include <metal_stdlib>
        using namespace metal;
        struct OverlayOut { float4 pos [[position]]; float2 uv; };
        struct OverlayFragOut {
            float4 color [[color(0)]];
            float depth [[depth(any)]];
        };
        struct OverlayParams {
            float linearize;
            float reversedZ;
            float2 _pad;
        };
        vertex OverlayOut overlay_vs(uint vid [[vertex_id]]) {
            float2 uv = float2((vid << 1) & 2, vid & 2);
            OverlayOut o;
            o.pos = float4(uv.x * 2.0f - 1.0f, 1.0f - uv.y * 2.0f, 0.0f, 1.0f);
            o.uv = uv;
            return o;
        }
        fragment OverlayFragOut overlay_fs(
            OverlayOut in [[stage_in]],
            constant OverlayParams &p [[buffer(0)]],
            texture2d<float> sceneColor [[texture(0)]],
            texture2d<float> sceneDepth [[texture(1)]]
        ) {
            constexpr sampler ls(coord::normalized, address::clamp_to_edge, filter::linear);
            constexpr sampler ns(coord::normalized, address::clamp_to_edge, filter::nearest);
            float rawD = sceneDepth.sample(ns, in.uv).r;
            float mcDepth = p.reversedZ > 0.5f ? (1.0f - rawD) : rawD;
            if (mcDepth >= 0.9998f) {
                discard_fragment();
            }
            float4 col = sceneColor.sample(ls, in.uv);
            if (p.linearize > 0.5f) {
                col.rgb = pow(max(col.rgb, float3(0.0f)), float3(2.2f));
            }
            OverlayFragOut o;
            o.color = float4(col.rgb, 1.0f);
            float bias = (1.0f - mcDepth) * 0.0005f + 0.000005f;
            o.depth = min(0.99999f, mcDepth + bias);
            return o;
        }
        """;

    // MC 26.4 DefaultVertexFormat.CHUNK_DATA_INSTANCED layout:
    // buffer slot 0: stride = 24 bytes, stepRate = 1 (PerInstance)
    //   loc 0: ChunkPosition      (RGB32_SINT, offset 0)
    //   loc 1: ChunkVisibility    (R32_FLOAT,  offset 12)
    //   loc 2: BufferStartOffsets (RG32_SINT,  offset 16)
    private static final int[] TERRAIN_INSTANCED_VBS = { 0, 24, 1 };
    private static final int[] TERRAIN_INSTANCED_VAS = {
        0, MetalConst.VTX_INT3, 0, 0,
        1, MetalConst.VTX_FLOAT, 12, 0,
        2, MetalConst.VTX_INT2, 16, 0
    };

    // Generic per-vertex layout (64 bytes/vertex) used for gbuffers_skytextured sun/moon quads:
    //   loc 0: iridis_Vertex    (FLOAT4, offset 0)
    //   loc 1: iridis_Color     (FLOAT4, offset 16)
    //   loc 2: iridis_TexCoord0 (FLOAT4, offset 32)
    //   loc 3: iridis_TexCoord1 (FLOAT4, offset 32)
    //   loc 4: iridis_Normal    (FLOAT3, offset 48)
    private static final int[] SKY_TEXTURED_VBS = { 0, 64, 0 };
    private static final int[] SKY_TEXTURED_VAS = {
        0, MetalConst.VTX_FLOAT4, 0, 0,
        1, MetalConst.VTX_FLOAT4, 16, 0,
        2, MetalConst.VTX_FLOAT4, 32, 0,
        3, MetalConst.VTX_FLOAT4, 32, 0,
        4, MetalConst.VTX_FLOAT3, 48, 0
    };

    private static final int SK_TEX = 0;
    private static final int SK_LIGHTMAP = 1;
    private static final int SK_NORMALS = 2;
    private static final int SK_SPECULAR = 3;
    private static final int SK_DEPTH0 = 4;
    private static final int SK_DEPTH1 = 5;
    private static final int SK_SHADOW0 = 6;
    private static final int SK_SHADOW1 = 7;
    private static final int SK_SHADOWCOLOR0 = 8;
    private static final int SK_SHADOWCOLOR1 = 9;
    private static final int SK_NOISE = 10;
    private static final int SK_COLORTEX = 11;
    private static final int SK_CUSTOM_IMG = 12;
    private static final int SK_STAGE_CUSTOM = 13;
    private static final int SK_ATLAS_ALIAS = 14;
    private static final int SK_DEFAULT_WHITE = 15;

    private record ResolvedSampler(
        int kind,
        int colortexIdx,
        int binding,
        int stageMask,
        boolean isImage,
        String customImgName,
        MetalTexture fixedTex,
        long fixedSamplerHandle,
        long altSamplerHandle
    ) {}

    private record TerrainPass(
        String name,
        ShaderPackCompiler.CompiledProgram compiled,
        MetalRenderPipeline metalPipeline,
        MetalRenderPipeline noDiscardPso,
        boolean shadowPass,
        boolean[] selfReadSlots,
        Set<Integer> requestedMipmaps,
        ResolvedSampler[] resolvedSamplers
    ) {}

    private record FullscreenPass(
        String name,
        int orderIndex,
        ShaderPackCompiler.CompiledProgram compiled,
        MetalRenderPipeline metalPipeline,
        float scaleX,
        float scaleY,
        Set<Integer> requestedMipmaps,
        boolean hasDiscard,
        boolean vertexReadsGpu,
        ResolvedSampler[] resolvedSamplers
    ) {}

    private record ComputePass(
        String name,
        ShaderStage.Phase phase,
        int orderIndex,
        ShaderPackCompiler.CompiledProgram compiled,
        MetalComputePipeline metalPipeline,
        Set<Integer> requestedMipmaps,
        ResolvedSampler[] resolvedSamplers
    ) {}

    private static boolean hasVertexGpuReads(ShaderPackCompiler.CompiledProgram prog) {
        if (prog == null) return false;
        for (var sb : prog.samplers()) {
            if ((sb.stageMask() & MetalConst.STAGE_VERTEX) != 0) return true;
        }
        if (prog.ssbos() != null) {
            for (var ssbo : prog.ssbos()) {
                if ((ssbo.stageMask() & MetalConst.STAGE_VERTEX) != 0) return true;
            }
        }
        return false;
    }

    private static Set<Integer> extractRequestedMipmaps(ShaderDirectives d) {
        if (d == null || d.bufferMipmaps().isEmpty()) return Set.of();
        Set<Integer> s = new HashSet<>();
        for (var e : d.bufferMipmaps().entrySet()) {
            if (Boolean.TRUE.equals(e.getValue())) s.add(e.getKey());
        }
        return s.isEmpty() ? Set.of() : Set.copyOf(s);
    }

    private static boolean[] computeSelfReadSlots(
        ShaderPackCompiler.CompiledProgram compiled, boolean shadowPass, PackRenderTargets targets
    ) {
        int[] dbs = compiled.drawBuffers();
        int count = Math.min(8, Math.max(1, dbs != null ? dbs.length : 1));
        boolean[] slots = new boolean[count];
        if (shadowPass || dbs == null) return slots;
        for (var sb : compiled.samplers()) {
            String name = sb.name();
            // In G-buffer passes, tex/gtexture/texture/lightmap/normals/specular bind block/entity
            // material atlases — NEVER colortex0! Also skip stage custom textures.
            if ("tex".equals(name) || "gtexture".equals(name) || "texture".equals(name)
                || "lightmap".equals(name) || "normals".equals(name) || "specular".equals(name)) {
                continue;
            }
            if (targets != null && (targets.isAtlasAlias(name) || targets.stageCustomTexture(compiled.phase(), name) != null)) {
                continue;
            }
            int sIdx = ShaderDirectives.parseColortexIndex(name);
            if (sIdx < 0) continue;
            for (int i = 0; i < count; i++) {
                int db = i < dbs.length && dbs[i] >= 0 ? dbs[i] : 0;
                if (db == sIdx) {
                    slots[i] = true;
                }
            }
        }
        return slots;
    }

    private static final class GenericPass {
        final String name;
        final ShaderPackCompiler.CompiledProgram compiled;
        final ShaderProperties activeProps;
        final int[] colorFmts;
        final boolean shadowPass;
        final boolean[] selfReadSlots;
        final Set<Integer> requestedMipmaps;
        final ResolvedSampler[] resolvedSamplers;
        final boolean hasPerDrawTex;
        final boolean hasPerDrawLightmap;
        MetalRenderPipeline opaquePso;
        MetalRenderPipeline alphaPso;
        MetalRenderPipeline additivePso;

        GenericPass(
            String name,
            ShaderPackCompiler.CompiledProgram compiled,
            ShaderProperties activeProps,
            int[] colorFmts,
            boolean shadowPass,
            PackRenderTargets targets,
            ResolvedSampler[] resolvedSamplers
        ) {
            this.name = name;
            this.compiled = compiled;
            this.activeProps = activeProps;
            this.colorFmts = colorFmts;
            this.shadowPass = shadowPass;
            this.selfReadSlots = computeSelfReadSlots(compiled, shadowPass, targets);
            this.requestedMipmaps = extractRequestedMipmaps(compiled.directives());
            this.resolvedSamplers = resolvedSamplers;
            boolean texFlag = false;
            boolean lmFlag = false;
            for (ResolvedSampler rs : resolvedSamplers) {
                if (rs.kind() == SK_TEX) texFlag = true;
                else if (rs.kind() == SK_LIGHTMAP) lmFlag = true;
            }
            this.hasPerDrawTex = texFlag;
            this.hasPerDrawLightmap = lmFlag;
        }

        MetalRenderPipeline psoFor(MetalDevice device, int blendMode) {
            if (blendMode == MetalRenderPipeline.BLEND_ALPHA) {
                if (alphaPso == null) alphaPso = compile(device, MetalRenderPipeline.BLEND_ALPHA, "_alpha");
                return alphaPso;
            }
            if (blendMode == MetalRenderPipeline.BLEND_ADDITIVE) {
                if (additivePso == null) additivePso = compile(device, MetalRenderPipeline.BLEND_ADDITIVE, "_add");
                return additivePso;
            }
            if (opaquePso == null) opaquePso = compile(device, MetalRenderPipeline.BLEND_NONE, "");
            return opaquePso;
        }

        private MetalRenderPipeline compile(MetalDevice device, int blendMode, String suffix) {
            int[] blendSpecs = (!shadowPass && activeProps != null)
                ? activeProps.resolvePerAttachmentBlend(name, compiled.drawBuffers(), blendMode)
                : null;
            if (blendSpecs != null) {
                return MetalRenderPipeline.compileFromMslWithPerAttachmentBlend(
                    device,
                    "iridis:" + name + suffix,
                    compiled.vertexMsl().mslSource(),
                    compiled.vertexMsl().entryPoint(),
                    compiled.fragmentMsl().mslSource(),
                    compiled.fragmentMsl().entryPoint(),
                    colorFmts,
                    blendSpecs,
                    MetalConst.FMT_DEPTH32_FLOAT,
                    true,
                    MetalConst.COMPARE_LEQUAL,
                    MetalConst.CULL_NONE,
                    GeometryDrawCapture.GENERIC_VBS,
                    GeometryDrawCapture.GENERIC_VAS,
                    SHADER_MATH_MODE
                );
            }
            return MetalRenderPipeline.compileFromMslWithLayout(
                device,
                "iridis:" + name + suffix,
                compiled.vertexMsl().mslSource(),
                compiled.vertexMsl().entryPoint(),
                compiled.fragmentMsl().mslSource(),
                compiled.fragmentMsl().entryPoint(),
                colorFmts,
                blendMode,
                MetalConst.FMT_DEPTH32_FLOAT,
                true,
                MetalConst.COMPARE_LEQUAL,
                MetalConst.CULL_NONE,
                GeometryDrawCapture.GENERIC_VBS,
                GeometryDrawCapture.GENERIC_VAS,
                SHADER_MATH_MODE
            );
        }

        void close() {
            if (opaquePso != null) opaquePso.close();
            if (alphaPso != null) alphaPso.close();
            if (additivePso != null) additivePso.close();
        }
    }

    private static final boolean PROFILE_ENABLED = Boolean.getBoolean("iridis.profile");
    private static final boolean GPU_STAGE_PROFILE = Boolean.getBoolean("iridis.gpuStageProfile");
    private static final boolean DISABLE_PREZ = Boolean.getBoolean("iridis.noPreZ");
    // Use MTLMathModeFast on Apple Silicon for FMA fusion & fast hardware transcendentals (pow/exp/sin/cos)
    // across volumetric clouds, atmospheric scattering, SSR, and bloom. Escape hatch: -Diridis.safeMath=true.
    private static final int SHADER_MATH_MODE = Boolean.getBoolean("iridis.safeMath")
        ? MetalConst.MATH_RELAXED
        : MetalConst.MATH_FAST;

    private final MetalDevice device;
    private final ShaderPack pack;
    private final ShaderProperties activeProperties;
    private final String dimension;
    private final ShaderPackCompiler.CompilationReport report;
    private final PackRenderTargets targets;
    private final FrameUniforms uniforms = new FrameUniforms();
    private final CustomUniformEngine customUniformEngine;
    private final MetalSampler linearClampMipSampler;
    private final MetalSampler linearClampNoMipSampler;
    private final MetalSampler nearestClampSampler;
    private final MetalSampler nearestRepeatSampler;
    private final MetalSampler atlasSampler;
    private final MetalSampler linearRepeatSampler;
    private final MetalSampler shadowCompareSampler;
    private IridisRtRenderer rtRenderer;

    private TerrainPass shadowPass;
    private TerrainPass terrainSolidPass;
    private TerrainPass terrainCutoutPass;
    private TerrainPass terrainWaterPass;
    private FullscreenPass skyBasicPass;
    private FullscreenPass skyTexturedPass;
    private MetalRenderPipeline skyBasicInTerrainPso;
    private MetalRenderPipeline skyTexturedInTerrainPso;
    private GenericPass shadowEntitiesPass;
    private final Map<String, GenericPass> genericPasses = new HashMap<>();

    private boolean pendingCompositeFrame;
    private boolean pendingFullGbufferMode;
    private TerrainDrawFrame pendingTerrain;
    private int pendingWorkW;
    private int pendingWorkH;
    private int lastFullW;
    private int lastFullH;
    private float pendingScale = 1.0f;
    private boolean pendingTemporalMetalFx;
    private boolean pendingFrameGen;
    private boolean packSelfJitters;
    private boolean hasTemporalHistory;
    private boolean hasFgMotionHistory;
    private int lastTemporalInW, lastTemporalInH, lastTemporalOutW, lastTemporalOutH;
    private long gpuCompileElapsedMs;
    private String lastLoggedMetalFxKey = "";
    private String activeMetalFxLabel = "Native";
    private MetalRenderPipeline motionVectorPipeline;
    private final Matrix4f tmpMvCurrToWorld = new Matrix4f();
    private final Matrix4f tmpMvPrevWorldToClip = new Matrix4f();
    private final Matrix4f tmpMvSkyReproj = new Matrix4f();
    private final Matrix4f tmpMvRotA = new Matrix4f();
    private final Matrix4f tmpMvRotB = new Matrix4f();

    private final List<FullscreenPass> preparePasses = new ArrayList<>();
    private final List<FullscreenPass> deferredPasses = new ArrayList<>();
    private final List<FullscreenPass> compositePasses = new ArrayList<>();
    private final List<ComputePass> computePasses = new ArrayList<>();
    private final Set<Integer> referencedColortex = new HashSet<>();
    private final Set<Integer> requiredFrameStartClears = new HashSet<>();
    private final Set<Long> scratchForbiddenReads = new HashSet<>(16);
    private final long[] scratchColorHandles = new long[8];
    private final int[] scratchColorMips = new int[8];
    private final int[] scratchColorLoads = new int[8];
    private final float[] scratchClearRgba = new float[32];
    private final int[] scratchTexStages = new int[64];
    private final int[] scratchTexSlots = new int[64];
    private final long[] scratchTexHandles = new long[64];
    private final int[] scratchSmpStages = new int[16];
    private final int[] scratchSmpSlots = new int[16];
    private final long[] scratchSmpHandles = new long[16];
    private final Matrix4f tmpEntityMv = new Matrix4f();
    private final Matrix4f tmpShadowWorldRel = new Matrix4f();
    private final Matrix4f tmpShadowMv = new Matrix4f();
    private final Matrix4f tmpCullWorldRel = new Matrix4f();
    private final Matrix4f tmpSkySunMat = new Matrix4f();
    private final Matrix4f tmpSkyMoonMat = new Matrix4f();
    private final List<GeometryDrawCapture.CapturedDraw> scratchCasters = new ArrayList<>(64);
    private final Map<Integer, MetalRenderPipeline> copyPipelines = new HashMap<>();
    private final Map<Integer, MetalRenderPipeline> copyFlipPipelines = new HashMap<>();
    private final Map<Integer, MetalRenderPipeline> depthCopyPipelines = new HashMap<>();
    private final Map<Integer, MetalRenderPipeline> depthCopyFlipPipelines = new HashMap<>();
    private final Map<Integer, MetalRenderPipeline> depthCopyReversedPipelines = new HashMap<>();
    private final Map<Integer, MetalRenderPipeline> normalSeedPipelines = new HashMap<>();
    private final Map<Long, MetalRenderPipeline> entityOverlayPipelines = new HashMap<>();
    private FullscreenPass finalPass;

    private float sunPathRotation;
    private float shadowDistance = 128.0F;
    private float shadowDistanceRenderMul = -1.0F;
    private float entityShadowDistanceMul = 1.0F;
    private float shadowIntervalSize = 2.0F;
    private int shadowSolidCullMode = MetalConst.CULL_BACK;
    private boolean shadowPlayerEnabled = true;
    private boolean shadowEntitiesEnabled = true;
    private boolean shadowBlockEntitiesEnabled = true;
    private boolean shadowHasTranslucentThisFrame;
    private boolean opaqueDepthCapturedThisFrame;
    private int phaseWrittenColortexMask;
    private boolean setupExecuted;
    private boolean loggedMetalFxStatus;
    private volatile boolean renderingShadowPass;
    private volatile boolean failed;

    // Lightweight per-phase CPU & Apple Silicon hardware GPU profiler (-Diridis.profile=true)
    private long profWindowStartNs = 0L;
    private int profFrames = 0;
    private long profShadowCpuNs, profTerrainCpuNs, profEntitiesCpuNs, profDeferredCpuNs, profWaterCpuNs, profHandCpuNs, profCompositeCpuNs;
    private long profGpuSumNs;
    private int profRenderPasses, profMipGens, profTextureCopies;
    private int profShadowBatches, profShadowSections, profPlayerDraws;
    private int gpuStageSampleCounter;
    private boolean sampleGpuStagesThisFrame;
    private double gpuStageShadowMs, gpuStageTerrainMs, gpuStageDeferredMs, gpuStageWaterMs, gpuStageCompMs, gpuStageFxMs;

    private ShaderPackPipeline(
        MetalDevice device,
        ShaderPack pack,
        ShaderProperties activeProperties,
        String dimension,
        ShaderPackCompiler.CompilationReport report,
        PackRenderTargets targets
    ) {
        this.device = device;
        this.pack = pack;
        this.activeProperties = activeProperties;
        this.dimension = dimension;
        this.report = report;
        this.targets = targets;
        this.customUniformEngine = CustomUniformEngine.compile(activeProperties);
        this.linearClampMipSampler = device.createMipSampler(
            AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
            FilterMode.LINEAR, FilterMode.LINEAR, MetalConst.MIP_LINEAR, 1, OptionalDouble.empty()
        );
        this.linearClampNoMipSampler = device.createMipSampler(
            AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
            FilterMode.LINEAR, FilterMode.LINEAR, MetalConst.MIP_NONE, 1, OptionalDouble.of(0.0)
        );
        this.nearestClampSampler = device.createMipSampler(
            AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
            FilterMode.NEAREST, FilterMode.NEAREST, MetalConst.MIP_NONE, 1, OptionalDouble.of(0.0)
        );
        this.nearestRepeatSampler = device.createMipSampler(
            AddressMode.REPEAT, AddressMode.REPEAT,
            FilterMode.NEAREST, FilterMode.NEAREST, MetalConst.MIP_NONE, 1, OptionalDouble.of(0.0)
        );
        // Exact Minecraft block/water atlas filtering: GL_NEAREST_MIPMAP_LINEAR (sharp pixels, smooth mip transitions).
        this.atlasSampler = device.createMipSampler(
            AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
            FilterMode.NEAREST, FilterMode.NEAREST, MetalConst.MIP_LINEAR, 1, OptionalDouble.empty()
        );
        this.linearRepeatSampler = device.createMipSampler(
            AddressMode.REPEAT, AddressMode.REPEAT,
            FilterMode.LINEAR, FilterMode.LINEAR, MetalConst.MIP_NONE, 1, OptionalDouble.of(0.0)
        );
        this.shadowCompareSampler = device.createComparisonSampler(
            AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, MetalConst.COMPARE_LEQUAL
        );
    }

    public static ShaderPackPipeline build(
        MetalDevice device,
        ShaderPack pack,
        String dimension,
        Map<String, String> optionMacros,
        int initialWidth,
        int initialHeight
    ) {
        if (BuiltInShaderPacks.isRtPack(pack)) {
            ShaderProperties activeProps = pack.evaluateProperties(optionMacros);
            PackRenderTargets rtDummyTargets = new PackRenderTargets(
                device, Map.of(), Map.of(), Map.of(), Map.of(), 16, 16
            );
            ShaderPackCompiler.CompilationReport emptyReport = new ShaderPackCompiler.CompilationReport(
                pack.name(), dimension, Map.of(), Map.of(), 0L, List.of()
            );
            ShaderPackPipeline pipe = new ShaderPackPipeline(
                device, pack, activeProps, dimension, emptyReport, rtDummyTargets
            );
            long tStart = System.nanoTime();
            pipe.rtRenderer = new IridisRtRenderer(device, pack, optionMacros, dimension);
            pipe.gpuCompileElapsedMs = (System.nanoTime() - tStart) / 1_000_000L;
            pipe.sunPathRotation = -28.0f;
            pipe.activeMetalFxLabel = pipe.rtRenderer.activeStatusLabel();
            return pipe;
        }

        ShaderPackCompiler.CompilationReport report = ShaderPackCompiler.compileDimension(pack, dimension, optionMacros, true);

        Map<Integer, Integer> formats = new LinkedHashMap<>();
        Map<Integer, Boolean> clears = new LinkedHashMap<>();
        Map<Integer, float[]> clearColors = new LinkedHashMap<>();
        Map<Integer, Boolean> mipmaps = new LinkedHashMap<>();
        int shadowRes = 1024;
        int noiseRes = 256;
        float sunRot = 0f;
        float shadowDist = 128.0f;
        float shadowDistRenderMul = -1.0f;
        float entityShadowDistMul = 1.0f;
        float shadowInterval = 2.0f;

        // Evaluate shaders.properties with active pack options so conditional formats & custom textures match.
        ShaderProperties activeProps = pack.evaluateProperties(optionMacros);
        for (var e : activeProps.rawProperties().entrySet()) {
            String k = e.getKey();
            if (k.startsWith("format.")) {
                int idx = ShaderDirectives.parseColortexIndex(k.substring("format.".length()));
                if (idx >= 0) formats.put(idx, ShaderDirectives.parseOptiFineFormat(e.getValue()));
            }
        }

        // First apply global buffer directives from conditionally disabled dimension shaders
        // (e.g. Bliss/Chocapic13 composite5.fsh declaring colortex0..15Format & Clear even when TAA_UPSCALING is off).
        for (ShaderDirectives d : report.disabledProgramDirectives()) {
            formats.putAll(d.bufferFormats());
            clears.putAll(d.bufferClears());
            clearColors.putAll(d.bufferClearColors());
            mipmaps.putAll(d.bufferMipmaps());
            if (d.shadowMapResolution() != 1024) shadowRes = d.shadowMapResolution();
            if (d.noiseTextureResolution() != 256) noiseRes = d.noiseTextureResolution();
            if (d.sunPathRotation() != 0f) sunRot = d.sunPathRotation();
            if (d.shadowDistance() != 128.0f) shadowDist = d.shadowDistance();
            if (d.shadowDistanceRenderMul() > 0.0f) shadowDistRenderMul = d.shadowDistanceRenderMul();
            if (d.hasEntityShadowDistanceMul()) entityShadowDistMul = d.entityShadowDistanceMul();
            if (d.hasShadowIntervalSize()) shadowInterval = d.shadowIntervalSize();
        }

        int colortexStorageMask = 0;
        for (var prog : report.programs().values()) {
            for (var sb : prog.samplers()) {
                if (sb.isImage()) {
                    int cIdx = ShaderDirectives.parseColortexIndex(sb.name());
                    if (cIdx >= 0 && cIdx < PackRenderTargets.MAX_COLOR_TARGETS) {
                        colortexStorageMask |= (1 << cIdx);
                    }
                }
            }
            ShaderDirectives d = prog.directives();
            formats.putAll(d.bufferFormats());
            clears.putAll(d.bufferClears());
            clearColors.putAll(d.bufferClearColors());
            mipmaps.putAll(d.bufferMipmaps());
            if (d.shadowMapResolution() != 1024) shadowRes = d.shadowMapResolution();
            if (d.noiseTextureResolution() != 256) noiseRes = d.noiseTextureResolution();
            if (d.sunPathRotation() != 0f) sunRot = d.sunPathRotation();
            if (d.shadowDistance() != 128.0f) shadowDist = d.shadowDistance();
            if (d.shadowDistanceRenderMul() > 0.0f) shadowDistRenderMul = d.shadowDistanceRenderMul();
            if (d.hasEntityShadowDistanceMul()) entityShadowDistMul = d.entityShadowDistanceMul();
            if (d.hasShadowIntervalSize()) shadowInterval = d.shadowIntervalSize();
        }

        PackRenderTargets targets = new PackRenderTargets(
            device, formats, clears, clearColors, mipmaps, shadowRes, noiseRes
        );
        // Preserve Apple Silicon hardware lossless framebuffer compression (DCC) on every
        // colortex target not explicitly bound as a colorimg* storage image!
        targets.setStorageUsageMask(colortexStorageMask);
        targets.ensureSize(initialWidth, initialHeight);
        targets.loadCustomTextures(pack, activeProps);
        targets.allocateCustomImagesAndBuffers(activeProps);

        ShaderPackPipeline pipeline = new ShaderPackPipeline(device, pack, activeProps, dimension, report, targets);
        pipeline.sunPathRotation = sunRot;
        pipeline.shadowDistance = shadowDist;
        pipeline.shadowDistanceRenderMul = shadowDistRenderMul;
        pipeline.entityShadowDistanceMul = entityShadowDistMul;
        pipeline.shadowIntervalSize = shadowInterval;
        pipeline.shadowSolidCullMode = activeProps.shadowSolidCullMode();
        pipeline.shadowPlayerEnabled = activeProps.shadowPlayerEnabled();
        pipeline.shadowEntitiesEnabled = activeProps.shadowEntitiesEnabled();
        pipeline.shadowBlockEntitiesEnabled = activeProps.shadowBlockEntitiesEnabled();
        pipeline.compileMetalStates();
        LOGGER.info(
            "Compiled shaderpack '{}' ({}) in {} ms (GLSL->MSL={} ms, Metal PSO={} ms): {} programs ready ({} compute, {} customImages, {} SSBOs), {} warnings/skipped (shadow={}px, dist={}m, interval={}m, features={})",
            pack.name(), dimension, report.elapsedMs() + pipeline.gpuCompileElapsedMs,
            report.elapsedMs(), pipeline.gpuCompileElapsedMs, report.programs().size(),
            pipeline.computePasses.size(), targets.customImageCount(), targets.ssboCount(),
            report.failures().size(), shadowRes, shadowDist, shadowInterval,
            activeProps.enabledIrisFeatures()
        );
        if (!report.failures().isEmpty()) {
            int shown = 0;
            for (var f : report.failures().entrySet()) {
                if (shown++ >= 8) {
                    LOGGER.warn("  ... and {} more skipped shader stages", report.failures().size() - 8);
                    break;
                }
                String firstLine = f.getValue() != null ? f.getValue().split("\\R", 2)[0] : "unknown error";
                LOGGER.warn("  Skipped '{}': {}", f.getKey(), firstLine);
            }
        }
        return pipeline;
    }

    private void compileMetalStates() {
        long tStart = System.nanoTime();
        var programs = new ArrayList<>(report.programs().values());
        for (var prog : programs) {
            for (var sb : prog.samplers()) {
                int idx = ShaderDirectives.parseColortexIndex(sb.name());
                if (idx >= 0) referencedColortex.add(idx);
            }
            for (int db : prog.drawBuffers()) {
                if (db >= 0) referencedColortex.add(db);
            }
        }

        Map<String, TerrainPass> compiledTerrain = new ConcurrentHashMap<>();
        List<FullscreenPass> prep = Collections.synchronizedList(new ArrayList<>());
        List<FullscreenPass> def = Collections.synchronizedList(new ArrayList<>());
        List<FullscreenPass> comp = Collections.synchronizedList(new ArrayList<>());
        List<ComputePass> comps = Collections.synchronizedList(new ArrayList<>());
        Map<String, GenericPass> generics = new ConcurrentHashMap<>();
        AtomicReference<FullscreenPass> skyBasicRef = new AtomicReference<>();
        AtomicReference<FullscreenPass> skyTexturedRef = new AtomicReference<>();
        AtomicReference<FullscreenPass> finalRef = new AtomicReference<>();
        AtomicReference<GenericPass> shadowEntRef = new AtomicReference<>();

        int workers = Math.max(1, Math.min(Runtime.getRuntime().availableProcessors(), programs.size()));
        if (workers <= 1) {
            for (var prog : programs) {
                compileSingleProgram(prog, compiledTerrain, prep, def, comp, comps, generics,
                    skyBasicRef, skyTexturedRef, finalRef, shadowEntRef);
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(workers, r -> {
                Thread t = new Thread(r, "iridis-pso-compiler");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Future<?>> futures = new ArrayList<>(programs.size());
                for (var prog : programs) {
                    futures.add(pool.submit(() -> compileSingleProgram(
                        prog, compiledTerrain, prep, def, comp, comps, generics,
                        skyBasicRef, skyTexturedRef, finalRef, shadowEntRef
                    )));
                }
                for (Future<?> f : futures) {
                    try {
                        f.get();
                    } catch (Throwable t) {
                        LOGGER.warn("Parallel Metal PSO compile task interrupted: {}", t.getMessage());
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        this.skyBasicPass = skyBasicRef.get();
        this.skyTexturedPass = skyTexturedRef.get();
        this.finalPass = finalRef.get();
        this.shadowEntitiesPass = shadowEntRef.get();
        this.preparePasses.addAll(prep);
        this.deferredPasses.addAll(def);
        this.compositePasses.addAll(comp);
        this.computePasses.addAll(comps);
        this.genericPasses.putAll(generics);

        // Resolve terrain & shadow pass inheritance chains cleanly.
        this.shadowPass = compiledTerrain.get(ShaderStage.SHADOW);
        TerrainPass baseTerrain = compiledTerrain.get(ShaderStage.GBUFFERS_TERRAIN);
        this.terrainSolidPass = compiledTerrain.getOrDefault(ShaderStage.GBUFFERS_TERRAIN_SOLID, baseTerrain);
        this.terrainCutoutPass = compiledTerrain.getOrDefault(ShaderStage.GBUFFERS_TERRAIN_CUTOUT, baseTerrain);
        this.terrainWaterPass = compiledTerrain.getOrDefault(ShaderStage.GBUFFERS_WATER, baseTerrain);
        // Detect if the shaderpack applies its own vertex-stage TAA jitter (e.g. Complementary/Solas framemod8)
        // so Iridis only injects Halton(2,3) projection jitter when the pack does not self-jitter.
        this.packSelfJitters = this.terrainSolidPass != null
            && this.terrainSolidPass.compiled().uniformLayout().fields().containsKey("framemod8");

        Comparator<FullscreenPass> fsCmp = Comparator.comparingInt(FullscreenPass::orderIndex)
            .thenComparing(FullscreenPass::name);
        preparePasses.sort(fsCmp);
        deferredPasses.sort(fsCmp);
        compositePasses.sort(fsCmp);
        computePasses.sort(Comparator.comparingInt(ComputePass::orderIndex).thenComparing(ComputePass::name));
        compileInTerrainSkyPipelines();
        computeRequiredFrameStartClears();
        this.gpuCompileElapsedMs = (System.nanoTime() - tStart) / 1_000_000L;
        // Persist newly compiled Apple Silicon pipeline binaries asynchronously to disk.
        device.saveBinaryArchiveAsync();
    }

    private void compileSingleProgram(
        ShaderPackCompiler.CompiledProgram prog,
        Map<String, TerrainPass> compiledTerrain,
        List<FullscreenPass> prep,
        List<FullscreenPass> def,
        List<FullscreenPass> comp,
        List<ComputePass> comps,
        Map<String, GenericPass> generics,
        AtomicReference<FullscreenPass> skyBasicRef,
        AtomicReference<FullscreenPass> skyTexturedRef,
        AtomicReference<FullscreenPass> finalRef,
        AtomicReference<GenericPass> shadowEntRef
    ) {
        try {
            if (prog.compute()) {
                MetalComputePipeline mcp = MetalComputePipeline.compileMsl(
                    device,
                    "iridis:" + prog.name(),
                    prog.computeMsl().mslSource(),
                    prog.computeMsl().entryPoint(),
                    SHADER_MATH_MODE,
                    prog.directives().localSizeX(),
                    prog.directives().localSizeY(),
                    prog.directives().localSizeZ()
                );
                Set<Integer> reqMips = extractRequestedMipmaps(prog.directives());
                comps.add(new ComputePass(
                    prog.name(), prog.phase(), Math.max(0, ShaderStage.passIndex(prog.name())), prog, mcp,
                    reqMips, resolveProgramSamplers(prog, reqMips)
                ));
            } else if (ShaderStage.isFullscreenPass(prog.name()) || ShaderStage.GBUFFERS_SKYBASIC.equals(prog.name())) {
                int[] drawBufs = prog.phase() == ShaderStage.Phase.FINAL ? new int[] { 0 } : prog.drawBuffers();
                int[] colorFmts = new int[Math.min(8, Math.max(1, drawBufs.length))];
                for (int i = 0; i < colorFmts.length; i++) {
                    int targetIdx = i < drawBufs.length && drawBufs[i] >= 0 ? drawBufs[i] : 0;
                    colorFmts[i] = prog.phase() == ShaderStage.Phase.FINAL
                        ? MetalConst.FMT_RGBA8_UNORM
                        : targets.formatOf(targetIdx);
                }
                MetalRenderPipeline mrp = MetalRenderPipeline.compileFromMsl(
                    device,
                    "iridis:" + prog.name(),
                    prog.vertexMsl().mslSource(),
                    prog.vertexMsl().entryPoint(),
                    prog.fragmentMsl().mslSource(),
                    prog.fragmentMsl().entryPoint(),
                    colorFmts,
                    MetalConst.FMT_INVALID,
                    false,
                    MetalConst.COMPARE_ALWAYS,
                    MetalConst.CULL_NONE,
                    SHADER_MATH_MODE
                );
                float[] vpScale = activeProperties != null ? activeProperties.passViewportScale(prog.name()) : new float[] { 1.0f, 1.0f };
                boolean passHasDiscard = prog.fragmentMsl() != null
                    && prog.fragmentMsl().mslSource().contains("discard_fragment");
                Set<Integer> reqMips = extractRequestedMipmaps(prog.directives());
                FullscreenPass pass = new FullscreenPass(
                    prog.name(), Math.max(0, ShaderStage.passIndex(prog.name())), prog, mrp,
                    vpScale[0], vpScale[1], reqMips, passHasDiscard,
                    hasVertexGpuReads(prog), resolveProgramSamplers(prog, reqMips)
                );
                if (ShaderStage.GBUFFERS_SKYBASIC.equals(prog.name())) {
                    skyBasicRef.set(pass);
                } else {
                    switch (prog.phase()) {
                        case PREPARE -> prep.add(pass);
                        case DEFERRED -> def.add(pass);
                        case COMPOSITE -> comp.add(pass);
                        case FINAL -> finalRef.set(pass);
                        default -> {}
                    }
                }
            } else if (ShaderStage.isTerrainIndirectProgram(prog.name())) {
                boolean isShadow = prog.phase() == ShaderStage.Phase.SHADOW;
                boolean isWater = ShaderStage.GBUFFERS_WATER.equals(prog.name());
                int[] drawBufs = prog.drawBuffers();
                int[] colorFmts;
                if (isShadow) {
                    int cnt = Math.min(2, Math.max(1, drawBufs != null ? drawBufs.length : 1));
                    colorFmts = new int[cnt];
                    java.util.Arrays.fill(colorFmts, MetalConst.FMT_RGBA8_UNORM);
                } else {
                    int cnt = Math.min(8, Math.max(1, drawBufs != null ? drawBufs.length : 1));
                    colorFmts = new int[cnt];
                    for (int i = 0; i < cnt; i++) {
                        int targetIdx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
                        colorFmts[i] = targets.formatOf(targetIdx);
                    }
                }
                int defaultBlend = isWater ? MetalRenderPipeline.BLEND_ALPHA : MetalRenderPipeline.BLEND_NONE;
                int[] blendSpecs = (!isShadow && activeProperties != null)
                    ? activeProperties.resolvePerAttachmentBlend(prog.name(), drawBufs, defaultBlend)
                    : null;
                MetalRenderPipeline mrp = blendSpecs != null
                    ? MetalRenderPipeline.compileFromMslWithPerAttachmentBlend(
                        device,
                        "iridis:" + prog.name(),
                        prog.vertexMsl().mslSource(),
                        prog.vertexMsl().entryPoint(),
                        prog.fragmentMsl().mslSource(),
                        prog.fragmentMsl().entryPoint(),
                        colorFmts,
                        blendSpecs,
                        MetalConst.FMT_DEPTH32_FLOAT,
                        true,
                        MetalConst.COMPARE_LEQUAL,
                        isShadow || isWater ? MetalConst.CULL_NONE : MetalConst.CULL_BACK,
                        TERRAIN_INSTANCED_VBS,
                        TERRAIN_INSTANCED_VAS,
                        SHADER_MATH_MODE
                    )
                    : MetalRenderPipeline.compileFromMslWithLayout(
                        device,
                        "iridis:" + prog.name(),
                        prog.vertexMsl().mslSource(),
                        prog.vertexMsl().entryPoint(),
                        prog.fragmentMsl().mslSource(),
                        prog.fragmentMsl().entryPoint(),
                        colorFmts,
                        defaultBlend,
                        MetalConst.FMT_DEPTH32_FLOAT,
                        true,
                        MetalConst.COMPARE_LEQUAL,
                        isShadow || isWater ? MetalConst.CULL_NONE : MetalConst.CULL_BACK,
                        TERRAIN_INSTANCED_VBS,
                        TERRAIN_INSTANCED_VAS,
                        SHADER_MATH_MODE
                    );
                // Apple Silicon Hardware HSR variant: strips discard_fragment() for opaque SOLID
                // terrain and SOLID shadow casters so Apple TBDR HSR skips occluded fragment shading.
                MetalRenderPipeline noDiscardPso = null;
                if (!DISABLE_PREZ && !isWater) {
                    String fragSrc = prog.fragmentMsl().mslSource();
                    String vertSrc = prog.vertexMsl().mslSource();
                    if (!fragSrc.contains("[[depth(") && fragSrc.contains("discard_fragment();")) {
                        try {
                            String cleanFrag = fragSrc.replace("discard_fragment();", ";");
                            noDiscardPso = blendSpecs != null
                                ? MetalRenderPipeline.compileFromMslWithPerAttachmentBlend(
                                    device, "iridis:" + prog.name() + "_hsr",
                                    vertSrc, prog.vertexMsl().entryPoint(),
                                    cleanFrag, prog.fragmentMsl().entryPoint(),
                                    colorFmts, blendSpecs, MetalConst.FMT_DEPTH32_FLOAT,
                                    true, MetalConst.COMPARE_LEQUAL, isShadow ? shadowSolidCullMode : MetalConst.CULL_BACK,
                                    TERRAIN_INSTANCED_VBS, TERRAIN_INSTANCED_VAS, SHADER_MATH_MODE
                                )
                                : MetalRenderPipeline.compileFromMslWithLayout(
                                    device, "iridis:" + prog.name() + "_hsr",
                                    vertSrc, prog.vertexMsl().entryPoint(),
                                    cleanFrag, prog.fragmentMsl().entryPoint(),
                                    colorFmts, defaultBlend, MetalConst.FMT_DEPTH32_FLOAT,
                                    true, MetalConst.COMPARE_LEQUAL, isShadow ? shadowSolidCullMode : MetalConst.CULL_BACK,
                                    TERRAIN_INSTANCED_VBS, TERRAIN_INSTANCED_VAS, SHADER_MATH_MODE
                                );
                        } catch (Throwable t) {
                            LOGGER.warn("Could not compile HSR variant for '{}'; falling back safely: {}", prog.name(), t.getMessage());
                            if (noDiscardPso != null) { noDiscardPso.close(); noDiscardPso = null; }
                        }
                    }
                }
                Set<Integer> reqMips = extractRequestedMipmaps(prog.directives());
                compiledTerrain.put(prog.name(), new TerrainPass(
                    prog.name(), prog, mrp, noDiscardPso, isShadow,
                    computeSelfReadSlots(prog, isShadow, targets),
                    reqMips, resolveProgramSamplers(prog, reqMips)
                ));
            } else if (ShaderStage.GBUFFERS_SKYTEXTURED.equals(prog.name())) {
                int[] drawBufs = prog.drawBuffers();
                int cnt = Math.min(8, Math.max(1, drawBufs != null ? drawBufs.length : 1));
                int[] colorFmts = new int[cnt];
                for (int i = 0; i < cnt; i++) {
                    int targetIdx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
                    colorFmts[i] = targets.formatOf(targetIdx);
                }
                MetalRenderPipeline mrp = MetalRenderPipeline.compileFromMslWithLayout(
                    device,
                    "iridis:" + prog.name(),
                    prog.vertexMsl().mslSource(),
                    prog.vertexMsl().entryPoint(),
                    prog.fragmentMsl().mslSource(),
                    prog.fragmentMsl().entryPoint(),
                    colorFmts,
                    MetalRenderPipeline.BLEND_ADDITIVE,
                    MetalConst.FMT_INVALID,
                    false,
                    MetalConst.COMPARE_ALWAYS,
                    MetalConst.CULL_NONE,
                    SKY_TEXTURED_VBS,
                    SKY_TEXTURED_VAS,
                    SHADER_MATH_MODE
                );
                Set<Integer> reqMips = extractRequestedMipmaps(prog.directives());
                skyTexturedRef.set(new FullscreenPass(
                    prog.name(), 0, prog, mrp, 1.0f, 1.0f, reqMips, false,
                    hasVertexGpuReads(prog), resolveProgramSamplers(prog, reqMips)
                ));
            } else if (prog.vertexMsl() != null && prog.fragmentMsl() != null
                && !ShaderStage.GBUFFERS_CLOUDS.equals(prog.name())) {
                boolean isShadowEnt = prog.phase() == ShaderStage.Phase.SHADOW;
                int[] drawBufs = prog.drawBuffers();
                int[] colorFmts;
                if (isShadowEnt) {
                    int cnt = Math.min(2, Math.max(1, drawBufs != null ? drawBufs.length : 1));
                    colorFmts = new int[cnt];
                    java.util.Arrays.fill(colorFmts, MetalConst.FMT_RGBA8_UNORM);
                } else {
                    int cnt = Math.min(8, Math.max(1, drawBufs != null ? drawBufs.length : 1));
                    colorFmts = new int[cnt];
                    for (int i = 0; i < cnt; i++) {
                        int targetIdx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
                        colorFmts[i] = targets.formatOf(targetIdx);
                    }
                }
                Set<Integer> reqMips = extractRequestedMipmaps(prog.directives());
                GenericPass gp = new GenericPass(
                    prog.name(), prog, activeProperties, colorFmts, isShadowEnt, targets,
                    resolveProgramSamplers(prog, reqMips)
                );
                // Pre-warm opaque PSO for core stages so first-frame draws have zero stutter.
                if (ShaderStage.GBUFFERS_HAND.equals(prog.name())
                    || ShaderStage.GBUFFERS_ENTITIES.equals(prog.name())
                    || ShaderStage.GBUFFERS_BLOCK.equals(prog.name())
                    || ShaderStage.GBUFFERS_TEXTURED.equals(prog.name())
                    || ShaderStage.SHADOW_ENTITIES.equals(prog.name())) {
                    gp.psoFor(device, MetalRenderPipeline.BLEND_NONE);
                }
                generics.put(prog.name(), gp);
                if (ShaderStage.SHADOW_ENTITIES.equals(prog.name())) {
                    shadowEntRef.set(gp);
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Skipping GPU pipeline state for '{}': {}", prog.name(), t.getMessage());
        }
    }

    /**
     * Compiles Early-Z {@code COMPARE_EQUAL} ({@code z = 1.0}) companions for {@code gbuffers_skybasic}
     * and {@code gbuffers_skytextured} matching {@code terrainSolidPass}'s MRT attachment layout
     * (colorWriteMask=NONE on non-colortex0 slots). Running sky AFTER opaque terrain inside the exact
     * same Apple Silicon TBDR pass eliminates 2 render passes, skips {@code colortex0} RAM reload, and
     * rejects ~85% of sky fragments in hardware Early-Z!
     */
    private void compileInTerrainSkyPipelines() {
        if (terrainSolidPass == null || terrainSolidPass != terrainCutoutPass || skyBasicPass == null) {
            return;
        }
        int[] tBufs = terrainSolidPass.compiled().drawBuffers();
        if (tBufs == null || tBufs.length == 0 || tBufs[0] != 0) return;
        int[] sbBufs = skyBasicPass.compiled().drawBuffers();
        if (sbBufs == null || sbBufs.length != 1 || sbBufs[0] != 0) return;
        if (skyBasicPass.scaleX() < 0.999f || skyBasicPass.scaleY() < 0.999f || !skyBasicPass.requestedMipmaps().isEmpty()) {
            return;
        }
        int tCount = Math.min(8, tBufs.length);
        int[] tColorFmts = new int[tCount];
        for (int i = 0; i < tCount; i++) {
            int targetIdx = tBufs[i] >= 0 ? tBufs[i] : 0;
            tColorFmts[i] = targets.formatOf(targetIdx);
        }
        try {
            int[] skyBasicBlend = new int[tCount * 5];
            // Slot 0: write colortex0 unblended; Slots 1..N-1: writeMask=NONE (-1) so terrain MRTs stay intact.
            for (int i = 1; i < tCount; i++) skyBasicBlend[i * 5] = -1;
            var sbComp = skyBasicPass.compiled();
            this.skyBasicInTerrainPso = MetalRenderPipeline.compileFromMslWithPerAttachmentBlend(
                device, "iridis:gbuffers_skybasic_in_terrain",
                sbComp.vertexMsl().mslSource(), sbComp.vertexMsl().entryPoint(),
                sbComp.fragmentMsl().mslSource(), sbComp.fragmentMsl().entryPoint(),
                tColorFmts, skyBasicBlend, MetalConst.FMT_DEPTH32_FLOAT,
                false, MetalConst.COMPARE_EQUAL, MetalConst.CULL_NONE,
                null, null, SHADER_MATH_MODE
            );

            if (skyTexturedPass != null) {
                int[] stBufs = skyTexturedPass.compiled().drawBuffers();
                if (stBufs != null && stBufs.length == 1 && stBufs[0] == 0) {
                    int[] skyTexBlend = new int[tCount * 5];
                    skyTexBlend[0] = 1;
                    skyTexBlend[1] = MetalConst.BLEND_SRC_ALPHA;
                    skyTexBlend[2] = MetalConst.BLEND_ONE;
                    skyTexBlend[3] = MetalConst.BLEND_ZERO;
                    skyTexBlend[4] = MetalConst.BLEND_ONE;
                    for (int i = 1; i < tCount; i++) skyTexBlend[i * 5] = -1;
                    var stComp = skyTexturedPass.compiled();
                    this.skyTexturedInTerrainPso = MetalRenderPipeline.compileFromMslWithPerAttachmentBlend(
                        device, "iridis:gbuffers_skytextured_in_terrain",
                        stComp.vertexMsl().mslSource(), stComp.vertexMsl().entryPoint(),
                        stComp.fragmentMsl().mslSource(), stComp.fragmentMsl().entryPoint(),
                        tColorFmts, skyTexBlend, MetalConst.FMT_DEPTH32_FLOAT,
                        false, MetalConst.COMPARE_EQUAL, MetalConst.CULL_NONE,
                        SKY_TEXTURED_VBS, SKY_TEXTURED_VAS, SHADER_MATH_MODE
                    );
                }
            }
        } catch (Throwable t) {
            LOGGER.warn("Could not compile in-terrain TBDR sky PSO; falling back to standalone sky pass: {}", t.getMessage());
            if (skyTexturedInTerrainPso != null) { skyTexturedInTerrainPso.close(); skyTexturedInTerrainPso = null; }
            if (skyBasicInTerrainPso != null) { skyBasicInTerrainPso.close(); skyBasicInTerrainPso = null; }
        }
    }

    /**
     * Static dataflow pass determining which {@code colortex} buffers genuinely need a frame-start
     * clear: skips clearing any buffer that is never touched by G-buffer/compute/scaled passes and
     * is completely overwritten by a full-viewport {@code LOAD_DONT_CARE} fullscreen pass before
     * any pass reads it.
     */
    private void computeRequiredFrameStartClears() {
        requiredFrameStartClears.clear();
        Set<Integer> touchedInGbufferOrCompute = new HashSet<>();
        for (var prog : report.programs().values()) {
            if (prog.phase() == ShaderStage.Phase.GBUFFERS || prog.compute()) {
                if (ShaderStage.GBUFFERS_SKYBASIC.equals(prog.name())) continue;
                for (var sb : prog.samplers()) {
                    if (targets.stageCustomTexture(prog.phase(), sb.name()) != null) continue;
                    int idx = ShaderDirectives.parseColortexIndex(sb.name());
                    if (idx >= 0) touchedInGbufferOrCompute.add(idx);
                }
                if (prog.drawBuffers() != null) {
                    for (int db : prog.drawBuffers()) {
                        if (db >= 0) touchedInGbufferOrCompute.add(db);
                    }
                }
            }
        }
        List<FullscreenPass> orderedPost = new ArrayList<>();
        orderedPost.addAll(preparePasses);
        orderedPost.addAll(deferredPasses);
        orderedPost.addAll(compositePasses);
        if (finalPass != null) orderedPost.add(finalPass);

        for (int idx : referencedColortex) {
            if (idx <= 0 || idx >= PackRenderTargets.MAX_COLOR_TARGETS) continue;
            if (!targets.shouldClear(idx)) continue;
            if (touchedInGbufferOrCompute.contains(idx)) {
                requiredFrameStartClears.add(idx);
                continue;
            }
            boolean overwrittenBeforeRead = false;
            boolean readFirst = false;
            for (FullscreenPass fp : orderedPost) {
                var compiled = fp.compiled();
                for (var sb : compiled.samplers()) {
                    if (targets.stageCustomTexture(compiled.phase(), sb.name()) != null) continue;
                    if (ShaderDirectives.parseColortexIndex(sb.name()) == idx) {
                        readFirst = true;
                        break;
                    }
                }
                if (readFirst) break;
                if (fp.scaleX() >= 0.999f && fp.scaleY() >= 0.999f && compiled.drawBuffers() != null) {
                    for (int db : compiled.drawBuffers()) {
                        if (db == idx) {
                            overwrittenBeforeRead = true;
                            break;
                        }
                    }
                }
                if (overwrittenBeforeRead) break;
            }
            if (!overwrittenBeforeRead) {
                requiredFrameStartClears.add(idx);
            }
        }
    }

    public void beginFrame(int width, int height) {
        opaqueDepthCapturedThisFrame = false;
        pendingCompositeFrame = false;
        pendingTerrain = null;
        uniforms.beginFrame(width, height);
        targets.resetFlipsForFrame();
    }

    /** Captures opaque-only depth into {@code depthtex1} right after solid geometry finishes. */
    public void captureOpaqueDepth(MetalTexture sceneDepth, boolean reversedZDepth) {
        if (failed || sceneDepth == null) return;
        try {
            if (targets.width() <= 0 || targets.height() <= 0) {
                targets.ensureSize(sceneDepth.getWidth(0), sceneDepth.getHeight(0), sceneDepth.metalFormat());
            }
            MetalTexture d1 = targets.depthTex1();
            if (d1 != null) {
                copyDepthWithScale(device.encoder(), sceneDepth, d1, reversedZDepth, false);
                opaqueDepthCapturedThisFrame = true;
            }
        } catch (Throwable t) {
            LOGGER.warn("Failed to capture opaque depthtex1: {}", t.getMessage());
        }
    }

    /** Convenience overload assuming standard [0..1] depth (used by unit tests). */
    public void executeWorldPostChain(
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        boolean useMetalFx,
        float renderScale
    ) {
        executeWorldPostChain(sceneColor, sceneDepth, useMetalFx, renderScale, false);
    }

    /** Convenience overload without GPU terrain batches (used by post-only packs & unit tests). */
    public void executeWorldPostChain(
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        boolean useMetalFx,
        float renderScale,
        boolean reversedZDepth
    ) {
        executeWorldFrame(sceneColor, sceneDepth, null, useMetalFx, renderScale, reversedZDepth);
    }

    /**
     * Full Phase 3 native Metal shaderpack frame execution:
     * <ul>
     *   <li>When {@code terrain != null} and the pack provides {@code shadow} / {@code gbuffers_terrain} /
     *       {@code gbuffers_water}: renders the real GPU-indirect Shadow Map ({@code shadowtex0/1},
     *       {@code shadowcolor0/1}), real MRT opaque G-Buffer pass ({@code colortex0..7} + {@code depthtex0}),
     *       captures {@code depthtex1}, runs {@code prepare*} + {@code deferred*}, renders real MRT
     *       {@code gbuffers_water} over {@code depthtex1}, merges foreground mobs/chests/hand via
     *       depth-tested overlay, and executes {@code composite*} → {@code final} (+ optional MetalFX).</li>
     *   <li>For post-only packs (no {@code gbuffers_terrain}): captures {@code sceneColor}/{@code sceneDepth}
     *       into OpenGL-oriented {@code colortex0}/{@code depthtex0}, synthesizes view-space normals,
     *       and executes {@code prepare* → deferred* → composite* → final} (+ optional MetalFX).</li>
     * </ul>
     */
    public void executeWorldFrame(
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        TerrainDrawFrame terrain,
        boolean useMetalFx,
        float renderScale,
        boolean reversedZDepth
    ) {
        executeWorldPreComposite(sceneColor, sceneDepth, terrain, null, List.of(), List.of(), List.of(), useMetalFx, renderScale, reversedZDepth);
        finishWorldFrame(sceneColor);
    }

    public void executeWorldPreComposite(
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        TerrainDrawFrame terrain,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> worldTranslucentDraws,
        boolean useMetalFx,
        float renderScale,
        boolean reversedZDepth
    ) {
        executeWorldPreComposite(
            sceneColor, sceneDepth, terrain, null, worldOpaqueDraws, worldTranslucentDraws, List.of(),
            useMetalFx, renderScale, reversedZDepth
        );
    }

    /**
     * Phase A of world shaderpack execution (runs right at the end of {@code LevelRenderer.render}):
     * executes Shadow Map (360-degree terrain + entities + first-person player shadow), batched G-buffer
     * clear, {@code gbuffers_skybasic}/{@code gbuffers_skytextured}, single-pass merged opaque
     * {@code gbuffers_terrain} + {@code gbuffers_entities}/{@code gbuffers_block}/{@code gbuffers_textured},
     * captures {@code depthtex1}, runs {@code prepare*} + {@code deferred*}, and renders translucent
     * {@code gbuffers_water} + translucent entities/block-entities/particles/weather.
     * Leaves {@code colortex*} + {@code depthtex0} ready for {@link #executeHandPass} and {@link #finishWorldFrame}.
     */
    public void executeWorldPreComposite(
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        TerrainDrawFrame terrain,
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> worldTranslucentDraws,
        List<GeometryDrawCapture.CapturedDraw> playerShadowDraws,
        boolean useMetalFx,
        float renderScale,
        boolean reversedZDepth
    ) {
        executeWorldPreComposite(
            sceneColor, sceneDepth, terrain, captureVertexPool,
            worldOpaqueDraws, worldTranslucentDraws, playerShadowDraws,
            useMetalFx, false, renderScale, reversedZDepth
        );
    }

    public void executeWorldPreComposite(
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        TerrainDrawFrame terrain,
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> worldTranslucentDraws,
        List<GeometryDrawCapture.CapturedDraw> playerShadowDraws,
        boolean useMetalFx,
        boolean useTemporalMetalFx,
        float renderScale,
        boolean reversedZDepth
    ) {
        executeWorldPreComposite(
            sceneColor, sceneDepth, terrain, captureVertexPool,
            worldOpaqueDraws, worldTranslucentDraws, playerShadowDraws,
            useMetalFx, useTemporalMetalFx, false, renderScale, reversedZDepth
        );
    }

    public void executeWorldPreComposite(
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        TerrainDrawFrame terrain,
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> worldTranslucentDraws,
        List<GeometryDrawCapture.CapturedDraw> playerShadowDraws,
        boolean useMetalFx,
        boolean useTemporalMetalFx,
        boolean useFrameGen,
        float renderScale,
        boolean reversedZDepth
    ) {
        if (failed || sceneColor == null) return;
        if (rtRenderer != null) {
            try {
                rtRenderer.executePreComposite(
                    uniforms, sceneColor, terrain, terrain != null ? terrain.rtScene() : null,
                    captureVertexPool, worldOpaqueDraws, worldTranslucentDraws,
                    useMetalFx, useFrameGen, renderScale
                );
                this.activeMetalFxLabel = rtRenderer.activeStatusLabel();
            } catch (Throwable t) {
                failed = true;
                LOGGER.error("Iridis RT failed during pre-composite; disabling safely: {}", t.getMessage(), t);
            }
            return;
        }
        try {
            int fullW = sceneColor.getWidth(0);
            int fullH = sceneColor.getHeight(0);
            float scale = useMetalFx && device.supportsMetalFX() && renderScale > 0.45f && renderScale < 0.99f
                ? renderScale : 1.0f;
            this.pendingTemporalMetalFx = useMetalFx && useTemporalMetalFx && scale < 0.99f && device.supportsMetalFxTemporal();
            this.pendingFrameGen = useFrameGen && device.supportsMetalFxFrameGen();
            int workW = Math.max(16, Math.round(fullW * scale));
            int workH = Math.max(16, Math.round(fullH * scale));

            boolean fullGbufferMode = terrain != null && terrain.hasAnyBatches() && terrainSolidPass != null;
            int depthFmt = fullGbufferMode
                ? MetalConst.FMT_DEPTH32_FLOAT
                : (sceneDepth != null ? sceneDepth.metalFormat() : MetalConst.FMT_DEPTH32_FLOAT);
            targets.ensureSize(workW, workH, depthFmt);
            uniforms.viewWidth = workW;
            uniforms.viewHeight = workH;
            uniforms.aspectRatio = (float) workW / (float) workH;
            if (terrain != null && terrain.atlasWidth() > 0 && terrain.atlasHeight() > 0) {
                uniforms.atlasWidth = terrain.atlasWidth();
                uniforms.atlasHeight = terrain.atlasHeight();
            }
            if (this.pendingTemporalMetalFx && !this.packSelfJitters && fullGbufferMode) {
                int phase = (uniforms.frameCounter & 15) + 1;
                float jx = FrameUniforms.halton(phase, 2) - 0.5f;
                float jy = FrameUniforms.halton(phase, 3) - 0.5f;
                uniforms.applyTemporalSubpixelJitter(jx, jy, workW, workH);
            } else {
                uniforms.clearTemporalSubpixelJitter();
            }
            uniforms.recomputeDerivedMatrices();
            customUniformEngine.evaluateInto(uniforms);

            MetalCommandEncoder enc = device.encoder();

            // Zero-clear first-use persistent & per-frame custom storage images / SSBOs, then run
            // one-time setup*.csh (e.g. Bliss LPV block lookup table) and per-frame begin*.csh!
            targets.clearPerFrameCustomResources(enc);
            if (!setupExecuted) {
                setupExecuted = true;
                runComputePhase(enc, ShaderStage.Phase.SETUP, workW, workH, terrain);
            }
            runComputePhase(enc, ShaderStage.Phase.BEGIN, workW, workH, terrain);

            if (fullGbufferMode) {
                sampleGpuStagesThisFrame = GPU_STAGE_PROFILE && (++gpuStageSampleCounter % 180 == 90);
                if (sampleGpuStagesThisFrame) enc.waitForGpuIdle();
                long t0 = PROFILE_ENABLED ? System.nanoTime() : 0L;
                // 1. Real-time Shadow Map Pass (360-degree GPU-indirect terrain + voxel imageStore + entities + player)
                shadowHasTranslucentThisFrame = false;
                if (shadowPass != null) {
                    runTerrainShadowPass(enc, shadowPass, terrain, captureVertexPool, worldOpaqueDraws, playerShadowDraws);
                } else {
                    targets.ensureShadowCleared(enc);
                }
                // 1b. Shadow compute passes (shadowcomp*.csh: 3D colored light floodfill / LPV / ACT)
                runComputePhase(enc, ShaderStage.Phase.SHADOW_COMPUTE, workW, workH, terrain);
                if (sampleGpuStagesThisFrame) { enc.waitForGpuIdle(); gpuStageShadowMs = device.lastGpuTimeNs() / 1e6; }
                long t1 = PROFILE_ENABLED ? System.nanoTime() : 0L;

                // 2. Single batched MRT clear — defer depthtex0 & opaque-terrain color targets into
                //    runMergedOpaqueTerrainGbufferPass (MTLLoadActionClear/DontCare in TBDR tile memory = 0 RAM reads!).
                boolean canMergeTerrainClear = terrainSolidPass == terrainCutoutPass
                    && (!terrain.solidBatches().isEmpty() || !terrain.cutoutBatches().isEmpty());
                boolean hasSkyTextured = "world0".equals(dimension)
                    && skyTexturedPass != null
                    && terrain.celestials() != null && terrain.celestials().atlasTexHandle() != 0L;
                boolean mergeSkyIntoTerrain = canMergeTerrainClear
                    && skyBasicInTerrainPso != null
                    && (!hasSkyTextured || skyTexturedInTerrainPso != null);
                boolean hasStandaloneSky = !mergeSkyIntoTerrain && (skyBasicPass != null || hasSkyTextured);
                Set<Integer> terrainClearedTargets = canMergeTerrainClear
                    ? computeTerrainDeferredClearTargets(terrainSolidPass, !hasStandaloneSky)
                    : Set.of();
                clearGbufferTargetsBatched(
                    enc, workW, workH,
                    !mergeSkyIntoTerrain && (skyBasicPass == null || skyBasicPass.hasDiscard()),
                    terrainClearedTargets, !canMergeTerrainClear
                );

                // 2b/2c. Standalone sky fallback (only when pack cannot merge sky into the terrain TBDR pass)
                if (!mergeSkyIntoTerrain) {
                    if (skyBasicPass != null) {
                        uniforms.renderStage = 1; // MC_RENDER_STAGE_SKY
                        runFullscreenPass(enc, skyBasicPass, null, terrain);
                    }
                    if (hasSkyTextured) {
                        runSkyTexturedPass(enc, skyTexturedPass, terrain);
                    }
                }

                // 3. Real MRT opaque terrain pass: merges tile-memory clear + SOLID (HSR) + CUTOUT +
                //    Early-Z COMPARE_EQUAL skyBasic/skyTextured into ONE Apple Silicon TBDR encoder!
                if (terrainSolidPass == terrainCutoutPass) {
                    runMergedOpaqueTerrainGbufferPass(
                        enc, terrainSolidPass, terrain, terrain.solidBatches(), terrain.cutoutBatches(),
                        terrainClearedTargets, canMergeTerrainClear, mergeSkyIntoTerrain
                    );
                } else {
                    uniforms.renderStage = 8; // MC_RENDER_STAGE_TERRAIN_SOLID
                    runTerrainGbufferPass(enc, terrainSolidPass, terrain, terrain.solidBatches(), MetalConst.CULL_BACK);
                    uniforms.renderStage = 10; // MC_RENDER_STAGE_TERRAIN_CUTOUT
                    runTerrainGbufferPass(enc, terrainCutoutPass, terrain, terrain.cutoutBatches(), MetalConst.CULL_BACK);
                }
                long t2 = PROFILE_ENABLED ? System.nanoTime() : 0L;

                // 3b. Native MRT opaque entities, block entities, and opaque particles
                if (worldOpaqueDraws != null && !worldOpaqueDraws.isEmpty()) {
                    runGenericGeometryDraws(enc, captureVertexPool, worldOpaqueDraws, terrain, false, null, 0.0, 1.0);
                }
                long t3 = PROFILE_ENABLED ? System.nanoTime() : 0L;

                // 4. Snapshot opaque-only depth into depthtex1 BEFORE water/translucent!
                enc.copyTextureToTexture(targets.depthTex0(), targets.depthTex1(), 0, 0, 0, 0, 0, workW, workH);
                if (PROFILE_ENABLED) profTextureCopies++;
                if (sampleGpuStagesThisFrame) { enc.waitForGpuIdle(); gpuStageTerrainMs = device.lastGpuTimeNs() / 1e6; }

                // 5. Execute prepare* and deferred* (sky, clouds, shadows, SSAO, deferred lighting)
                uniforms.renderStage = 0; // MC_RENDER_STAGE_NONE
                phaseWrittenColortexMask = 0;
                runComputePhase(enc, ShaderStage.Phase.PREPARE, workW, workH, terrain);
                for (FullscreenPass pass : preparePasses) runFullscreenPass(enc, pass, null, terrain);
                phaseWrittenColortexMask = 0;
                runComputePhase(enc, ShaderStage.Phase.DEFERRED, workW, workH, terrain);
                for (FullscreenPass pass : deferredPasses) runFullscreenPass(enc, pass, null, terrain);
                phaseWrittenColortexMask = 0;
                if (sampleGpuStagesThisFrame) { enc.waitForGpuIdle(); gpuStageDeferredMs = device.lastGpuTimeNs() / 1e6; }
                long t4 = PROFILE_ENABLED ? System.nanoTime() : 0L;

                // 6. Real MRT translucent / water terrain pass (gbuffers_water over deferred sky + depthtex1)
                if (terrainWaterPass != null && !terrain.translucentBatches().isEmpty()) {
                    uniforms.renderStage = 17; // MC_RENDER_STAGE_TERRAIN_TRANSLUCENT
                    runTerrainGbufferPass(enc, terrainWaterPass, terrain, terrain.translucentBatches(), MetalConst.CULL_NONE);
                }

                // 6b. Native MRT translucent entities, block entities, particles, weather, beacon beams, outlines
                if (worldTranslucentDraws != null && !worldTranslucentDraws.isEmpty()) {
                    runGenericGeometryDraws(enc, captureVertexPool, worldTranslucentDraws, terrain, true, null, 0.0, 1.0);
                }
                uniforms.renderStage = 0;
                if (sampleGpuStagesThisFrame) { enc.waitForGpuIdle(); gpuStageWaterMs = device.lastGpuTimeNs() / 1e6; }
                long t5 = PROFILE_ENABLED ? System.nanoTime() : 0L;

                if (PROFILE_ENABLED) {
                    profShadowCpuNs += (t1 - t0);
                    profTerrainCpuNs += (t2 - t1);
                    profEntitiesCpuNs += (t3 - t2);
                    profDeferredCpuNs += (t4 - t3);
                    profWaterCpuNs += (t5 - t4);
                }
            } else {
                // Post-only pipeline (e.g. built-in "(internal) Iridis Enhanced"):
                targets.ensureShadowCleared(enc);
                MetalTexture colortex0 = targets.readColorTarget(0);
                copyColorWithConversion(enc, sceneColor, colortex0, false);
                targets.markMipmapDirty(0);
                if (sceneDepth != null) {
                    copyDepthWithScale(enc, sceneDepth, targets.depthTex0(), reversedZDepth, false);
                    if (!opaqueDepthCapturedThisFrame) {
                        copyDepthWithScale(enc, sceneDepth, targets.depthTex1(), reversedZDepth, false);
                    }
                }
                List<MetalTexture> clearTexs = new ArrayList<>();
                List<float[]> clearCols = new ArrayList<>();
                for (int idx : referencedColortex) {
                    if (idx <= 0 || idx >= PackRenderTargets.MAX_COLOR_TARGETS) continue;
                    MetalTexture tex = targets.readColorTarget(idx);
                    if (idx == 1 || idx == 2) {
                        seedViewSpaceNormals(enc, targets.depthTex0(), tex);
                        targets.markMipmapDirty(idx);
                    } else if (targets.shouldClear(idx)) {
                        clearTexs.add(tex);
                        clearCols.add(targets.clearColor(idx));
                        targets.markMipmapDirty(idx);
                    } else if (targets.needsInitialPersistentClear(idx)) {
                        float[] cc = targets.clearColor(idx);
                        clearTexs.add(tex);
                        clearCols.add(cc);
                        clearTexs.add(targets.writeColorTarget(idx));
                        clearCols.add(cc);
                        targets.markPersistentCleared(idx);
                        targets.markMipmapDirty(idx);
                    }
                }
                if (!clearTexs.isEmpty()) {
                    encodeBatchedClear(enc, clearTexs, clearCols, null, 1.0, workW, workH);
                }
                phaseWrittenColortexMask = 0;
                runComputePhase(enc, ShaderStage.Phase.PREPARE, workW, workH, terrain);
                for (FullscreenPass pass : preparePasses) runFullscreenPass(enc, pass, null, terrain);
                phaseWrittenColortexMask = 0;
                runComputePhase(enc, ShaderStage.Phase.DEFERRED, workW, workH, terrain);
                for (FullscreenPass pass : deferredPasses) runFullscreenPass(enc, pass, null, terrain);
                phaseWrittenColortexMask = 0;
            }

            this.pendingCompositeFrame = true;
            this.pendingFullGbufferMode = fullGbufferMode;
            this.pendingTerrain = terrain;
            this.pendingWorkW = workW;
            this.pendingWorkH = workH;
            this.lastFullW = fullW;
            this.lastFullH = fullH;
            this.pendingScale = scale;
        } catch (Throwable t) {
            failed = true;
            pendingCompositeFrame = false;
            LOGGER.error("Shaderpack '{}' failed during pre-composite execution; disabling safely: {}", pack.name(), t.getMessage(), t);
        }
    }

    private Set<Integer> computeTerrainDeferredClearTargets(TerrainPass pass, boolean allowColor0) {
        if (pass == null) return Set.of();
        int[] dbs = pass.compiled().drawBuffers();
        if (dbs == null) return Set.of();
        Set<Integer> deferred = new HashSet<>();
        int count = Math.min(8, dbs.length);
        for (int i = 0; i < count; i++) {
            int idx = dbs[i];
            if (idx < 0 || idx >= PackRenderTargets.MAX_COLOR_TARGETS) continue;
            if (idx == 0 && !allowColor0) continue;
            if (targets.shouldClear(idx)) {
                deferred.add(idx);
            }
        }
        return deferred;
    }

    private void clearGbufferTargetsBatched(
        MetalCommandEncoder enc,
        int w,
        int h,
        boolean clearColor0,
        Set<Integer> deferredToTerrainPass,
        boolean clearDepthHere
    ) {
        List<MetalTexture> clearTexs = new ArrayList<>(10);
        List<float[]> clearCols = new ArrayList<>(10);
        if (clearColor0 && !deferredToTerrainPass.contains(0)) {
            clearTexs.add(targets.readColorTarget(0));
            clearCols.add(new float[] { uniforms.skyColor.x, uniforms.skyColor.y, uniforms.skyColor.z, 1.0f });
            targets.markMipmapDirty(0);
        }
        for (int idx : referencedColortex) {
            if (idx <= 0 || idx >= PackRenderTargets.MAX_COLOR_TARGETS) continue;
            if (deferredToTerrainPass.contains(idx)) continue;
            if (targets.shouldClear(idx)) {
                if (!requiredFrameStartClears.contains(idx)) continue;
                clearTexs.add(targets.readColorTarget(idx));
                clearCols.add(targets.clearColor(idx));
                targets.markMipmapDirty(idx);
            } else if (targets.needsInitialPersistentClear(idx)) {
                float[] cc = targets.clearColor(idx);
                clearTexs.add(targets.readColorTarget(idx));
                clearCols.add(cc);
                clearTexs.add(targets.writeColorTarget(idx));
                clearCols.add(cc);
                targets.markPersistentCleared(idx);
                targets.markMipmapDirty(idx);
            }
        }
        if (clearTexs.isEmpty() && !clearDepthHere) {
            return;
        }
        encodeBatchedClear(enc, clearTexs, clearCols, clearDepthHere ? targets.depthTex0() : null, 1.0, w, h);
    }

    private void encodeBatchedClear(
        MetalCommandEncoder enc,
        List<MetalTexture> colorTexs,
        List<float[]> clearCols,
        MetalTexture depthTex,
        double clearDepth,
        int w,
        int h
    ) {
        int total = colorTexs.size();
        int offset = 0;
        boolean depthDone = (depthTex == null);
        while (offset < total || !depthDone) {
            int batch = Math.min(8, total - offset);
            long[] handles = new long[batch];
            int[] mips = new int[batch];
            int[] loadOps = new int[batch];
            float[] rgba = new float[Math.max(1, batch) * 4];
            for (int i = 0; i < batch; i++) {
                handles[i] = colorTexs.get(offset + i).handle();
                loadOps[i] = MetalConst.LOAD_CLEAR;
                float[] c = clearCols.get(offset + i);
                rgba[i * 4 + 0] = c[0];
                rgba[i * 4 + 1] = c[1];
                rgba[i * 4 + 2] = c[2];
                rgba[i * 4 + 3] = c[3];
            }
            long dHandle = !depthDone ? depthTex.handle() : 0L;
            int dLoad = !depthDone ? MetalConst.LOAD_CLEAR : MetalConst.LOAD_DONT_CARE;
            depthDone = true;
            offset += batch;

            long passEnc = MetalNative.passBeginEx(
                enc.frame(), batch, handles, mips, loadOps, null, rgba,
                dHandle, dLoad, MetalConst.STORE_STORE, clearDepth,
                MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, w, h, false
            );
            if (passEnc != 0L) {
                if (PROFILE_ENABLED) profRenderPasses++;
                MetalNative.passEnd(passEnc);
            }
        }
    }

    /**
     * Phase B of world shaderpack execution (runs during {@code GameRenderer.renderItemInHand}):
     * renders the first-person hand & held items natively through {@code gbuffers_hand} and
     * {@code gbuffers_hand_water} using {@code hudProjection} and Metal viewport depth range
     * {@code [0.0, 0.125]} ({@code MC_HAND_DEPTH}) so composite bloom, tonemapping, and MetalFX
     * shade the held torch/items seamlessly alongside the world.
     */
    public void executeHandPass(
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> handOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> handTranslucentDraws,
        Matrix4f handProjectionGl
    ) {
        if (rtRenderer != null) {
            if (failed) return;
            try {
                rtRenderer.executeHandPass(uniforms, captureVertexPool, handOpaqueDraws, handTranslucentDraws, handProjectionGl);
            } catch (Throwable t) {
                failed = true;
                LOGGER.error("Iridis RT failed during hand pass; disabling safely: {}", t.getMessage(), t);
            }
            return;
        }
        if (failed || !pendingCompositeFrame || !pendingFullGbufferMode) return;
        long t0 = PROFILE_ENABLED ? System.nanoTime() : 0L;
        try {
            MetalCommandEncoder enc = device.encoder();
            if (handOpaqueDraws != null && !handOpaqueDraws.isEmpty()) {
                runGenericGeometryDraws(enc, captureVertexPool, handOpaqueDraws, pendingTerrain, false, handProjectionGl, 0.0, 0.125);
            }
            if (handTranslucentDraws != null && !handTranslucentDraws.isEmpty()) {
                runGenericGeometryDraws(enc, captureVertexPool, handTranslucentDraws, pendingTerrain, true, handProjectionGl, 0.0, 0.125);
            }
            uniforms.renderStage = 0;
            uniforms.currentRenderedItemId = 0;
            if (PROFILE_ENABLED) profHandCpuNs += (System.nanoTime() - t0);
        } catch (Throwable t) {
            failed = true;
            pendingCompositeFrame = false;
            LOGGER.error("Shaderpack '{}' failed during gbuffers_hand execution; disabling safely: {}", pack.name(), t.getMessage(), t);
        }
    }

    /**
     * Phase C of world shaderpack execution (runs right after {@code renderItemInHand}, before 2D/3D HUD):
     * executes {@code composite*} → {@code final} → optional Hardware MetalFX Spatial upscaling into {@code sceneColor}.
     */
    public void finishWorldFrame(MetalTexture sceneColor) {
        if (rtRenderer != null) {
            if (failed || sceneColor == null) return;
            try {
                rtRenderer.finishWorldFrame(uniforms, sceneColor);
                this.activeMetalFxLabel = rtRenderer.activeStatusLabel();
            } catch (Throwable t) {
                failed = true;
                LOGGER.error("Iridis RT failed during final composite; disabling safely: {}", t.getMessage(), t);
            }
            return;
        }
        if (failed || !pendingCompositeFrame || sceneColor == null) return;
        pendingCompositeFrame = false;
        TerrainDrawFrame terrain = pendingTerrain;
        pendingTerrain = null;
        long t0 = PROFILE_ENABLED ? System.nanoTime() : 0L;
        try {
            int fullW = sceneColor.getWidth(0);
            int fullH = sceneColor.getHeight(0);
            int workW = pendingWorkW;
            int workH = pendingWorkH;
            float scale = pendingScale;
            MetalCommandEncoder enc = device.encoder();

            // Composite passes (volumetric light, bloom, water fog, TAA/FXAA, color grading)
            uniforms.renderStage = 0;
            phaseWrittenColortexMask = 0;
            if (sampleGpuStagesThisFrame) enc.waitForGpuIdle();
            runComputePhase(enc, ShaderStage.Phase.COMPOSITE, workW, workH, terrain);
            for (FullscreenPass pass : compositePasses) runFullscreenPass(enc, pass, null, terrain);
            if (sampleGpuStagesThisFrame) { enc.waitForGpuIdle(); gpuStageCompMs = device.lastGpuTimeNs() / 1e6; }

            // Final pass + optional Apple Silicon hardware MetalFX Temporal / Spatial upscaling
            MetalTexture computedMotionTex = null;
            boolean computedMotionReset = false;
            if (scale < 0.99f && device.supportsMetalFX()) {
                MetalTexture mfxIn = targets.upscaleInputTarget(workW, workH);
                if (finalPass != null) {
                    runFullscreenPass(enc, finalPass, mfxIn, terrain);
                } else {
                    copyColorWithConversion(enc, targets.readColorTarget(0), mfxIn, false);
                }
                boolean upscaledOk = false;
                String usedLabel = "Bilinear";
                if (pendingTemporalMetalFx && device.supportsMetalFxTemporal() && targets.depthTex0() != null) {
                    MetalTexture motionTex = targets.motionVectorTarget(workW, workH);
                    MetalTexture reactiveTex = targets.reactiveMaskTarget(workW, workH);
                    double dx = (double) (uniforms.cameraPositionInt.x - uniforms.previousCameraPositionInt.x)
                        + (uniforms.cameraPositionFract.x - uniforms.previousCameraPositionFract.x);
                    double dy = (double) (uniforms.cameraPositionInt.y - uniforms.previousCameraPositionInt.y)
                        + (uniforms.cameraPositionFract.y - uniforms.previousCameraPositionFract.y);
                    double dz = (double) (uniforms.cameraPositionInt.z - uniforms.previousCameraPositionInt.z)
                        + (uniforms.cameraPositionFract.z - uniforms.previousCameraPositionFract.z);
                    double distSq = dx * dx + dy * dy + dz * dz;
                    boolean resetHistory = !hasTemporalHistory
                        || uniforms.frameCounter <= 1
                        || distSq > 256.0
                        || workW != lastTemporalInW || workH != lastTemporalInH
                        || fullW != lastTemporalOutW || fullH != lastTemporalOutH;
                    encodeMotionVectorsAndReactiveMask(
                        enc, targets.depthTex0(), targets.depthTex1(), motionTex, reactiveTex,
                        workW, workH, (float) dx, (float) dy, (float) dz, resetHistory
                    );
                    computedMotionTex = motionTex;
                    computedMotionReset = resetHistory;
                    upscaledOk = enc.encodeMetalFxTemporal(
                        mfxIn, targets.depthTex0(), motionTex, reactiveTex, sceneColor,
                        uniforms.jitterOffsetX, uniforms.jitterOffsetY, false, resetHistory
                    );
                    if (upscaledOk) {
                        hasTemporalHistory = true;
                        lastTemporalInW = workW;
                        lastTemporalInH = workH;
                        lastTemporalOutW = fullW;
                        lastTemporalOutH = fullH;
                        usedLabel = "Hardware MTLFXTemporalScaler + Reactive Mask";
                        activeMetalFxLabel = "MetalFX Temporal";
                    }
                }
                if (!upscaledOk) {
                    hasTemporalHistory = false;
                    boolean mfxSpatial = enc.encodeMetalFxSpatial(mfxIn, sceneColor, MetalConst.MFX_COLOR_PERCEPTUAL);
                    if (mfxSpatial) {
                        upscaledOk = true;
                        usedLabel = "Hardware MTLFXSpatialScaler";
                        activeMetalFxLabel = "MetalFX Spatial";
                    } else {
                        copyColorWithConversion(enc, mfxIn, sceneColor, false);
                        activeMetalFxLabel = "Bilinear";
                    }
                }
                String logKey = usedLabel + ":" + workW + "x" + workH + "->" + fullW + "x" + fullH;
                if (!logKey.equals(lastLoggedMetalFxKey)) {
                    lastLoggedMetalFxKey = logKey;
                    loggedMetalFxStatus = true;
                    LOGGER.info("Iridis MetalFX upscaling {}x{} -> {}x{} ({})",
                        workW, workH, fullW, fullH, usedLabel);
                }
            } else {
                hasTemporalHistory = false;
                activeMetalFxLabel = "Native";
                if (finalPass != null) {
                    runFullscreenPass(enc, finalPass, sceneColor, terrain);
                } else {
                    copyColorWithConversion(enc, targets.readColorTarget(0), sceneColor, false);
                }
            }

            // Optional Apple Silicon hardware MetalFX Frame Generation (MTLFXFrameInterpolator, 2x output cadence)
            MetalSurface surf = device.activeSurface();
            if (pendingFrameGen && device.supportsMetalFxFrameGen() && targets.depthTex0() != null && surf != null) {
                if (computedMotionTex == null) {
                    MetalTexture motionTex = targets.motionVectorTarget(workW, workH);
                    MetalTexture reactiveTex = targets.reactiveMaskTarget(workW, workH);
                    double dx = (double) (uniforms.cameraPositionInt.x - uniforms.previousCameraPositionInt.x)
                        + (uniforms.cameraPositionFract.x - uniforms.previousCameraPositionFract.x);
                    double dy = (double) (uniforms.cameraPositionInt.y - uniforms.previousCameraPositionInt.y)
                        + (uniforms.cameraPositionFract.y - uniforms.previousCameraPositionFract.y);
                    double dz = (double) (uniforms.cameraPositionInt.z - uniforms.previousCameraPositionInt.z)
                        + (uniforms.cameraPositionFract.z - uniforms.previousCameraPositionFract.z);
                    double distSq = dx * dx + dy * dy + dz * dz;
                    boolean resetHistory = !hasFgMotionHistory
                        || uniforms.frameCounter <= 1
                        || distSq > 256.0
                        || workW != lastTemporalInW || workH != lastTemporalInH
                        || fullW != lastTemporalOutW || fullH != lastTemporalOutH;
                    encodeMotionVectorsAndReactiveMask(
                        enc, targets.depthTex0(), targets.depthTex1(), motionTex, reactiveTex,
                        workW, workH, (float) dx, (float) dy, (float) dz, resetHistory
                    );
                    lastTemporalInW = workW;
                    lastTemporalInH = workH;
                    lastTemporalOutW = fullW;
                    lastTemporalOutH = fullH;
                    computedMotionTex = motionTex;
                    computedMotionReset = resetHistory;
                }
                hasFgMotionHistory = true;
                // Snapshot pure 3D world + hand BEFORE Minecraft renders the 2D HUD so Apple Silicon's
                // MTLFXFrameInterpolator.uiTexture decompositor keeps hotbar, crosshair, F3 & chat razor-sharp!
                MetalTexture fgWorld = targets.frameGenWorldColorTarget(fullW, fullH, sceneColor.metalFormat());
                enc.copyTextureToTexture(sceneColor, fgWorld, 0, 0, 0, 0, 0, fullW, fullH);
                if (PROFILE_ENABLED) profTextureCopies++;
                float fovDeg = (float) Math.toDegrees(2.0 * Math.atan(1.0 / Math.max(0.01f, uniforms.unjitteredProjection.m11())));
                surf.setPendingFrameGenInput(new MetalSurface.FrameGenInput(
                    fgWorld,
                    targets.depthTex0(),
                    computedMotionTex,
                    Math.max(0.001f, uniforms.frameTime),
                    uniforms.near,
                    uniforms.far,
                    fovDeg,
                    uniforms.aspectRatio,
                    false,
                    computedMotionReset
                ));
                activeMetalFxLabel = activeMetalFxLabel + " + FG 2x";
            } else {
                hasFgMotionHistory = false;
                if (surf != null) {
                    surf.setPendingFrameGenInput(null);
                }
            }
            if (sampleGpuStagesThisFrame) {
                enc.waitForGpuIdle();
                gpuStageFxMs = device.lastGpuTimeNs() / 1e6;
                sampleGpuStagesThisFrame = false;
                double totalGpu = gpuStageShadowMs + gpuStageTerrainMs + gpuStageDeferredMs
                    + gpuStageWaterMs + gpuStageCompMs + gpuStageFxMs;
                LOGGER.info(String.format(
                    "Iridis GPU Breakdown [%dx%d->%dx%d]: total=%.2f ms | shadow=%.2f terrain+gbuf=%.2f deferred=%.2f water=%.2f composite=%.2f final+MetalFX=%.2f",
                    workW, workH, fullW, fullH, totalGpu,
                    gpuStageShadowMs, gpuStageTerrainMs, gpuStageDeferredMs,
                    gpuStageWaterMs, gpuStageCompMs, gpuStageFxMs
                ));
            }

            if (PROFILE_ENABLED) {
                profCompositeCpuNs += (System.nanoTime() - t0);
                recordProfileFrame(workW, workH, fullW, fullH);
            }
        } catch (Throwable t) {
            failed = true;
            LOGGER.error("Shaderpack '{}' failed during composite/final execution; disabling safely: {}", pack.name(), t.getMessage(), t);
        }
    }

    private void recordProfileFrame(int workW, int workH, int fullW, int fullH) {
        long now = System.nanoTime();
        if (profWindowStartNs == 0L) profWindowStartNs = now;
        profFrames++;
        profGpuSumNs += device.lastGpuTimeNs();
        long elapsed = now - profWindowStartNs;
        if (elapsed >= 4_000_000_000L && profFrames > 0) {
            double sec = elapsed / 1e9;
            double fps = profFrames / sec;
            double invF = 1.0 / (profFrames * 1e6);
            int fgInterp = device.activeSurface() != null ? device.activeSurface().interpolatedFramesPresented() : 0;
            LOGGER.info(
                String.format(
                    "Iridis Profile [%dx%d->%dx%d %s]: %.1f FPS | GPU=%.2f ms | CPU(ms): shadow=%.2f terrain=%.2f ent=%.2f def=%.2f water=%.2f hand=%.2f comp=%.2f | passes=%d/f copies=%d/f mips=%d/f shadowSec=%d shadowBatches=%d playerDraws=%d fgInterp=%d",
                    workW, workH, fullW, fullH, activeMetalFxLabel, fps,
                    profGpuSumNs * invF,
                    profShadowCpuNs * invF, profTerrainCpuNs * invF, profEntitiesCpuNs * invF,
                    profDeferredCpuNs * invF, profWaterCpuNs * invF, profHandCpuNs * invF, profCompositeCpuNs * invF,
                    profRenderPasses / profFrames, profTextureCopies / profFrames, profMipGens / profFrames,
                    profShadowSections / profFrames, profShadowBatches / profFrames, profPlayerDraws / profFrames,
                    fgInterp
                )
            );
            profWindowStartNs = now;
            profFrames = 0;
            profShadowCpuNs = profTerrainCpuNs = profEntitiesCpuNs = profDeferredCpuNs = profWaterCpuNs = profHandCpuNs = profCompositeCpuNs = 0L;
            profGpuSumNs = 0L;
            profRenderPasses = profMipGens = profTextureCopies = profShadowBatches = profShadowSections = profPlayerDraws = 0;
        }
    }

    private void preparePassMipmaps(MetalCommandEncoder enc, Set<Integer> requestedMips) {
        if (requestedMips == null || requestedMips.isEmpty()) return;
        for (int idx : requestedMips) {
            if (targets.ensureMipmapsIfDirty(enc, idx) && PROFILE_ENABLED) {
                profMipGens++;
            }
        }
    }

    public boolean hasPendingCompositeFrame() {
        return rtRenderer != null ? rtRenderer.hasPendingFrame() : pendingCompositeFrame;
    }

    public int lastWorkWidth() { return pendingWorkW; }
    public int lastWorkHeight() { return pendingWorkH; }
    public int lastFullWidth() { return lastFullW; }
    public int lastFullHeight() { return lastFullH; }

    /** Convenience overload used by standalone GPU unit tests (assumes {@code colortex0} is pre-filled). */
    public void executePostChain(MetalTexture outputTarget) {
        if (failed || outputTarget == null) return;
        try {
            int w = outputTarget.getWidth(0);
            int h = outputTarget.getHeight(0);
            targets.ensureSize(w, h);
            uniforms.recomputeDerivedMatrices();
            customUniformEngine.evaluateInto(uniforms);

            MetalCommandEncoder enc = device.encoder();
            targets.ensureShadowCleared(enc);
            targets.clearPerFrameCustomResources(enc);
            if (!setupExecuted) {
                setupExecuted = true;
                runComputePhase(enc, ShaderStage.Phase.SETUP, w, h, null);
            }
            runComputePhase(enc, ShaderStage.Phase.BEGIN, w, h, null);
            runComputePhase(enc, ShaderStage.Phase.SHADOW_COMPUTE, w, h, null);
            phaseWrittenColortexMask = 0;
            runComputePhase(enc, ShaderStage.Phase.PREPARE, w, h, null);
            for (FullscreenPass pass : preparePasses) runFullscreenPass(enc, pass, null, null);
            phaseWrittenColortexMask = 0;
            runComputePhase(enc, ShaderStage.Phase.DEFERRED, w, h, null);
            for (FullscreenPass pass : deferredPasses) runFullscreenPass(enc, pass, null, null);
            phaseWrittenColortexMask = 0;
            runComputePhase(enc, ShaderStage.Phase.COMPOSITE, w, h, null);
            for (FullscreenPass pass : compositePasses) runFullscreenPass(enc, pass, null, null);
            if (finalPass != null) {
                runFullscreenPass(enc, finalPass, outputTarget, null);
            }
        } catch (Throwable t) {
            failed = true;
            LOGGER.error("Shaderpack '{}' failed during frame execution; disabling safely: {}", pack.name(), t.getMessage(), t);
        }
    }

    private void runSkyTexturedPass(MetalCommandEncoder enc, FullscreenPass pass, TerrainDrawFrame terrain) {
        TerrainDrawFrame.CelestialSprites cel = terrain.celestials();
        if (cel == null || cel.atlasTexHandle() == 0L) return;
        boolean drawSun = activeProperties == null || activeProperties.sunEnabled();
        boolean drawMoon = activeProperties == null || activeProperties.moonEnabled();
        if (!drawSun && !drawMoon) return;

        int w = targets.width();
        int h = targets.height();
        var compiled = pass.compiled();
        int[] drawBufs = compiled.drawBuffers();
        int count = Math.min(8, Math.max(1, drawBufs != null ? drawBufs.length : 1));

        long[] colorHandles = new long[count];
        int[] mips = new int[count];
        int[] loadOps = new int[count];
        float[] clearRgba = new float[count * 4];
        Set<Long> forbiddenReadHandles = new HashSet<>();
        for (int i = 0; i < count; i++) {
            int idx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
            MetalTexture dst = targets.readColorTarget(idx);
            colorHandles[i] = dst.handle();
            loadOps[i] = MetalConst.LOAD_LOAD;
            forbiddenReadHandles.add(dst.handle());
        }

        // Build Sun (6 verts) + Moon (6 verts) world-space quads matching MC 26.4 SkyRenderer + Iris sunPathRotation.
        var mappedVb = enc.transientMemory().allocateGpuMapped(12L * 64L, 256L, GpuBuffer.USAGE_VERTEX);
        ByteBuffer vbData = mappedVb.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        Matrix4f sunMat = new Matrix4f()
            .rotateY((float) Math.toRadians(-90.0))
            .rotateZ((float) Math.toRadians(sunPathRotation))
            .rotateX(cel.sunAngleRad());
        writeCelestialQuad(vbData, 0, sunMat, 100.0f, 30.0f, cel.sunU0(), cel.sunV0(), cel.sunU1(), cel.sunV1(), cel.rainAlpha());

        Matrix4f moonMat = new Matrix4f()
            .rotateY((float) Math.toRadians(-90.0))
            .rotateZ((float) Math.toRadians(sunPathRotation))
            .rotateX(cel.moonAngleRad());
        writeCelestialQuad(vbData, 6 * 64, moonMat, 100.0f, 20.0f, cel.moonU0(), cel.moonV0(), cel.moonU1(), cel.moonV1(), cel.rainAlpha());

        MetalBuffer vbBuf = (MetalBuffer) mappedVb.slice().buffer();
        var layout = compiled.uniformLayout();
        var sunUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
        uniforms.renderStage = 4; // MC_RENDER_STAGE_SUN
        uniforms.packInto(layout, sunUbo.data(), false);
        MetalBuffer sunUboBuf = (MetalBuffer) sunUbo.slice().buffer();

        var moonUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
        uniforms.renderStage = 5; // MC_RENDER_STAGE_MOON
        uniforms.packInto(layout, moonUbo.data(), false);
        MetalBuffer moonUboBuf = (MetalBuffer) moonUbo.slice().buffer();

        long passEnc = MetalNative.passBegin(
            enc.frame(), colorHandles, mips, loadOps, clearRgba,
            0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, w, h
        );
        if (passEnc == 0L) return;
        try {
            MetalRenderPipeline p = pass.metalPipeline();
            MetalNative.passSetPipeline(passEnc, p.psoHandle(), p.depthStateHandle(), MetalConst.CULL_NONE, false, false, 0f, 0f, false);
            MetalNative.passSetViewport(passEnc, 0, 0, w, h, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, w, h);
            MetalNative.passSetVertexBuffer(passEnc, MetalConst.VERTEX_BUFFER_BASE, vbBuf.handle(), mappedVb.slice().offset());

            int uboStages = compiled.uboStageMask();
            bindSsbosForGraphicsPass(passEnc, compiled);
            bindResolvedSamplersBatched(passEnc, 0, 0L, 0L, pass.resolvedSamplers(), terrain, cel.atlasTexHandle(), 0L, false, false, forbiddenReadHandles);
            if (PROFILE_ENABLED) profRenderPasses++;

            if (drawSun) {
                if (uboStages != 0 && !layout.fields().isEmpty()) {
                    MetalNative.passBindBuffer(passEnc, uboStages, 0, sunUboBuf.handle(), sunUbo.slice().offset());
                }
                MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 6, 1, 0);
            }

            if (drawMoon) {
                if (uboStages != 0 && !layout.fields().isEmpty()) {
                    MetalNative.passBindBuffer(passEnc, uboStages, 0, moonUboBuf.handle(), moonUbo.slice().offset());
                }
                MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 6, 6, 1, 0);
            }
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private static void writeCelestialQuad(
        ByteBuffer dst, int baseByteOffset, Matrix4f worldMat, float height, float size,
        float u0, float v0, float u1, float v1, float alpha
    ) {
        // Matches MC 26.4 SkyRenderer.buildCelestialQuad local vertices & UVs
        float[][] corners = {
            { -size, height, -size, u0, v0 },
            {  size, height, -size, u1, v0 },
            {  size, height,  size, u1, v1 },
            { -size, height,  size, u0, v1 }
        };
        int[] triIdx = { 0, 1, 2, 0, 2, 3 };
        Vector4f p = new Vector4f();
        Vector4f n = new Vector4f(0.0f, -1.0f, 0.0f, 0.0f).mul(worldMat);
        for (int i = 0; i < 6; i++) {
            float[] c = corners[triIdx[i]];
            p.set(c[0], c[1], c[2], 1.0f).mul(worldMat);
            int o = baseByteOffset + i * 64;
            dst.putFloat(o + 0, p.x);
            dst.putFloat(o + 4, p.y);
            dst.putFloat(o + 8, p.z);
            dst.putFloat(o + 12, 1.0f);
            dst.putFloat(o + 16, 1.0f);
            dst.putFloat(o + 20, 1.0f);
            dst.putFloat(o + 24, 1.0f);
            dst.putFloat(o + 28, alpha);
            dst.putFloat(o + 32, c[3]);
            dst.putFloat(o + 36, c[4]);
            dst.putFloat(o + 40, 0.0f);
            dst.putFloat(o + 44, 1.0f);
            dst.putFloat(o + 48, n.x);
            dst.putFloat(o + 52, n.y);
            dst.putFloat(o + 56, n.z);
            dst.putFloat(o + 60, 0.0f);
        }
    }

    private GenericPass resolveGenericPass(GeometryDrawCapture.Category cat, boolean translucent) {
        String target = switch (cat) {
            case HAND -> translucent ? ShaderStage.GBUFFERS_HAND_WATER : ShaderStage.GBUFFERS_HAND;
            case ENTITY -> translucent ? ShaderStage.GBUFFERS_ENTITIES_TRANSLUCENT : ShaderStage.GBUFFERS_ENTITIES;
            case BLOCK_ENTITY -> translucent ? ShaderStage.GBUFFERS_BLOCK_TRANSLUCENT : ShaderStage.GBUFFERS_BLOCK;
            case PARTICLE -> ShaderStage.GBUFFERS_TEXTURED_LIT;
            case WEATHER -> ShaderStage.GBUFFERS_WEATHER;
            case BEACON_BEAM -> ShaderStage.GBUFFERS_BEACONBEAM;
            case LIGHTNING -> ShaderStage.GBUFFERS_LIGHTNING;
            case ARMOR_GLINT -> ShaderStage.GBUFFERS_ARMOR_GLINT;
            case SPIDER_EYES -> ShaderStage.GBUFFERS_SPIDEREYES;
            case DAMAGED_BLOCK -> ShaderStage.GBUFFERS_DAMAGEDBLOCK;
            case LINE -> ShaderStage.GBUFFERS_LINE;
            case BASIC -> ShaderStage.GBUFFERS_BASIC;
        };
        for (String candidate : ShaderStage.fallbackChain(target)) {
            GenericPass gp = genericPasses.get(candidate);
            if (gp != null) return gp;
        }
        // Final fallback if pack only provides entities/textured/basic
        GenericPass gp = genericPasses.get(ShaderStage.GBUFFERS_ENTITIES);
        if (gp != null) return gp;
        gp = genericPasses.get(ShaderStage.GBUFFERS_TEXTURED);
        return gp != null ? gp : genericPasses.get(ShaderStage.GBUFFERS_BASIC);
    }

    private void runGenericGeometryDraws(
        MetalCommandEncoder enc,
        float[] vertexPool,
        List<GeometryDrawCapture.CapturedDraw> draws,
        TerrainDrawFrame terrain,
        boolean isTranslucentPhase,
        Matrix4f overrideProjGl,
        double viewportZNear,
        double viewportZFar
    ) {
        if (vertexPool == null || draws == null || draws.isEmpty()) return;
        int totalVerts = 0;
        for (var d : draws) {
            totalVerts += d.vertexCount();
        }
        if (totalVerts <= 0) return;

        // Upload all draw vertices contiguously from the zero-GC frame pool into one transient Apple Silicon UMA buffer.
        var mappedVb = enc.transientMemory().allocateGpuMapped(
            (long) totalVerts * GeometryDrawCapture.VERTEX_STRIDE_BYTES, 256L, GpuBuffer.USAGE_VERTEX
        );
        var floatBuf = mappedVb.data().duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        int[] drawVertOffsets = new int[draws.size()];
        GenericPass[] resolvedPasses = new GenericPass[draws.size()];
        int cursor = 0;
        for (int i = 0; i < draws.size(); i++) {
            var d = draws.get(i);
            drawVertOffsets[i] = cursor;
            resolvedPasses[i] = resolveGenericPass(d.category(), isTranslucentPhase || d.translucent());
            if (d.vertexCount() > 0) {
                floatBuf.put(vertexPool, d.vertexPoolOffset(), d.vertexCount() * GeometryDrawCapture.VERTEX_FLOATS);
                cursor += d.vertexCount();
            }
        }
        MetalBuffer vbBuf = (MetalBuffer) mappedVb.slice().buffer();
        long vbBaseOff = mappedVb.slice().offset();

        // For opaque geometry (depth-tested), bucket draws by GenericPass so all opaque entities /
        // block entities / particles share ONE Metal TBDR render pass per shader stage instead of
        // re-opening passes whenever MC interleaves different draw categories.
        int nDraws = draws.size();
        int[] order = new int[nDraws];
        if (!isTranslucentPhase && nDraws > 2) {
            Map<GenericPass, List<Integer>> buckets = new LinkedHashMap<>();
            for (int idx = 0; idx < nDraws; idx++) {
                GenericPass gp = resolvedPasses[idx];
                if (gp != null) {
                    buckets.computeIfAbsent(gp, k -> new ArrayList<>()).add(idx);
                }
            }
            int pos = 0;
            for (List<Integer> list : buckets.values()) {
                for (int idx : list) order[pos++] = idx;
            }
            nDraws = pos;
        } else {
            for (int idx = 0; idx < nDraws; idx++) order[idx] = idx;
        }

        int w = targets.width();
        int h = targets.height();
        Matrix4f tmpMv = tmpEntityMv;

        try {
            int i = 0;
            while (i < nDraws) {
                GenericPass gp = resolvedPasses[order[i]];
                int j = i + 1;
                while (j < nDraws && resolvedPasses[order[j]] == gp) j++;
                if (gp == null) {
                    i = j;
                    continue;
                }

                preparePassMipmaps(enc, gp.requestedMipmaps);

                var compiled = gp.compiled;
                int[] drawBufs = compiled.drawBuffers();
                int count = Math.min(8, Math.max(1, drawBufs != null ? drawBufs.length : 1));
                boolean[] selfRead = gp.selfReadSlots;

                long[] colorHandles = scratchColorHandles;
                int[] mips = scratchColorMips;
                int[] loadOps = scratchColorLoads;
                float[] clearRgba = scratchClearRgba;
                Set<Long> forbiddenReadHandles = scratchForbiddenReads;
                forbiddenReadHandles.clear();
                forbiddenReadHandles.add(targets.depthTex0().handle());

                for (int c = 0; c < count; c++) {
                    int idx = (drawBufs != null && c < drawBufs.length && drawBufs[c] >= 0) ? drawBufs[c] : 0;
                    MetalTexture dst;
                    if (c < selfRead.length && selfRead[c]) {
                        MetalTexture src = targets.readColorTarget(idx);
                        dst = targets.writeColorTarget(idx);
                        enc.copyTextureToTexture(src, dst, 0, 0, 0, 0, 0, w, h);
                        if (PROFILE_ENABLED) profTextureCopies++;
                    } else {
                        dst = targets.readColorTarget(idx);
                    }
                    colorHandles[c] = dst.handle();
                    mips[c] = 0;
                    loadOps[c] = MetalConst.LOAD_LOAD;
                    forbiddenReadHandles.add(dst.handle());
                }

                long passEnc = MetalNative.passBeginEx(
                    enc.frame(), count, colorHandles, mips, loadOps, null, clearRgba,
                    targets.depthTex0().handle(), MetalConst.LOAD_LOAD, MetalConst.STORE_STORE, 1.0,
                    MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, w, h, true
                );
                if (passEnc != 0L) {
                    if (PROFILE_ENABLED) profRenderPasses++;
                    try {
                        MetalNative.passSetViewport(passEnc, 0, 0, w, h, viewportZNear, viewportZFar);
                        MetalNative.passSetScissor(passEnc, 0, 0, w, h);
                        MetalNative.passSetVertexBuffer(passEnc, MetalConst.VERTEX_BUFFER_BASE, vbBuf.handle(), vbBaseOff);

                        // Bind SSBOs and all pass-constant samplers ONCE per pass instead of per entity draw!
                        bindSsbosForGraphicsPass(passEnc, compiled);
                        bindResolvedSamplersBatched(
                            passEnc, 0, 0L, 0L, gp.resolvedSamplers, terrain,
                            0L, 0L, true, true, forbiddenReadHandles
                        );

                        var layout = compiled.uniformLayout();
                        int uboStages = compiled.uboStageMask();
                        boolean hasUbo = uboStages != 0 && !layout.fields().isEmpty();
                        long defaultWhite = targets.defaultWhiteTex().handle();
                        long lastPso = 0L;
                        long lastDs = 0L;
                        int lastCull = -1;
                        long lastTex0 = -1L;
                        long lastTex0Smp = -1L;
                        long lastLm = -1L;

                        for (int k = i; k < j; k++) {
                            int origIdx = order[k];
                            var d = draws.get(origIdx);
                            if (d.vertexCount() <= 0) continue;

                            int blendMode;
                            if (d.additive()) {
                                blendMode = MetalRenderPipeline.BLEND_ADDITIVE;
                            } else if (isTranslucentPhase || d.translucent()) {
                                blendMode = MetalRenderPipeline.BLEND_ALPHA;
                            } else {
                                blendMode = MetalRenderPipeline.BLEND_NONE;
                            }
                            MetalRenderPipeline pso = gp.psoFor(device, blendMode);
                            boolean effectiveDepthWrite = d.depthWrite();
                            if (d.category() == GeometryDrawCapture.Category.WEATHER) {
                                effectiveDepthWrite = activeProperties != null && activeProperties.getBoolean("rain.depth", false);
                            } else if (d.category() == GeometryDrawCapture.Category.BEACON_BEAM) {
                                effectiveDepthWrite = activeProperties == null || activeProperties.getBoolean("beacon.beam.depth", true);
                            }
                            long psoH = pso.psoHandle();
                            long dsHandle = device.depthState(MetalConst.COMPARE_LEQUAL, effectiveDepthWrite);
                            int cullMode = d.cullMode();
                            if (psoH != lastPso || dsHandle != lastDs || cullMode != lastCull) {
                                MetalNative.passSetPipeline(passEnc, psoH, dsHandle, cullMode, false, false, 0f, 0f, false);
                                lastPso = psoH;
                                lastDs = dsHandle;
                                lastCull = cullMode;
                            }

                            if (overrideProjGl != null) {
                                tmpMv.set(d.modelViewMat());
                            } else {
                                tmpMv.set(uniforms.bobMatrix).mul(d.modelViewMat());
                            }

                            uniforms.entityId = d.entityId();
                            uniforms.blockEntityId = d.blockEntityId();
                            uniforms.currentRenderedItemId = d.currentItemId();
                            uniforms.entityColor.set(d.entityColor());
                            uniforms.renderStage = d.renderStage();

                            if (hasUbo) {
                                var mappedUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
                                uniforms.packInto(layout, mappedUbo.data(), false, tmpMv, overrideProjGl, d.textureMat());
                                MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();
                                MetalNative.passBindBuffer(passEnc, uboStages, 0, uboBuf.handle(), mappedUbo.slice().offset());
                            }

                            if (gp.hasPerDrawTex || gp.hasPerDrawLightmap) {
                                long tex0 = d.tex0Handle() != 0L ? d.tex0Handle() : defaultWhite;
                                if (forbiddenReadHandles.contains(tex0)) tex0 = defaultWhite;
                                long tex0SmpOverride = d.tex0Repeat()
                                    ? (d.tex0Linear() ? linearRepeatSampler.handle() : nearestRepeatSampler.handle())
                                    : 0L;
                                long lm = d.lightmapHandle();
                                if (lm == 0L || forbiddenReadHandles.contains(lm)) {
                                    lm = (terrain != null && terrain.lightmapTexHandle() != 0L && !forbiddenReadHandles.contains(terrain.lightmapTexHandle()))
                                        ? terrain.lightmapTexHandle()
                                        : defaultWhite;
                                }
                                boolean texChanged = gp.hasPerDrawTex && (tex0 != lastTex0 || tex0SmpOverride != lastTex0Smp);
                                boolean lmChanged = gp.hasPerDrawLightmap && lm != lastLm;
                                if (texChanged || lmChanged) {
                                    for (ResolvedSampler rs : gp.resolvedSamplers) {
                                        if (rs.kind() == SK_TEX && texChanged) {
                                            MetalNative.passBindTexture(passEnc, rs.stageMask(), rs.binding(), tex0);
                                            if (!rs.isImage() && rs.binding() < MetalConst.MAX_SAMPLERS) {
                                                long sh = tex0SmpOverride != 0L ? tex0SmpOverride : rs.fixedSamplerHandle();
                                                MetalNative.passBindSampler(passEnc, rs.stageMask(), rs.binding(), sh);
                                            }
                                        } else if (rs.kind() == SK_LIGHTMAP && lmChanged) {
                                            MetalNative.passBindTexture(passEnc, rs.stageMask(), rs.binding(), lm);
                                            if (!rs.isImage() && rs.binding() < MetalConst.MAX_SAMPLERS && lastLm == -1L) {
                                                MetalNative.passBindSampler(passEnc, rs.stageMask(), rs.binding(), rs.fixedSamplerHandle());
                                            }
                                        }
                                    }
                                    if (texChanged) {
                                        lastTex0 = tex0;
                                        lastTex0Smp = tex0SmpOverride;
                                    }
                                    if (lmChanged) {
                                        lastLm = lm;
                                    }
                                }
                            }

                            MetalNative.passDraw(passEnc, d.primitiveType(), drawVertOffsets[origIdx], d.vertexCount(), 1, 0);
                        }
                    } finally {
                        MetalNative.passEnd(passEnc);
                    }
                }

                for (int c = 0; c < count; c++) {
                    int idx = (drawBufs != null && c < drawBufs.length && drawBufs[c] >= 0) ? drawBufs[c] : 0;
                    if (c < selfRead.length && selfRead[c]) {
                        targets.flipColorTarget(idx);
                    }
                    targets.markMipmapDirty(idx);
                }
                i = j;
            }
        } finally {
            uniforms.entityId = -1;
            uniforms.blockEntityId = -1;
            uniforms.currentRenderedItemId = 0;
            uniforms.entityColor.set(0.0f, 0.0f, 0.0f, 0.0f);
        }
    }

    private void drawShadowEntitiesInsidePass(
        MetalCommandEncoder enc,
        long passEnc,
        GenericPass shadowEntPass,
        float[] vertexPool,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> playerShadowDraws,
        TerrainDrawFrame terrain,
        int res,
        Set<Long> forbiddenReadHandles
    ) {
        if (vertexPool == null) return;
        int cap = (worldOpaqueDraws != null ? worldOpaqueDraws.size() : 0)
            + (playerShadowDraws != null ? playerShadowDraws.size() : 0);
        if (cap <= 0) return;

        List<GeometryDrawCapture.CapturedDraw> casters = scratchCasters;
        casters.clear();
        int totalVerts = 0;
        float entMaxDist = shadowDistance * Math.max(0.05f, entityShadowDistanceMul) + 12.0f;
        float entMaxDistSq = entMaxDist * entMaxDist;
        Matrix4f cullWorldRel = tmpCullWorldRel;
        if (worldOpaqueDraws != null && (shadowEntitiesEnabled || shadowBlockEntitiesEnabled)) {
            for (var d : worldOpaqueDraws) {
                if (d.primitiveType() != MetalConst.PRIM_TRIANGLE || d.vertexCount() <= 0) continue;
                boolean isEnt = d.category() == GeometryDrawCapture.Category.ENTITY;
                boolean isBe = d.category() == GeometryDrawCapture.Category.BLOCK_ENTITY;
                if ((isEnt && shadowEntitiesEnabled) || (isBe && shadowBlockEntitiesEnabled)) {
                    if (entityShadowDistanceMul < 0.999f) {
                        cullWorldRel.set(uniforms.modelViewInverse).mul(uniforms.bobMatrix).mul(d.modelViewMat());
                        float ex = cullWorldRel.m30();
                        float ey = cullWorldRel.m31();
                        float ez = cullWorldRel.m32();
                        // Only cull when the draw carries an actual non-origin model translation.
                        float dSq = ex * ex + ez * ez;
                        if (dSq > 1.0f && (dSq > entMaxDistSq || Math.abs(ey) > entMaxDist)) {
                            continue;
                        }
                    }
                    casters.add(d);
                    totalVerts += d.vertexCount();
                }
            }
        }
        int playerCount = 0;
        if (shadowPlayerEnabled && playerShadowDraws != null && !playerShadowDraws.isEmpty()) {
            for (var d : playerShadowDraws) {
                if (d.primitiveType() == MetalConst.PRIM_TRIANGLE && d.vertexCount() > 0) {
                    casters.add(d);
                    totalVerts += d.vertexCount();
                    playerCount++;
                }
            }
        }
        if (PROFILE_ENABLED) profPlayerDraws += playerCount;
        if (totalVerts <= 0 || casters.isEmpty()) return;

        var mappedVb = enc.transientMemory().allocateGpuMapped(
            (long) totalVerts * GeometryDrawCapture.VERTEX_STRIDE_BYTES, 256L, GpuBuffer.USAGE_VERTEX
        );
        var floatBuf = mappedVb.data().duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        int[] offsets = new int[casters.size()];
        int cursor = 0;
        for (int i = 0; i < casters.size(); i++) {
            var d = casters.get(i);
            offsets[i] = cursor;
            floatBuf.put(vertexPool, d.vertexPoolOffset(), d.vertexCount() * GeometryDrawCapture.VERTEX_FLOATS);
            cursor += d.vertexCount();
        }

        MetalBuffer vbBuf = (MetalBuffer) mappedVb.slice().buffer();
        MetalRenderPipeline pso = shadowEntPass.psoFor(device, MetalRenderPipeline.BLEND_NONE);
        long dsHandle = device.depthState(MetalConst.COMPARE_LEQUAL, true);
        MetalNative.passSetPipeline(passEnc, pso.psoHandle(), dsHandle, MetalConst.CULL_NONE, false, false, 0f, 0f, false);
        MetalNative.passSetViewport(passEnc, 0, 0, res, res, 0.0, 1.0);
        MetalNative.passSetScissor(passEnc, 0, 0, res, res);
        MetalNative.passSetVertexBuffer(passEnc, MetalConst.VERTEX_BUFFER_BASE, vbBuf.handle(), mappedVb.slice().offset());

        var compiled = shadowEntPass.compiled;
        var layout = compiled.uniformLayout();
        int uboStages = compiled.uboStageMask();
        boolean hasUbo = uboStages != 0 && !layout.fields().isEmpty();
        Matrix4f worldRel = tmpShadowWorldRel;
        Matrix4f shadowMv = tmpShadowMv;

        // Bind SSBOs and all pass-constant samplers ONCE outside the shadow caster draw loop!
        bindSsbosForGraphicsPass(passEnc, compiled);
        bindResolvedSamplersBatched(
            passEnc, 0, 0L, 0L, shadowEntPass.resolvedSamplers, terrain,
            0L, 0L, true, false, forbiddenReadHandles
        );
        long defaultWhite = targets.defaultWhiteTex().handle();
        long lastTex0 = -1L;

        try {
            for (int i = 0; i < casters.size(); i++) {
                var d = casters.get(i);
                // Convert camera-space draw ModelViewMat back to camera-relative world space, then into shadow space.
                worldRel.set(uniforms.modelViewInverse).mul(uniforms.bobMatrix).mul(d.modelViewMat());
                shadowMv.set(uniforms.shadowModelView).mul(worldRel);

                uniforms.entityId = d.entityId();
                uniforms.blockEntityId = d.blockEntityId();
                uniforms.renderStage = d.renderStage();
                if (hasUbo) {
                    var mappedUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
                    uniforms.packInto(layout, mappedUbo.data(), true, shadowMv, uniforms.shadowProjection, d.textureMat());
                    MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();
                    MetalNative.passBindBuffer(passEnc, uboStages, 0, uboBuf.handle(), mappedUbo.slice().offset());
                }
                if (shadowEntPass.hasPerDrawTex) {
                    long tex0 = d.tex0Handle() != 0L ? d.tex0Handle() : defaultWhite;
                    if (forbiddenReadHandles.contains(tex0)) tex0 = defaultWhite;
                    if (tex0 != lastTex0) {
                        for (ResolvedSampler rs : shadowEntPass.resolvedSamplers) {
                            if (rs.kind() == SK_TEX) {
                                MetalNative.passBindTexture(passEnc, rs.stageMask(), rs.binding(), tex0);
                                if (!rs.isImage() && rs.binding() < MetalConst.MAX_SAMPLERS && lastTex0 == -1L) {
                                    MetalNative.passBindSampler(passEnc, rs.stageMask(), rs.binding(), rs.fixedSamplerHandle());
                                }
                            }
                        }
                        lastTex0 = tex0;
                    }
                }
                MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, offsets[i], d.vertexCount(), 1, 0);
            }
        } finally {
            uniforms.entityId = -1;
            uniforms.blockEntityId = -1;
        }
    }

    private void runTerrainShadowPass(
        MetalCommandEncoder enc,
        TerrainPass pass,
        TerrainDrawFrame terrain,
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> playerShadowDraws
    ) {
        int res = targets.shadowResolution();
        var compiled = pass.compiled();
        int[] drawBufs = compiled.drawBuffers();
        int colorCount = Math.min(2, Math.max(1, drawBufs != null ? drawBufs.length : 1));
        long[] colorHandles = new long[colorCount];
        int[] mips = new int[colorCount];
        int[] clearLoadOps = new int[colorCount];
        int[] preserveLoadOps = new int[colorCount];
        float[] clearRgba = new float[colorCount * 4];
        for (int i = 0; i < colorCount; i++) {
            colorHandles[i] = (i == 0 ? targets.shadowColorTex0() : targets.shadowColorTex1()).handle();
            clearLoadOps[i] = MetalConst.LOAD_CLEAR;
            preserveLoadOps[i] = MetalConst.LOAD_LOAD;
            clearRgba[i * 4 + 0] = i == 0 ? 1f : 0f;
            clearRgba[i * 4 + 1] = i == 0 ? 1f : 0f;
            clearRgba[i * 4 + 2] = i == 0 ? 1f : 0f;
            clearRgba[i * 4 + 3] = 1f;
        }

        Set<Long> forbiddenReadHandles = new HashSet<>();
        for (long h : colorHandles) forbiddenReadHandles.add(h);
        forbiddenReadHandles.add(targets.shadowDepthTex0().handle());

        List<TerrainDrawFrame.Batch> sSolid = terrain.effectiveShadowSolidBatches();
        List<TerrainDrawFrame.Batch> sCutout = terrain.effectiveShadowCutoutBatches();
        List<TerrainDrawFrame.Batch> sTrans = terrain.effectiveShadowTranslucentBatches();
        if (PROFILE_ENABLED) {
            profShadowBatches += sSolid.size() + sCutout.size() + sTrans.size();
            profShadowSections += terrain.shadowSectionCount();
        }

        renderingShadowPass = true;
        try {
            // Opaque shadow pass (360-degree SOLID + CUTOUT + world entities + first-person player) -> shadowtex0
            long passEnc = MetalNative.passBegin(
                enc.frame(), colorHandles, mips, clearLoadOps, clearRgba,
                targets.shadowDepthTex0().handle(), MetalConst.LOAD_CLEAR, 1.0,
                MetalConst.LOAD_DONT_CARE, 0, res, res
            );
            if (passEnc != 0L) {
                if (PROFILE_ENABLED) profRenderPasses++;
                try {
                    MetalRenderPipeline p = pass.metalPipeline();
                    uniforms.renderStage = 8; // MC_RENDER_STAGE_TERRAIN_SOLID
                    bindTerrainPassCommon(enc, passEnc, pass, terrain, res, res, shadowSolidCullMode, true, forbiddenReadHandles);
                    // Use no-discard PSO for opaque SOLID shadow casters so Apple Silicon HSR runs at full speed!
                    boolean switchedShadowHsr = false;
                    if (pass.noDiscardPso() != null) {
                        MetalRenderPipeline hsr = pass.noDiscardPso();
                        MetalNative.passSetPipeline(passEnc, hsr.psoHandle(), hsr.depthStateHandle(), shadowSolidCullMode, false, false, 0f, 0f, false);
                        switchedShadowHsr = true;
                    }
                    drawTerrainBatches(passEnc, sSolid);
                    if (!sCutout.isEmpty()) {
                        // Cutout foliage/leaves/grass/torches require discard-enabled PSO, double-sided shadow casting,
                        // and exact MC_RENDER_STAGE_TERRAIN_CUTOUT so shadow.vsh voxelization identifies cutout emitters!
                        uniforms.renderStage = 10; // MC_RENDER_STAGE_TERRAIN_CUTOUT
                        var layout = compiled.uniformLayout();
                        int uboStages = compiled.uboStageMask();
                        if (uboStages != 0 && !layout.fields().isEmpty()) {
                            var mappedUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
                            uniforms.packInto(layout, mappedUbo.data(), true);
                            MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();
                            MetalNative.passBindBuffer(passEnc, uboStages, 0, uboBuf.handle(), mappedUbo.slice().offset());
                        }
                        if (switchedShadowHsr || shadowSolidCullMode != MetalConst.CULL_NONE) {
                            MetalNative.passSetPipeline(passEnc, p.psoHandle(), p.depthStateHandle(), MetalConst.CULL_NONE, false, false, 0f, 0f, false);
                        }
                        drawTerrainBatches(passEnc, sCutout);
                    }
                    if (shadowEntitiesPass != null) {
                        drawShadowEntitiesInsidePass(
                            enc, passEnc, shadowEntitiesPass, captureVertexPool,
                            worldOpaqueDraws, playerShadowDraws, terrain, res, forbiddenReadHandles
                        );
                    }
                } finally {
                    MetalNative.passEnd(passEnc);
                }
            }

            // Translucent shadow pass (water/stained glass -> shadowtex0 + shadowcolor0/1).
            // When empty, skip the 2048x2048 depth copy and bind shadowtex0 directly for shadowtex1!
            if (!sTrans.isEmpty()) {
                shadowHasTranslucentThisFrame = true;
                enc.copyTextureToTexture(targets.shadowDepthTex0(), targets.shadowDepthTex1(), 0, 0, 0, 0, 0, res, res);
                if (PROFILE_ENABLED) profTextureCopies++;

                long transEnc = MetalNative.passBegin(
                    enc.frame(), colorHandles, mips, preserveLoadOps, clearRgba,
                    targets.shadowDepthTex0().handle(), MetalConst.LOAD_LOAD, 1.0,
                    MetalConst.LOAD_DONT_CARE, 0, res, res
                );
                if (transEnc != 0L) {
                    if (PROFILE_ENABLED) profRenderPasses++;
                    try {
                        uniforms.renderStage = 17; // MC_RENDER_STAGE_TERRAIN_TRANSLUCENT
                        bindTerrainPassCommon(enc, transEnc, pass, terrain, res, res, MetalConst.CULL_NONE, true, forbiddenReadHandles);
                        drawTerrainBatches(transEnc, sTrans);
                    } finally {
                        MetalNative.passEnd(transEnc);
                    }
                }
            }
        } finally {
            renderingShadowPass = false;
            uniforms.renderStage = 0;
        }
    }

    /**
     * Merges {@code SOLID} and {@code CUTOUT} opaque terrain batches into a single Apple Silicon
     * TBDR MRT render pass when both share the same compiled {@code gbuffers_terrain} pipeline,
     * eliminating an entire 5-MRT tile-memory store/load roundtrip every frame.
     */
    /**
     * Merges tile-memory clear, {@code SOLID} (HSR no-discard), {@code CUTOUT}, and Early-Z
     * {@code COMPARE_EQUAL} {@code gbuffers_skybasic}/{@code gbuffers_skytextured} into a single
     * Apple Silicon TBDR MRT render pass, eliminating 3 render passes and {@code colortex0} RAM reload.
     */
    private void runMergedOpaqueTerrainGbufferPass(
        MetalCommandEncoder enc,
        TerrainPass pass,
        TerrainDrawFrame terrain,
        List<TerrainDrawFrame.Batch> solidBatches,
        List<TerrainDrawFrame.Batch> cutoutBatches,
        Set<Integer> clearTargetsInPass,
        boolean clearDepthInPass,
        boolean drawMergedSky
    ) {
        boolean hasSolid = solidBatches != null && !solidBatches.isEmpty();
        boolean hasCutout = cutoutBatches != null && !cutoutBatches.isEmpty();
        if (pass == null || (!hasSolid && !hasCutout && !drawMergedSky)) return;

        preparePassMipmaps(enc, pass.requestedMipmaps());
        int w = targets.width();
        int h = targets.height();
        var compiled = pass.compiled();
        int[] drawBufs = compiled.drawBuffers();
        int count = Math.min(8, Math.max(1, drawBufs != null ? drawBufs.length : 1));

        long[] colorHandles = new long[count];
        int[] mips = new int[count];
        int[] loadOps = new int[count];
        float[] clearRgba = new float[count * 4];
        Set<Long> activeAttachmentHandles = scratchForbiddenReads;
        activeAttachmentHandles.clear();
        activeAttachmentHandles.add(targets.depthTex0().handle());
        for (int i = 0; i < count; i++) {
            int idx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
            MetalTexture dst = targets.readColorTarget(idx);
            colorHandles[i] = dst.handle();
            if (idx == 0 && drawMergedSky && clearDepthInPass) {
                // Every pixel will be written by either opaque terrain (depth < 1) or fullscreen skyBasic (depth == 1).
                loadOps[i] = MetalConst.LOAD_DONT_CARE;
            } else if (clearTargetsInPass != null && clearTargetsInPass.contains(idx)) {
                loadOps[i] = MetalConst.LOAD_CLEAR;
                if (idx == 0) {
                    clearRgba[i * 4 + 0] = uniforms.skyColor.x;
                    clearRgba[i * 4 + 1] = uniforms.skyColor.y;
                    clearRgba[i * 4 + 2] = uniforms.skyColor.z;
                    clearRgba[i * 4 + 3] = 1.0f;
                } else {
                    float[] cc = targets.clearColor(idx);
                    clearRgba[i * 4 + 0] = cc[0];
                    clearRgba[i * 4 + 1] = cc[1];
                    clearRgba[i * 4 + 2] = cc[2];
                    clearRgba[i * 4 + 3] = cc[3];
                }
            } else {
                loadOps[i] = MetalConst.LOAD_LOAD;
            }
            activeAttachmentHandles.add(dst.handle());
        }

        long passEnc = MetalNative.passBegin(
            enc.frame(), colorHandles, mips, loadOps, clearRgba,
            targets.depthTex0().handle(), clearDepthInPass ? MetalConst.LOAD_CLEAR : MetalConst.LOAD_LOAD, 1.0,
            MetalConst.LOAD_DONT_CARE, 0, w, h
        );
        if (passEnc == 0L) {
            throw new IllegalStateException("Failed to open merged Metal terrain G-buffer pass for " + pass.name());
        }
        if (PROFILE_ENABLED) profRenderPasses++;
        try {
            if (hasSolid) {
                uniforms.renderStage = 8; // MC_RENDER_STAGE_TERRAIN_SOLID
                bindTerrainPassCommon(enc, passEnc, pass, terrain, w, h, MetalConst.CULL_BACK, false, activeAttachmentHandles);
                // Switch to no-discard PSO so Apple Silicon Hardware HSR runs at 100% speed for all solid terrain!
                if (pass.noDiscardPso() != null) {
                    MetalRenderPipeline hsr = pass.noDiscardPso();
                    MetalNative.passSetPipeline(passEnc, hsr.psoHandle(), hsr.depthStateHandle(), MetalConst.CULL_BACK, false, false, 0f, 0f, false);
                }
                drawTerrainBatches(passEnc, solidBatches);
            }
            if (hasCutout) {
                uniforms.renderStage = 10; // MC_RENDER_STAGE_TERRAIN_CUTOUT
                if (!hasSolid) {
                    bindTerrainPassCommon(enc, passEnc, pass, terrain, w, h, MetalConst.CULL_BACK, false, activeAttachmentHandles);
                } else {
                    var layout = compiled.uniformLayout();
                    int uboStages = compiled.uboStageMask();
                    if (uboStages != 0 && !layout.fields().isEmpty()) {
                        var mappedUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
                        uniforms.packInto(layout, mappedUbo.data(), false);
                        MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();
                        MetalNative.passBindBuffer(passEnc, uboStages, 0, uboBuf.handle(), mappedUbo.slice().offset());
                    }
                    if (pass.noDiscardPso() != null) {
                        MetalRenderPipeline p = pass.metalPipeline();
                        MetalNative.passSetPipeline(passEnc, p.psoHandle(), p.depthStateHandle(), MetalConst.CULL_BACK, false, false, 0f, 0f, false);
                    }
                }
                drawTerrainBatches(passEnc, cutoutBatches);
            }
            if (drawMergedSky && skyBasicInTerrainPso != null) {
                drawSkyInsideTerrainPass(enc, passEnc, terrain, w, h, activeAttachmentHandles);
            }
        } finally {
            MetalNative.passEnd(passEnc);
        }

        for (int i = 0; i < count; i++) {
            int idx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
            targets.markMipmapDirty(idx);
        }
    }

    /**
     * Renders {@code gbuffers_skybasic} and {@code gbuffers_skytextured} directly inside the terrain
     * TBDR encoder using viewport depth {@code [1.0, 1.0]} + {@code COMPARE_EQUAL} so Apple Silicon
     * Hardware Early-Z kills all terrain-covered sky pixels before running a single sky fragment cycle.
     */
    private void drawSkyInsideTerrainPass(
        MetalCommandEncoder enc,
        long passEnc,
        TerrainDrawFrame terrain,
        int w,
        int h,
        Set<Long> forbiddenReadHandles
    ) {
        int stages = MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT;
        MetalNative.passSetViewport(passEnc, 0, 0, w, h, 1.0, 1.0);
        MetalNative.passSetScissor(passEnc, 0, 0, w, h);

        // 1. gbuffers_skybasic (fullscreen quad mapped to exact depth 1.0 via viewport)
        var sbComp = skyBasicPass.compiled();
        var sbLayout = sbComp.uniformLayout();
        uniforms.renderStage = 1; // MC_RENDER_STAGE_SKY
        MetalNative.passSetPipeline(
            passEnc, skyBasicInTerrainPso.psoHandle(), skyBasicInTerrainPso.depthStateHandle(),
            MetalConst.CULL_NONE, true, false, 0f, 0f, false
        );
        int sbUboStages = sbComp.uboStageMask();
        long sbUboHandle = 0L;
        long sbUboOff = 0L;
        if (sbUboStages != 0 && !sbLayout.fields().isEmpty()) {
            var mappedUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, sbLayout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
            uniforms.packInto(sbLayout, mappedUbo.data(), false);
            sbUboHandle = ((MetalBuffer) mappedUbo.slice().buffer()).handle();
            sbUboOff = mappedUbo.slice().offset();
        }
        bindSsbosForGraphicsPass(passEnc, sbComp);
        bindResolvedSamplersBatched(
            passEnc, sbUboStages, sbUboHandle, sbUboOff, skyBasicPass.resolvedSamplers(),
            terrain, 0L, 0L, false, false, forbiddenReadHandles
        );
        MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 6, 1, 0);

        // 2. gbuffers_skytextured (sun & moon additive quads on sky pixels depth == 1.0 — Overworld only)
        if (!"world0".equals(dimension)) return;
        TerrainDrawFrame.CelestialSprites cel = terrain.celestials();
        if (skyTexturedPass == null || skyTexturedInTerrainPso == null || cel == null || cel.atlasTexHandle() == 0L) {
            return;
        }
        boolean drawSun = activeProperties == null || activeProperties.sunEnabled();
        boolean drawMoon = activeProperties == null || activeProperties.moonEnabled();
        if (!drawSun && !drawMoon) return;

        var mappedVb = enc.transientMemory().allocateGpuMapped(12L * 64L, 256L, GpuBuffer.USAGE_VERTEX);
        ByteBuffer vbData = mappedVb.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        Matrix4f sunMat = tmpSkySunMat.identity()
            .rotateY((float) Math.toRadians(-90.0))
            .rotateZ((float) Math.toRadians(sunPathRotation))
            .rotateX(cel.sunAngleRad());
        writeCelestialQuad(vbData, 0, sunMat, 100.0f, 30.0f, cel.sunU0(), cel.sunV0(), cel.sunU1(), cel.sunV1(), cel.rainAlpha());

        Matrix4f moonMat = tmpSkyMoonMat.identity()
            .rotateY((float) Math.toRadians(-90.0))
            .rotateZ((float) Math.toRadians(sunPathRotation))
            .rotateX(cel.moonAngleRad());
        writeCelestialQuad(vbData, 6 * 64, moonMat, 100.0f, 20.0f, cel.moonU0(), cel.moonV0(), cel.moonU1(), cel.moonV1(), cel.rainAlpha());
        MetalBuffer vbBuf = (MetalBuffer) mappedVb.slice().buffer();

        var stComp = skyTexturedPass.compiled();
        var stLayout = stComp.uniformLayout();
        int stUboStages = stComp.uboStageMask();
        MetalNative.passSetPipeline(
            passEnc, skyTexturedInTerrainPso.psoHandle(), skyTexturedInTerrainPso.depthStateHandle(),
            MetalConst.CULL_NONE, false, false, 0f, 0f, true
        );
        MetalNative.passSetVertexBuffer(passEnc, MetalConst.VERTEX_BUFFER_BASE, vbBuf.handle(), mappedVb.slice().offset());
        bindSsbosForGraphicsPass(passEnc, stComp);
        bindResolvedSamplersBatched(
            passEnc, 0, 0L, 0L, skyTexturedPass.resolvedSamplers(),
            terrain, cel.atlasTexHandle(), 0L, false, false, forbiddenReadHandles
        );
        if (drawSun) {
            if (stUboStages != 0 && !stLayout.fields().isEmpty()) {
                var sunUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, stLayout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
                uniforms.renderStage = 4; // MC_RENDER_STAGE_SUN
                uniforms.packInto(stLayout, sunUbo.data(), false);
                MetalNative.passBindBuffer(passEnc, stUboStages, 0, ((MetalBuffer) sunUbo.slice().buffer()).handle(), sunUbo.slice().offset());
            }
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 6, 1, 0);
        }
        if (drawMoon) {
            if (stUboStages != 0 && !stLayout.fields().isEmpty()) {
                var moonUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, stLayout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
                uniforms.renderStage = 5; // MC_RENDER_STAGE_MOON
                uniforms.packInto(stLayout, moonUbo.data(), false);
                MetalNative.passBindBuffer(passEnc, stUboStages, 0, ((MetalBuffer) moonUbo.slice().buffer()).handle(), moonUbo.slice().offset());
            }
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 6, 6, 1, 0);
        }
    }

    private void runTerrainGbufferPass(
        MetalCommandEncoder enc,
        TerrainPass pass,
        TerrainDrawFrame terrain,
        List<TerrainDrawFrame.Batch> batches,
        int cullMode
    ) {
        if (pass == null || batches == null || batches.isEmpty()) return;
        preparePassMipmaps(enc, pass.requestedMipmaps());
        int w = targets.width();
        int h = targets.height();
        var compiled = pass.compiled();
        int[] drawBufs = compiled.drawBuffers();
        int count = Math.min(8, Math.max(1, drawBufs != null ? drawBufs.length : 1));
        boolean[] selfRead = pass.selfReadSlots();

        long[] colorHandles = new long[count];
        int[] mips = new int[count];
        int[] loadOps = new int[count];
        float[] clearRgba = new float[count * 4];
        Set<Long> activeAttachmentHandles = new HashSet<>();
        activeAttachmentHandles.add(targets.depthTex0().handle());

        for (int i = 0; i < count; i++) {
            int idx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
            MetalTexture dst;
            if (i < selfRead.length && selfRead[i]) {
                MetalTexture src = targets.readColorTarget(idx);
                dst = targets.writeColorTarget(idx);
                // Only ping-pong attachments that are genuinely both read and written by this pass!
                enc.copyTextureToTexture(src, dst, 0, 0, 0, 0, 0, w, h);
                if (PROFILE_ENABLED) profTextureCopies++;
            } else {
                dst = targets.readColorTarget(idx);
            }
            colorHandles[i] = dst.handle();
            loadOps[i] = MetalConst.LOAD_LOAD;
            activeAttachmentHandles.add(dst.handle());
        }

        long passEnc = MetalNative.passBegin(
            enc.frame(), colorHandles, mips, loadOps, clearRgba,
            targets.depthTex0().handle(), MetalConst.LOAD_LOAD, 1.0,
            MetalConst.LOAD_DONT_CARE, 0, w, h
        );
        if (passEnc == 0L) {
            throw new IllegalStateException("Failed to open Metal terrain G-buffer pass for " + pass.name());
        }
        if (PROFILE_ENABLED) profRenderPasses++;
        try {
            bindTerrainPassCommon(enc, passEnc, pass, terrain, w, h, cullMode, false, activeAttachmentHandles);
            drawTerrainBatches(passEnc, batches);
        } finally {
            MetalNative.passEnd(passEnc);
        }

        for (int i = 0; i < count; i++) {
            int idx = (drawBufs != null && i < drawBufs.length && drawBufs[i] >= 0) ? drawBufs[i] : 0;
            if (i < selfRead.length && selfRead[i]) {
                targets.flipColorTarget(idx);
            }
            targets.markMipmapDirty(idx);
        }
    }

    private void bindTerrainPassCommon(
        MetalCommandEncoder enc,
        long passEnc,
        TerrainPass pass,
        TerrainDrawFrame terrain,
        int w,
        int h,
        int cullMode,
        boolean isShadow,
        Set<Long> forbiddenReadHandles
    ) {
        var compiled = pass.compiled();
        var layout = compiled.uniformLayout();
        var mappedUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
        uniforms.packInto(layout, mappedUbo.data(), isShadow);
        MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();

        MetalRenderPipeline p = pass.metalPipeline();
        // flipY = true turns OpenGL CCW front faces into Metal CW front faces (frontCcw = false).
        MetalNative.passSetPipeline(passEnc, p.psoHandle(), p.depthStateHandle(), cullMode, false, false, 0f, 0f, false);
        MetalNative.passSetViewport(passEnc, 0, 0, w, h, 0.0, 1.0);
        MetalNative.passSetScissor(passEnc, 0, 0, w, h);

        MetalBuffer infosBuf = isShadow ? terrain.effectiveShadowInfos() : terrain.chunkSectionInfos();
        long infosOff = isShadow ? terrain.effectiveShadowInfosOffset() : terrain.chunkSectionInfosOffset();
        MetalNative.passSetVertexBuffer(passEnc, MetalConst.VERTEX_BUFFER_BASE, infosBuf.handle(), infosOff);

        int uboStages = compiled.uboStageMask();
        long uboHandle = (uboStages != 0 && !layout.fields().isEmpty()) ? uboBuf.handle() : 0L;
        long uboOff = uboHandle != 0L ? mappedUbo.slice().offset() : 0L;
        bindSsbosForGraphicsPass(passEnc, compiled);
        bindResolvedSamplersBatched(
            passEnc, uboStages, uboHandle, uboOff, pass.resolvedSamplers(),
            terrain, 0L, 0L, false, false, forbiddenReadHandles
        );
    }

    private void drawTerrainBatches(long passEnc, List<TerrainDrawFrame.Batch> batches) {
        long lastBoundVb = 0L;
        long lastBoundOff = -1L;
        for (TerrainDrawFrame.Batch b : batches) {
            if (b.drawCount() <= 0 || b.vertexBuffer() == null || b.indexBuffer() == null || b.indirectBuffer() == null) {
                continue;
            }
            long vbHandle = b.vertexBuffer().handle();
            long vbOff = b.vertexBufferOffset();
            if (vbHandle != lastBoundVb || vbOff != lastBoundOff) {
                // Direct Apple Silicon L1-cached device const uint4* buffer bind (replaces 10 texture_buffer
                // texelFetches per vertex with direct SIMD vector memory loads and zero MTLTexture views!).
                MetalNative.passBindBuffer(
                    passEnc, MetalConst.STAGE_VERTEX, GlslCompatibilityTransformer.TERRAIN_VERTEX_BUFFER_BINDING,
                    vbHandle, vbOff
                );
                lastBoundVb = vbHandle;
                lastBoundOff = vbOff;
            }
            MetalNative.passDrawIndexedIndirect(
                passEnc,
                MetalConst.PRIM_TRIANGLE,
                b.indexType(),
                b.indexBuffer().handle(),
                b.indexBufferOffset(),
                b.indirectBuffer().handle(),
                b.indirectOffset(),
                b.drawCount(),
                20
            );
        }
    }

    private void runEntityDepthOverlay(
        MetalCommandEncoder enc,
        MetalTexture sceneColor,
        MetalTexture sceneDepth,
        MetalTexture dstColor0,
        MetalTexture dstDepth0,
        boolean reversedZDepth
    ) {
        int w = dstColor0.getWidth(0);
        int h = dstColor0.getHeight(0);
        int cFmt = dstColor0.metalFormat();
        int dFmt = dstDepth0.metalFormat();
        long key = ((long) cFmt << 32) | (dFmt & 0xFFFFFFFFL);
        MetalRenderPipeline pso = entityOverlayPipelines.computeIfAbsent(key, k ->
            MetalRenderPipeline.compileFromMsl(
                device, "iridis_entity_overlay_" + cFmt + "_" + dFmt,
                ENTITY_OVERLAY_MSL, "overlay_vs", ENTITY_OVERLAY_MSL, "overlay_fs",
                new int[] { cFmt }, dFmt, true, MetalConst.COMPARE_LESS, MetalConst.CULL_NONE,
                MetalConst.MATH_RELAXED
            )
        );
        var ubo = enc.transientMemory().allocateGpuMapped(16L, 256L, GpuBuffer.USAGE_UNIFORM);
        ByteBuffer buf = ubo.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        // Iris G-buffer colortex0 carries gamma-encoded color through gbuffers/deferred (even when
        // formatted as R11F_G11F_B10F); composite passes perform linearization themselves.
        buf.putFloat(0, 0.0f);
        buf.putFloat(4, reversedZDepth ? 1.0f : 0.0f);
        buf.putFloat(8, 0.0f);
        buf.putFloat(12, 0.0f);
        MetalBuffer uboBuf = (MetalBuffer) ubo.slice().buffer();

        scratchColorHandles[0] = dstColor0.handle();
        scratchColorMips[0] = 0;
        scratchColorLoads[0] = MetalConst.LOAD_LOAD;
        long passEnc = MetalNative.passBeginEx(
            enc.frame(), 1, scratchColorHandles, scratchColorMips, scratchColorLoads, null, scratchClearRgba,
            dstDepth0.handle(), MetalConst.LOAD_LOAD, MetalConst.STORE_STORE, 1.0,
            MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, w, h, false
        );
        if (passEnc == 0L) return;
        try {
            MetalNative.passSetPipeline(passEnc, pso.psoHandle(), pso.depthStateHandle(), MetalConst.CULL_NONE, false, false, 0f, 0f, false);
            MetalNative.passSetViewport(passEnc, 0, 0, w, h, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, w, h);
            MetalNative.passBindBuffer(passEnc, MetalConst.STAGE_FRAGMENT, 0, uboBuf.handle(), ubo.slice().offset());
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, sceneColor.handle());
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 1, sceneDepth.handle());
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private void copyColorWithConversion(MetalCommandEncoder enc, MetalTexture src, MetalTexture dst, boolean flipY) {
        int sw = src.getWidth(0);
        int sh = src.getHeight(0);
        int dw = dst.getWidth(0);
        int dh = dst.getHeight(0);
        if (!flipY && sw == dw && sh == dh && src.metalFormat() == dst.metalFormat()) {
            enc.copyTextureToTexture(src, dst, 0, 0, 0, 0, 0, dw, dh);
            return;
        }
        Map<Integer, MetalRenderPipeline> cache = flipY ? copyFlipPipelines : copyPipelines;
        String fsEntry = flipY ? "copy_flip_y_fs" : "copy_fs";
        String label = flipY ? "iridis_scene_copy_flipy_" : "iridis_scene_copy_";
        MetalRenderPipeline pso = cache.computeIfAbsent(dst.metalFormat(), fmt ->
            MetalRenderPipeline.compileFromMsl(
                device, label + fmt, SCENE_COPY_MSL, "copy_vs", SCENE_COPY_MSL, fsEntry,
                new int[] { fmt }, MetalConst.FMT_INVALID, false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE,
                MetalConst.MATH_RELAXED
            )
        );
        scratchColorHandles[0] = dst.handle();
        scratchColorMips[0] = 0;
        scratchColorLoads[0] = MetalConst.LOAD_DONT_CARE;
        long passEnc = MetalNative.passBeginEx(
            enc.frame(), 1, scratchColorHandles, scratchColorMips, scratchColorLoads, null, scratchClearRgba,
            0L, MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 1.0,
            MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, dw, dh, false
        );
        try {
            MetalNative.passSetPipeline(passEnc, pso.psoHandle(), pso.depthStateHandle(), MetalConst.CULL_NONE, false, false, 0f, 0f, false);
            MetalNative.passSetViewport(passEnc, 0, 0, dw, dh, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, dw, dh);
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, src.handle());
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private void copyDepthWithScale(MetalCommandEncoder enc, MetalTexture src, MetalTexture dst, boolean reversedZDepth, boolean flipY) {
        int sw = src.getWidth(0);
        int sh = src.getHeight(0);
        int dw = dst.getWidth(0);
        int dh = dst.getHeight(0);
        if (!reversedZDepth && !flipY && sw == dw && sh == dh && src.metalFormat() == dst.metalFormat()) {
            enc.copyTextureToTexture(src, dst, 0, 0, 0, 0, 0, dw, dh);
            return;
        }
        Map<Integer, MetalRenderPipeline> cache = reversedZDepth
            ? depthCopyReversedPipelines
            : (flipY ? depthCopyFlipPipelines : depthCopyPipelines);
        String fsEntry = reversedZDepth ? "copy_depth_rev_fs" : (flipY ? "copy_depth_flip_fs" : "copy_depth_fs");
        String labelPrefix = reversedZDepth ? "iridis_depth_rev_copy_" : (flipY ? "iridis_depth_flip_copy_" : "iridis_depth_copy_");
        MetalRenderPipeline pso = cache.computeIfAbsent(dst.metalFormat(), fmt ->
            MetalRenderPipeline.compileFromMsl(
                device, labelPrefix + fmt, DEPTH_COPY_MSL, "copy_vs", DEPTH_COPY_MSL, fsEntry,
                new int[0], fmt, true, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE,
                MetalConst.MATH_RELAXED
            )
        );
        long passEnc = MetalNative.passBeginEx(
            enc.frame(), 0, null, null, null, null, null,
            dst.handle(), MetalConst.LOAD_DONT_CARE, MetalConst.STORE_STORE, 1.0,
            MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, dw, dh, false
        );
        try {
            MetalNative.passSetPipeline(passEnc, pso.psoHandle(), pso.depthStateHandle(), MetalConst.CULL_NONE, false, false, 0f, 0f, false);
            MetalNative.passSetViewport(passEnc, 0, 0, dw, dh, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, dw, dh);
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, src.handle());
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private void seedViewSpaceNormals(MetalCommandEncoder enc, MetalTexture depthTex, MetalTexture dstNormalTex) {
        if (depthTex == null || dstNormalTex == null) return;
        int w = dstNormalTex.getWidth(0);
        int h = dstNormalTex.getHeight(0);
        MetalRenderPipeline pso = normalSeedPipelines.computeIfAbsent(dstNormalTex.metalFormat(), fmt ->
            MetalRenderPipeline.compileFromMsl(
                device, "iridis_normal_seed_" + fmt, NORMAL_SEED_MSL, "seed_vs", NORMAL_SEED_MSL, "seed_fs",
                new int[] { fmt }, MetalConst.FMT_INVALID, false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE,
                MetalConst.MATH_RELAXED
            )
        );
        var ubo = enc.transientMemory().allocateGpuMapped(80L, 256L, GpuBuffer.USAGE_UNIFORM);
        ByteBuffer buf = ubo.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        uniforms.projectionInverse.get(0, buf);
        buf.putFloat(64, 1.0f / Math.max(1, w));
        buf.putFloat(68, 1.0f / Math.max(1, h));
        buf.putFloat(72, 0f);
        buf.putFloat(76, 0f);
        MetalBuffer uboBuf = (MetalBuffer) ubo.slice().buffer();

        scratchColorHandles[0] = dstNormalTex.handle();
        scratchColorMips[0] = 0;
        scratchColorLoads[0] = MetalConst.LOAD_DONT_CARE;
        long passEnc = MetalNative.passBeginEx(
            enc.frame(), 1, scratchColorHandles, scratchColorMips, scratchColorLoads, null, scratchClearRgba,
            0L, MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 1.0,
            MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, w, h, false
        );
        try {
            MetalNative.passSetPipeline(passEnc, pso.psoHandle(), pso.depthStateHandle(), MetalConst.CULL_NONE, false, false, 0f, 0f, false);
            MetalNative.passSetViewport(passEnc, 0, 0, w, h, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, w, h);
            MetalNative.passBindBuffer(passEnc, MetalConst.STAGE_FRAGMENT, 0, uboBuf.handle(), ubo.slice().offset());
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, depthTex.handle());
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private void encodeMotionVectorsAndReactiveMask(
        MetalCommandEncoder enc,
        MetalTexture depth0Tex,
        MetalTexture depth1Tex,
        MetalTexture motionOut,
        MetalTexture reactiveOut,
        int w,
        int h,
        float camDeltaX,
        float camDeltaY,
        float camDeltaZ,
        boolean resetHistory
    ) {
        if (motionVectorPipeline == null) {
            motionVectorPipeline = MetalRenderPipeline.compileFromMsl(
                device, "iridis_mfx_motion_vectors",
                MOTION_VECTOR_MSL, "mv_vs", MOTION_VECTOR_MSL, "mv_fs",
                new int[] { MetalConst.FMT_RG16_FLOAT, MetalConst.FMT_R8_UNORM },
                MetalConst.FMT_INVALID, false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE,
                MetalConst.MATH_RELAXED
            );
        }
        tmpMvCurrToWorld.set(uniforms.modelViewInverse).mul(uniforms.unjitteredProjectionInverse);
        tmpMvPrevWorldToClip.set(uniforms.previousUnjitteredProjection).mul(uniforms.previousModelView);
        tmpMvRotA.set(uniforms.previousModelView).m30(0f).m31(0f).m32(0f);
        tmpMvRotB.set(uniforms.modelViewInverse).m30(0f).m31(0f).m32(0f);
        tmpMvSkyReproj.set(uniforms.previousUnjitteredProjection).mul(tmpMvRotA).mul(tmpMvRotB).mul(uniforms.unjitteredProjectionInverse);

        var ubo = enc.transientMemory().allocateGpuMapped(224L, 256L, GpuBuffer.USAGE_UNIFORM);
        ByteBuffer buf = ubo.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        tmpMvCurrToWorld.get(0, buf);
        tmpMvPrevWorldToClip.get(64, buf);
        tmpMvSkyReproj.get(128, buf);
        buf.putFloat(192, camDeltaX);
        buf.putFloat(196, camDeltaY);
        buf.putFloat(200, camDeltaZ);
        buf.putFloat(204, resetHistory ? 1.0f : 0.0f);
        buf.putFloat(208, (float) w);
        buf.putFloat(212, (float) h);
        buf.putFloat(216, 1.0f / Math.max(1, w));
        buf.putFloat(220, 1.0f / Math.max(1, h));
        MetalBuffer uboBuf = (MetalBuffer) ubo.slice().buffer();

        scratchColorHandles[0] = motionOut.handle();
        scratchColorHandles[1] = reactiveOut.handle();
        scratchColorMips[0] = 0;
        scratchColorMips[1] = 0;
        scratchColorLoads[0] = MetalConst.LOAD_DONT_CARE;
        scratchColorLoads[1] = MetalConst.LOAD_DONT_CARE;
        long passEnc = MetalNative.passBeginEx(
            enc.frame(), 2, scratchColorHandles, scratchColorMips, scratchColorLoads, null, scratchClearRgba,
            0L, MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 1.0,
            MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, w, h, false
        );
        if (passEnc == 0L) return;
        if (PROFILE_ENABLED) profRenderPasses++;
        try {
            MetalNative.passSetPipeline(passEnc, motionVectorPipeline.psoHandle(), motionVectorPipeline.depthStateHandle(),
                MetalConst.CULL_NONE, false, false, 0f, 0f, false);
            MetalNative.passSetViewport(passEnc, 0, 0, w, h, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, w, h);
            MetalNative.passBindBuffer(passEnc, MetalConst.STAGE_FRAGMENT, 0, uboBuf.handle(), ubo.slice().offset());
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, depth0Tex.handle());
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 1,
                depth1Tex != null ? depth1Tex.handle() : depth0Tex.handle());
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private void bindSsbosForGraphicsPass(long passEnc, ShaderPackCompiler.CompiledProgram compiled) {
        if (compiled.ssbos() == null || compiled.ssbos().isEmpty()) return;
        for (GlslCompatibilityTransformer.SsboBinding ssbo : compiled.ssbos()) {
            int sm = ssbo.stageMask() & (MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT);
            if (sm != 0) {
                MetalBuffer buf = targets.ssboBuffer(ssbo.irisIndex());
                MetalNative.passBindBuffer(passEnc, sm, ssbo.metalBinding(), buf.handle(), 0L);
            }
        }
    }

    private void runComputePhase(MetalCommandEncoder enc, ShaderStage.Phase phase, int w, int h, TerrainDrawFrame terrain) {
        for (ComputePass cp : computePasses) {
            if (cp.phase() != phase) continue;
            preparePassMipmaps(enc, cp.requestedMipmaps());
            var compiled = cp.compiled();
            var layout = compiled.uniformLayout();

            int maxBufSlot = 1;
            if (compiled.ssbos() != null) {
                for (var ssbo : compiled.ssbos()) {
                    maxBufSlot = Math.max(maxBufSlot, ssbo.metalBinding() + 1);
                }
            }
            long[] bufHandles = new long[maxBufSlot];
            long[] bufOffsets = new long[maxBufSlot];
            if ((compiled.uboStageMask() & MetalConst.STAGE_COMPUTE) != 0 && !layout.fields().isEmpty()) {
                var mappedUbo = enc.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
                uniforms.packInto(layout, mappedUbo.data(), phase == ShaderStage.Phase.SHADOW_COMPUTE);
                MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();
                bufHandles[0] = uboBuf.handle();
                bufOffsets[0] = mappedUbo.slice().offset();
            }
            if (compiled.ssbos() != null) {
                for (var ssbo : compiled.ssbos()) {
                    if ((ssbo.stageMask() & MetalConst.STAGE_COMPUTE) != 0) {
                        MetalBuffer buf = targets.ssboBuffer(ssbo.irisIndex());
                        bufHandles[ssbo.metalBinding()] = buf.handle();
                        bufOffsets[ssbo.metalBinding()] = 0L;
                    }
                }
            }

            int maxTexSlot = 0;
            for (ResolvedSampler rs : cp.resolvedSamplers()) maxTexSlot = Math.max(maxTexSlot, rs.binding() + 1);
            long[] texHandles = new long[maxTexSlot];
            long[] smpHandles = new long[Math.min(maxTexSlot, MetalConst.MAX_SAMPLERS)];
            for (ResolvedSampler rs : cp.resolvedSamplers()) {
                texHandles[rs.binding()] = resolveOneSamplerTexture(rs, terrain, 0L, 0L, null);
                if (!rs.isImage() && rs.binding() < smpHandles.length) {
                    smpHandles[rs.binding()] = resolveOneSamplerState(rs);
                }
            }

            int lx = Math.max(1, cp.metalPipeline().localSizeX());
            int ly = Math.max(1, cp.metalPipeline().localSizeY());
            int[] wg = compiled.directives().workGroups();
            float[] wgr = compiled.directives().workGroupsRender();
            int gx, gy, gz;
            if (wg != null && wg.length >= 3) {
                gx = Math.max(1, wg[0]);
                gy = Math.max(1, wg[1]);
                gz = Math.max(1, wg[2]);
            } else if (wgr != null && wgr.length >= 2) {
                gx = Math.max(1, (int) Math.ceil((w * wgr[0]) / lx));
                gy = Math.max(1, (int) Math.ceil((h * wgr[1]) / ly));
                gz = 1;
            } else {
                gx = Math.max(1, (w + lx - 1) / lx);
                gy = Math.max(1, (h + ly - 1) / ly);
                gz = 1;
            }
            enc.dispatchCompute(
                cp.metalPipeline(), gx, gy, gz,
                bufHandles, bufOffsets,
                texHandles, smpHandles
            );
        }
    }

    private void runFullscreenPass(
        MetalCommandEncoder encoder,
        FullscreenPass pass,
        MetalTexture explicitOutput,
        TerrainDrawFrame terrain
    ) {
        preparePassMipmaps(encoder, pass.requestedMipmaps());
        var compiled = pass.compiled();
        int[] drawBufs = explicitOutput != null ? null : compiled.drawBuffers();
        int count = explicitOutput != null ? 1 : Math.min(8, Math.max(1, drawBufs.length));

        long[] colorTexHandles = scratchColorHandles;
        int[] mips = scratchColorMips;
        int[] loadOps = scratchColorLoads;
        float[] clearRgba = scratchClearRgba;
        Set<Long> forbiddenReadHandles = scratchForbiddenReads;
        forbiddenReadHandles.clear();

        int w = explicitOutput != null ? explicitOutput.getWidth(0) : targets.width();
        int h = explicitOutput != null ? explicitOutput.getHeight(0) : targets.height();
        int vpW = (explicitOutput == null && pass.scaleX() < 0.999f)
            ? Math.max(1, Math.min(w, (int) Math.ceil(w * pass.scaleX()))) : w;
        int vpH = (explicitOutput == null && pass.scaleY() < 0.999f)
            ? Math.max(1, Math.min(h, (int) Math.ceil(h * pass.scaleY()))) : h;

        boolean preserveOnDiscard = explicitOutput == null && pass.hasDiscard();
        if (explicitOutput != null) {
            colorTexHandles[0] = explicitOutput.handle();
            mips[0] = 0;
            loadOps[0] = MetalConst.LOAD_DONT_CARE;
            forbiddenReadHandles.add(explicitOutput.handle());
        } else {
            for (int i = 0; i < count; i++) {
                int idx = i < drawBufs.length && drawBufs[i] >= 0 ? drawBufs[i] : 0;
                MetalTexture dst = targets.writeColorTarget(idx);
                if (preserveOnDiscard) {
                    MetalTexture src = targets.readColorTarget(idx);
                    encoder.copyTextureToTexture(src, dst, 0, 0, 0, 0, 0, w, h);
                    loadOps[i] = MetalConst.LOAD_LOAD;
                } else {
                    loadOps[i] = MetalConst.LOAD_DONT_CARE;
                }
                mips[i] = 0;
                colorTexHandles[i] = dst.handle();
                forbiddenReadHandles.add(dst.handle());
            }
        }

        // Pack per-pass std140 UBO into transient UMA memory.
        var layout = compiled.uniformLayout();
        int uboStages = compiled.uboStageMask();
        long uboHandle = 0L;
        long uboOff = 0L;
        if (uboStages != 0 && !layout.fields().isEmpty()) {
            var mappedUbo = encoder.transientMemory().allocateGpuMapped(Math.max(16L, layout.totalBytes()), 256L, GpuBuffer.USAGE_UNIFORM);
            uniforms.packInto(layout, mappedUbo.data(), false);
            uboHandle = ((MetalBuffer) mappedUbo.slice().buffer()).handle();
            uboOff = mappedUbo.slice().offset();
        }

        // Use exact scaled subrect (vpW x vpH) as Apple Silicon TBDR renderTargetWidth/Height AND
        // pass vertexReadsGpu so non-vertex-sampling passes overlap Vertex/Tiler with the prior pass's Fragment!
        long passEnc = MetalNative.passBeginEx(
            encoder.frame(), count, colorTexHandles, mips, loadOps, null, clearRgba,
            0L, MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 1.0,
            MetalConst.LOAD_DONT_CARE, MetalConst.STORE_DONT_CARE, 0, vpW, vpH, pass.vertexReadsGpu()
        );
        if (passEnc == 0L) {
            throw new IllegalStateException("Failed to open fullscreen Metal render pass for " + pass.name());
        }
        if (PROFILE_ENABLED) profRenderPasses++;
        try {
            MetalRenderPipeline p = pass.metalPipeline();
            MetalNative.passSetPipeline(passEnc, p.psoHandle(), p.depthStateHandle(), MetalConst.CULL_NONE, true, false, 0f, 0f, false);
            MetalNative.passSetViewport(passEnc, 0, 0, vpW, vpH, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, vpW, vpH);

            bindSsbosForGraphicsPass(passEnc, compiled);
            bindResolvedSamplersBatched(
                passEnc, uboStages, uboHandle, uboOff, pass.resolvedSamplers(),
                terrain, 0L, 0L, false, false, forbiddenReadHandles
            );

            // Fullscreen 2-triangle quad (6 vertices synthesized from gl_VertexIndex).
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 6, 1, 0);
        } finally {
            MetalNative.passEnd(passEnc);
        }

        // Flip written color targets and mark mipmaps dirty (generated lazily only when a later pass requests them!).
        if (explicitOutput == null) {
            for (int i = 0; i < count; i++) {
                int idx = i < drawBufs.length && drawBufs[i] >= 0 ? drawBufs[i] : 0;
                targets.flipColorTarget(idx);
                targets.markMipmapDirty(idx);
                if (idx >= 0 && idx < PackRenderTargets.MAX_COLOR_TARGETS) {
                    phaseWrittenColortexMask |= (1 << idx);
                }
            }
        }
    }

    private ResolvedSampler[] resolveProgramSamplers(
        ShaderPackCompiler.CompiledProgram compiled, Set<Integer> requestedMipmaps
    ) {
        var list = compiled.samplers();
        if (list == null || list.isEmpty()) return new ResolvedSampler[0];
        ResolvedSampler[] out = new ResolvedSampler[list.size()];
        ShaderStage.Phase phase = compiled.phase();
        for (int i = 0; i < list.size(); i++) {
            GlslCompatibilityTransformer.SamplerBinding sb = list.get(i);
            String name = sb.name();
            String glslType = sb.glslType();
            int kind;
            int colIdx = -1;
            String customImgName = null;
            MetalTexture fixedTex = null;

            if (targets.customImageByName(name) != null) {
                kind = SK_CUSTOM_IMG;
                customImgName = name;
            } else if (targets.isAtlasAlias(name)) {
                kind = SK_ATLAS_ALIAS;
            } else {
                MetalTexture stageCustom = targets.stageCustomTexture(phase, name);
                if (stageCustom != null) {
                    kind = SK_STAGE_CUSTOM;
                    fixedTex = stageCustom;
                    colIdx = ShaderDirectives.parseColortexIndex(name);
                } else {
                    switch (name) {
                        case "tex", "gtexture", "texture" -> kind = SK_TEX;
                        case "lightmap" -> kind = SK_LIGHTMAP;
                        case "normals" -> kind = SK_NORMALS;
                        case "specular" -> kind = SK_SPECULAR;
                        case "depthtex0", "depthtex2" -> kind = SK_DEPTH0;
                        case "depthtex1" -> kind = SK_DEPTH1;
                        case "shadow", "shadowtex0" -> kind = SK_SHADOW0;
                        case "watershadow", "shadowtex1" -> kind = SK_SHADOW1;
                        case "shadowcolor", "shadowcolor0" -> kind = SK_SHADOWCOLOR0;
                        case "shadowcolor1" -> kind = SK_SHADOWCOLOR1;
                        case "noisetex" -> kind = SK_NOISE;
                        default -> {
                            colIdx = ShaderDirectives.parseColortexIndex(name);
                            kind = colIdx >= 0 ? SK_COLORTEX : SK_DEFAULT_WHITE;
                        }
                    }
                }
            }

            long fixedSmp = 0L;
            long altSmp = 0L;
            if (!sb.isImage() && sb.binding() < MetalConst.MAX_SAMPLERS) {
                if (glslType.contains("Shadow")) {
                    fixedSmp = shadowCompareSampler.handle();
                } else if (glslType.startsWith("usampler") || glslType.startsWith("isampler")) {
                    fixedSmp = nearestClampSampler.handle();
                } else if (kind == SK_CUSTOM_IMG) {
                    ShaderProperties.CustomImageDecl decl = targets.customImageDecl(name);
                    fixedSmp = (decl != null && ShaderDirectives.isIntegerMetalFormat(decl.metalFormat()))
                        ? nearestClampSampler.handle()
                        : linearClampNoMipSampler.handle();
                } else if (kind == SK_STAGE_CUSTOM) {
                    fixedSmp = linearRepeatSampler.handle();
                    altSmp = (colIdx >= 0 && requestedMipmaps != null && requestedMipmaps.contains(colIdx))
                        ? linearClampMipSampler.handle()
                        : linearClampNoMipSampler.handle();
                } else if (kind == SK_NOISE) {
                    fixedSmp = linearRepeatSampler.handle();
                } else if (kind == SK_DEPTH0 || kind == SK_DEPTH1 || kind == SK_SHADOW0 || kind == SK_SHADOW1) {
                    fixedSmp = nearestClampSampler.handle();
                } else if (kind == SK_TEX || kind == SK_NORMALS || kind == SK_SPECULAR || kind == SK_ATLAS_ALIAS) {
                    fixedSmp = atlasSampler.handle();
                } else if (kind == SK_COLORTEX && requestedMipmaps != null && requestedMipmaps.contains(colIdx)) {
                    fixedSmp = linearClampMipSampler.handle();
                } else {
                    fixedSmp = linearClampNoMipSampler.handle();
                }
                if (altSmp == 0L) altSmp = fixedSmp;
            }
            out[i] = new ResolvedSampler(
                kind, colIdx, sb.binding(), sb.stageMask(), sb.isImage(),
                customImgName, fixedTex, fixedSmp, altSmp
            );
        }
        return out;
    }

    private long resolveOneSamplerTexture(
        ResolvedSampler rs,
        TerrainDrawFrame terrain,
        long texOverride,
        long lightmapOverride,
        Set<Long> forbiddenReadHandles
    ) {
        long handle;
        switch (rs.kind()) {
            case SK_CUSTOM_IMG -> {
                MetalTexture ci = targets.customImageByName(rs.customImgName());
                handle = ci != null ? ci.handle() : targets.defaultWhiteTex().handle();
            }
            case SK_ATLAS_ALIAS -> handle = (terrain != null && terrain.blocksAtlasTexHandle() != 0L)
                ? terrain.blocksAtlasTexHandle() : targets.defaultWhiteTex().handle();
            case SK_STAGE_CUSTOM -> {
                int ci = rs.colortexIdx();
                if (ci >= 0 && ci < PackRenderTargets.MAX_COLOR_TARGETS
                    && (phaseWrittenColortexMask & (1 << ci)) != 0) {
                    handle = targets.readColorTarget(ci).handle();
                } else {
                    handle = rs.fixedTex().handle();
                }
            }
            case SK_TEX -> {
                if (texOverride != 0L) {
                    handle = texOverride;
                } else {
                    handle = (terrain != null && terrain.blocksAtlasTexHandle() != 0L)
                        ? terrain.blocksAtlasTexHandle() : targets.defaultWhiteTex().handle();
                }
            }
            case SK_LIGHTMAP -> {
                if (lightmapOverride != 0L) {
                    handle = lightmapOverride;
                } else {
                    handle = (terrain != null && terrain.lightmapTexHandle() != 0L)
                        ? terrain.lightmapTexHandle() : targets.defaultWhiteTex().handle();
                }
            }
            case SK_NORMALS -> handle = (terrain != null && terrain.normalAtlasTexHandle() != 0L)
                ? terrain.normalAtlasTexHandle() : targets.defaultNormalTex().handle();
            case SK_SPECULAR -> handle = (terrain != null && terrain.specularAtlasTexHandle() != 0L)
                ? terrain.specularAtlasTexHandle() : targets.defaultSpecularTex().handle();
            case SK_DEPTH0 -> handle = targets.depthTex0().handle();
            case SK_DEPTH1 -> handle = targets.depthTex1().handle();
            case SK_SHADOW0 -> handle = targets.shadowDepthTex0().handle();
            case SK_SHADOW1 -> handle = shadowHasTranslucentThisFrame
                ? targets.shadowDepthTex1().handle() : targets.shadowDepthTex0().handle();
            case SK_SHADOWCOLOR0 -> handle = targets.shadowColorTex0().handle();
            case SK_SHADOWCOLOR1 -> handle = targets.shadowColorTex1().handle();
            case SK_NOISE -> handle = targets.noiseTex().handle();
            case SK_COLORTEX -> handle = targets.readColorTarget(rs.colortexIdx()).handle();
            default -> handle = targets.defaultWhiteTex().handle();
        }
        if (forbiddenReadHandles != null && forbiddenReadHandles.contains(handle)) {
            if (handle == targets.depthTex0().handle() && targets.depthTex1() != null
                && !forbiddenReadHandles.contains(targets.depthTex1().handle())) {
                return targets.depthTex1().handle();
            }
            return targets.defaultWhiteTex().handle();
        }
        return handle;
    }

    private long resolveOneSamplerState(ResolvedSampler rs) {
        if (rs.kind() == SK_STAGE_CUSTOM) {
            int ci = rs.colortexIdx();
            if (ci >= 0 && ci < PackRenderTargets.MAX_COLOR_TARGETS
                && (phaseWrittenColortexMask & (1 << ci)) != 0) {
                return rs.altSamplerHandle();
            }
        }
        return rs.fixedSamplerHandle();
    }

    private void bindResolvedSamplersBatched(
        long passEnc,
        int uboStages,
        long uboHandle,
        long uboOff,
        ResolvedSampler[] samplers,
        TerrainDrawFrame terrain,
        long texOverride,
        long lightmapOverride,
        boolean skipTex,
        boolean skipLightmap,
        Set<Long> forbiddenReadHandles
    ) {
        int tc = 0;
        int sc = 0;
        for (int i = 0; i < samplers.length; i++) {
            ResolvedSampler rs = samplers[i];
            if ((skipTex && rs.kind() == SK_TEX) || (skipLightmap && rs.kind() == SK_LIGHTMAP)) {
                continue;
            }
            long th = resolveOneSamplerTexture(rs, terrain, texOverride, lightmapOverride, forbiddenReadHandles);
            if (tc < scratchTexHandles.length) {
                scratchTexStages[tc] = rs.stageMask();
                scratchTexSlots[tc] = rs.binding();
                scratchTexHandles[tc] = th;
                tc++;
            } else {
                MetalNative.passBindTexture(passEnc, rs.stageMask(), rs.binding(), th);
            }
            if (!rs.isImage() && rs.binding() < MetalConst.MAX_SAMPLERS) {
                long sh = resolveOneSamplerState(rs);
                if (sc < scratchSmpHandles.length) {
                    scratchSmpStages[sc] = rs.stageMask();
                    scratchSmpSlots[sc] = rs.binding();
                    scratchSmpHandles[sc] = sh;
                    sc++;
                } else {
                    MetalNative.passBindSampler(passEnc, rs.stageMask(), rs.binding(), sh);
                }
            }
        }
        if (uboHandle != 0L || tc > 0 || sc > 0) {
            MetalNative.passBindBatch(
                passEnc, uboStages, uboHandle, uboOff,
                tc, scratchTexStages, scratchTexSlots, scratchTexHandles,
                sc, scratchSmpStages, scratchSmpSlots, scratchSmpHandles
            );
        }
    }

    /**
     * Resolves an OptiFine/Iris {@code texture.<stage>.<sampler>} override while matching OpenGL
     * ping-pong semantics: once a pass within the current phase writes to {@code colortexN} (e.g.
     * Bliss {@code composite8} writing bloom into {@code colortex6} after {@code texture.composite.colortex6}
     * supplied {@code blueNoise.png} to earlier composite passes), subsequent passes read the newly
     * written render target instead of the stage custom texture!
     */
    private MetalTexture resolveActiveStageCustomTexture(ShaderStage.Phase phase, String name) {
        int colIdx = ShaderDirectives.parseColortexIndex(name);
        if (colIdx >= 0 && colIdx < PackRenderTargets.MAX_COLOR_TARGETS
            && (phaseWrittenColortexMask & (1 << colIdx)) != 0) {
            return null;
        }
        return targets.stageCustomTexture(phase, name);
    }

    private long resolveSamplerTextureHandle(
        ShaderStage.Phase phase, String name, TerrainDrawFrame terrain, Set<Long> forbiddenReadHandles
    ) {
        long handle;
        MetalTexture customImg = targets.customImageByName(name);
        if (customImg != null) {
            handle = customImg.handle();
        } else if (targets.isAtlasAlias(name)) {
            handle = (terrain != null && terrain.blocksAtlasTexHandle() != 0L)
                ? terrain.blocksAtlasTexHandle()
                : targets.defaultWhiteTex().handle();
        } else {
            MetalTexture stageCustom = resolveActiveStageCustomTexture(phase, name);
            if (stageCustom != null) {
                handle = stageCustom.handle();
            } else {
                switch (name) {
                    case "tex", "gtexture", "texture" ->
                        handle = (terrain != null && terrain.blocksAtlasTexHandle() != 0L)
                            ? terrain.blocksAtlasTexHandle()
                            : targets.defaultWhiteTex().handle();
                    case "lightmap" ->
                        handle = (terrain != null && terrain.lightmapTexHandle() != 0L)
                            ? terrain.lightmapTexHandle()
                            : targets.defaultWhiteTex().handle();
                    case "normals" ->
                        handle = (terrain != null && terrain.normalAtlasTexHandle() != 0L)
                            ? terrain.normalAtlasTexHandle()
                            : targets.defaultNormalTex().handle();
                    case "specular" ->
                        handle = (terrain != null && terrain.specularAtlasTexHandle() != 0L)
                            ? terrain.specularAtlasTexHandle()
                            : targets.defaultSpecularTex().handle();
                    case "depthtex0", "depthtex2" -> handle = targets.depthTex0().handle();
                    case "depthtex1" -> handle = targets.depthTex1().handle();
                    case "shadow", "shadowtex0" -> handle = targets.shadowDepthTex0().handle();
                    case "watershadow", "shadowtex1" -> handle = shadowHasTranslucentThisFrame
                        ? targets.shadowDepthTex1().handle()
                        : targets.shadowDepthTex0().handle();
                    case "shadowcolor", "shadowcolor0" -> handle = targets.shadowColorTex0().handle();
                    case "shadowcolor1" -> handle = targets.shadowColorTex1().handle();
                    case "noisetex" -> handle = targets.noiseTex().handle();
                    default -> {
                        int colorIdx = ShaderDirectives.parseColortexIndex(name);
                        if (colorIdx >= 0) {
                            handle = targets.readColorTarget(colorIdx).handle();
                        } else {
                            handle = targets.defaultWhiteTex().handle();
                        }
                    }
                }
            }
        }
        // Prevent Metal read/write attachment aliasing validation errors.
        if (forbiddenReadHandles != null && forbiddenReadHandles.contains(handle)) {
            if (handle == targets.depthTex0().handle() && targets.depthTex1() != null && !forbiddenReadHandles.contains(targets.depthTex1().handle())) {
                return targets.depthTex1().handle();
            }
            return targets.defaultWhiteTex().handle();
        }
        return handle;
    }

    private long resolveSamplerStateHandle(
        ShaderStage.Phase phase, String name, String glslType, Set<Integer> requestedMipmaps
    ) {
        if (glslType.contains("Shadow")) {
            return shadowCompareSampler.handle();
        }
        // Apple Metal forbids LINEAR filtering on integer texture formats (R8UI, R16UI, R32UI, RG32UI).
        if (glslType.startsWith("usampler") || glslType.startsWith("isampler")) {
            return nearestClampSampler.handle();
        }
        ShaderProperties.CustomImageDecl customImgDecl = targets.customImageDecl(name);
        if (customImgDecl != null) {
            return ShaderDirectives.isIntegerMetalFormat(customImgDecl.metalFormat())
                ? nearestClampSampler.handle()
                : linearClampNoMipSampler.handle();
        }
        if ("noisetex".equals(name) || resolveActiveStageCustomTexture(phase, name) != null) {
            return linearRepeatSampler.handle();
        }
        if (name.startsWith("depthtex") || "shadow".equals(name) || "shadowtex0".equals(name)
            || "shadowtex1".equals(name) || "watershadow".equals(name)) {
            return nearestClampSampler.handle();
        }
        if ("tex".equals(name) || "gtexture".equals(name) || "texture".equals(name)
            || "normals".equals(name) || "specular".equals(name) || targets.isAtlasAlias(name)) {
            return atlasSampler.handle();
        }
        int colIdx = ShaderDirectives.parseColortexIndex(name);
        if (colIdx >= 0 && requestedMipmaps != null && requestedMipmaps.contains(colIdx)) {
            return linearClampMipSampler.handle();
        }
        return linearClampNoMipSampler.handle();
    }

    public ShaderPack pack() { return pack; }
    public ShaderProperties activeProperties() { return activeProperties; }
    public String dimension() { return dimension; }
    public ShaderPackCompiler.CompilationReport compilationReport() { return report; }
    public PackRenderTargets targets() { return targets; }
    public FrameUniforms uniforms() { return uniforms; }
    public float sunPathRotation() { return sunPathRotation; }
    public float shadowDistance() { return shadowDistance; }
    public float shadowDistanceRenderMul() { return shadowDistanceRenderMul; }
    public float entityShadowDistanceMul() { return entityShadowDistanceMul; }
    public float shadowIntervalSize() { return shadowIntervalSize; }
    public boolean shadowPlayerEnabled() { return shadowPlayerEnabled; }
    public boolean shadowEntitiesEnabled() { return shadowEntitiesEnabled; }
    public boolean shadowBlockEntitiesEnabled() { return shadowBlockEntitiesEnabled; }
    public boolean isRenderingShadowPass() { return renderingShadowPass; }
    public void setRenderingShadowPass(boolean active) { this.renderingShadowPass = active; }
    public boolean hasFailed() { return failed; }
    public boolean isRayTracingActive() { return rtRenderer != null; }
    public IridisRtRenderer rtRenderer() { return rtRenderer; }
    public boolean hasTerrainPasses() { return rtRenderer != null || terrainSolidPass != null || shadowPass != null; }
    public boolean hasShadowPass() { return shadowPass != null; }
    public String activeMetalFxLabel() { return rtRenderer != null ? rtRenderer.activeStatusLabel() : activeMetalFxLabel; }
    public int fullscreenPassCount() {
        return preparePasses.size() + deferredPasses.size() + compositePasses.size() + (finalPass != null ? 1 : 0);
    }
    public int terrainPassCount() {
        Set<MetalRenderPipeline> uniq = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (shadowPass != null) uniq.add(shadowPass.metalPipeline());
        if (terrainSolidPass != null) uniq.add(terrainSolidPass.metalPipeline());
        if (terrainCutoutPass != null) uniq.add(terrainCutoutPass.metalPipeline());
        if (terrainWaterPass != null) uniq.add(terrainWaterPass.metalPipeline());
        return uniq.size();
    }
    public int computePassCount() { return computePasses.size(); }

    public long gpuCompileElapsedMs() { return gpuCompileElapsedMs; }

    @Override
    public void close() {
        MetalSurface surf = device.activeSurface();
        if (surf != null) {
            surf.setPendingFrameGenInput(null);
        }
        Set<MetalRenderPipeline> terrainPsos = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (TerrainPass tp : new TerrainPass[] { shadowPass, terrainSolidPass, terrainCutoutPass, terrainWaterPass }) {
            if (tp == null) continue;
            if (tp.metalPipeline() != null) terrainPsos.add(tp.metalPipeline());
            if (tp.noDiscardPso() != null) terrainPsos.add(tp.noDiscardPso());
        }
        for (var p : terrainPsos) p.close();
        for (var p : preparePasses) p.metalPipeline().close();
        for (var p : deferredPasses) p.metalPipeline().close();
        for (var p : compositePasses) p.metalPipeline().close();
        for (var c : computePasses) c.metalPipeline().close();
        for (var p : copyPipelines.values()) p.close();
        for (var p : copyFlipPipelines.values()) p.close();
        for (var p : depthCopyPipelines.values()) p.close();
        for (var p : depthCopyFlipPipelines.values()) p.close();
        for (var p : depthCopyReversedPipelines.values()) p.close();
        for (var p : normalSeedPipelines.values()) p.close();
        for (var p : entityOverlayPipelines.values()) p.close();
        if (motionVectorPipeline != null) {
            motionVectorPipeline.close();
            motionVectorPipeline = null;
        }
        if (skyBasicInTerrainPso != null) {
            skyBasicInTerrainPso.close();
            skyBasicInTerrainPso = null;
        }
        if (skyTexturedInTerrainPso != null) {
            skyTexturedInTerrainPso.close();
            skyTexturedInTerrainPso = null;
        }
        if (skyBasicPass != null) skyBasicPass.metalPipeline().close();
        if (skyTexturedPass != null) skyTexturedPass.metalPipeline().close();
        for (var gp : genericPasses.values()) gp.close();
        if (finalPass != null) finalPass.metalPipeline().close();
        linearClampMipSampler.close();
        linearClampNoMipSampler.close();
        nearestClampSampler.close();
        nearestRepeatSampler.close();
        atlasSampler.close();
        linearRepeatSampler.close();
        shadowCompareSampler.close();
        if (rtRenderer != null) {
            rtRenderer.close();
            rtRenderer = null;
        }
        targets.close();
    }
}
