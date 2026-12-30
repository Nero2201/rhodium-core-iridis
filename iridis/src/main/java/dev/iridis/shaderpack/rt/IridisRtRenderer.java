package dev.iridis.shaderpack.rt;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.iridis.shaderpack.compiler.GlslCompatibilityTransformer;
import dev.iridis.shaderpack.pack.ShaderOption;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.runtime.FrameUniforms;
import dev.iridis.shaderpack.runtime.GeometryDrawCapture;
import dev.iridis.shaderpack.runtime.TerrainDrawFrame;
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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Native Apple Silicon Metal 4.0 / Metal 3.2 Hardware Ray Tracing renderer ("Iridis RT").
 *
 * <p>Executes a complete Minecraft RTX-style frame directly on Apple Silicon hardware RT cores
 * and the hardware {@code MTL4FXTemporalDenoisedScaler}:
 * <ol>
 *   <li>Single-pass TBDR Primary G-Buffer (SOLID HSR + CUTOUT + TRANSLUCENT water/glass + opaque entities)
 *       populating all 7 MetalFX Denoiser guide textures directly in place</li>
 *   <li>Hardware {@code MTLAccelerationStructure} Path Tracer ({@code iridis_rt_trace}):
 *       soft area sun/moon shadows, cutout leaf alpha-testing, stained-glass RGB sunlight transmission,
 *       multi-light RIS colored emissive area lighting + held dynamic light, 1-bounce colored GI,
 *       true 360-degree mirror/GGX reflections, water Snell refraction &amp; underwater caustics,
 *       and physical Rayleigh/Mie sky + layered clouds</li>
 *   <li>Hardware {@code MTL4FXTemporalDenoisedScaler} (simultaneous temporal RT denoising &amp; upscaling)
 *       or joint-bilateral fallback denoiser on macOS 14-15</li>
 *   <li>Shaded translucent world overlays (particles/weather) + crisp first-person hand,
 *       separable half-res HDR bloom, AgX filmic tone mapping, and optional MetalFX FrameGen 2x</li>
 * </ol>
 */
public final class IridisRtRenderer implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("Iridis/RT");
    private static final boolean PROFILE_ENABLED = Boolean.getBoolean("iridis.profile");

    // MC 26.4 DefaultVertexFormat.CHUNK_DATA_INSTANCED layout (matches ShaderPackPipeline)
    private static final int[] TERRAIN_INSTANCED_VBS = { 0, 24, 1 };
    private static final int[] TERRAIN_INSTANCED_VAS = {
        0, MetalConst.VTX_INT3, 0, 0,
        1, MetalConst.VTX_FLOAT, 12, 0,
        2, MetalConst.VTX_INT2, 16, 0
    };

    // 7-attachment TBDR G-Buffer formats matching Apple MTL4FXTemporalDenoisedScaler inputs directly
    private static final int[] GBUF_COLOR_FMTS = {
        MetalConst.FMT_RGBA16_FLOAT, // 0: diffuseAlbedo
        MetalConst.FMT_RGBA16_FLOAT, // 1: specularAlbedo (F0 + metallic)
        MetalConst.FMT_RGBA16_FLOAT, // 2: worldNormal (signed [-1,+1])
        MetalConst.FMT_R16_FLOAT,    // 3: roughness
        MetalConst.FMT_RGBA16_FLOAT, // 4: matInfo (emissiveStr, blockId, skyL, blockL)
        MetalConst.FMT_RG16_FLOAT,   // 5: motion (Metal pixel delta)
        MetalConst.FMT_R8_UNORM      // 6: reactiveMask
    };

    // OpenGL NDC Z [-1,+1] -> Metal NDC Z [0,1] (keeps Y upright: +Y up = top of framebuffer!)
    private static final Matrix4f GL_TO_METAL_Z = new Matrix4f().m22(0.5f).m32(0.5f);

    private final MetalDevice device;
    private final String dimension;
    private final RtWorldSceneManager sceneManager;

    // Parsed RT shaderpack options (live-configurable via IridisShaderOptionsScreen)
    private final float optGiStrength;
    private final float optColoredLightsStrength;
    private final float optMaxReflRoughness;
    private final int optRadiusChunks;
    private final float optSunSoftness;
    private final float optExposure;
    private final float optBloomStrength;
    private final boolean optAutoPbr;
    private final boolean optWaterCaustics;

    // Compiled native Metal PSOs / CSOs
    private final MetalRenderPipeline terrainSolidPso;
    private final MetalRenderPipeline terrainCutoutPso;
    private final MetalRenderPipeline terrainTranslucentPso;
    private final MetalRenderPipeline entityGbufPso;
    private final MetalComputePipeline rtTraceCso;
    private final MetalComputePipeline fallbackDenoiseCso;
    private final MetalRenderPipeline depthBlitPso;
    private final MetalRenderPipeline overlayOpaquePso;
    private final MetalRenderPipeline overlayAlphaPso;
    private final MetalRenderPipeline overlayAddPso;
    private final MetalRenderPipeline bloomExtractHPso;
    private final MetalRenderPipeline bloomVPso;
    private final MetalRenderPipeline postFinalPso;
    private final MetalRenderPipeline postFinalRgba8Pso;
    private final MetalRenderPipeline fgFlipGuidesPso;

    // Samplers & 1x1 fallback white texture & empty-scene dummy TLAS (for Metal 4 validation on frame 0)
    private final MetalSampler nearestClampSmp;
    private final MetalSampler linearClampSmp;
    private final MetalSampler nearestRepeatSmp;
    private final MetalSampler linearRepeatSmp;
    private final MetalTexture defaultWhiteTex;
    private final MetalBuffer dummyTriVb;
    private final long dummyBlasHandle;
    private final long dummyTlasHandle;

    // Sized RT render targets
    private int curWorkW, curWorkH, curFullW, curFullH;
    private MetalTexture gAlbedo;
    private MetalTexture gSpecular;
    private MetalTexture gNormal;
    private MetalTexture gRoughness;
    private MetalTexture gMatInfo;
    private MetalTexture gMotion;
    private MetalTexture gReactive;
    private MetalTexture gDepth;
    private MetalTexture rtRadiance;
    private MetalTexture rtSpecHitDist;
    private MetalTexture denoisedHdr;
    private MetalTexture fallbackHistA;
    private MetalTexture fallbackHistB;
    private boolean fallbackPing = false;
    private MetalTexture overlayHdr;
    private MetalTexture overlayDepth;
    private MetalTexture bloomH;
    private MetalTexture bloomV;
    private MetalTexture fgWorldSnapshot;
    private MetalTexture fgFlippedDepth;
    private MetalTexture fgFlippedMotion;
    private int fgSnapFmt = MetalConst.FMT_INVALID;

    // Reusable per-frame matrices & state (zero GC churn)
    private final Matrix4f tmpMetalProj = new Matrix4f();
    private final Matrix4f tmpUnjitMetalProj = new Matrix4f();
    private final Matrix4f tmpPrevUnjitMetalProj = new Matrix4f();
    private final Matrix4f tmpViewProj = new Matrix4f();
    private final Matrix4f tmpInvViewProj = new Matrix4f();
    private final Matrix4f tmpPrevViewProj = new Matrix4f();
    private final Matrix4f tmpInvUnjitProj = new Matrix4f();
    private final Matrix4f tmpSkyCurrToPrev = new Matrix4f();
    private final Matrix4f tmpDrawMv = new Matrix4f();
    private final Matrix4f tmpHandProjMetal = new Matrix4f();
    private final Vector4f tmpVec4 = new Vector4f();
    private final float[] tmpWorldToView16 = new float[16];
    private final float[] tmpViewToClip16 = new float[16];
    private final float[] tmpHeldRgbi = new float[4];

    private boolean hasHistory = false;
    private int lastInW, lastInH, lastOutW, lastOutH;
    private boolean pendingFrame = false;
    private boolean pendingFrameGen = false;
    private boolean pendingResetHistory = true;
    private boolean lastUsedHardwareDenoiser = false;
    private MetalBuffer pendingUniformBuf;
    private long pendingUniformOff;
    private String activeStatusLabel = "Metal 4 RT";

    // Profiling accumulators
    private long profWindowStartNs = 0L;
    private int profFrames = 0;
    private long profGpuSumNs = 0L;
    private int profInstancesSum = 0;
    private int profEmittersSum = 0;

    public IridisRtRenderer(
        MetalDevice device,
        ShaderPack pack,
        Map<String, String> overrides,
        String dimension
    ) {
        this.device = device;
        this.dimension = dimension != null ? dimension : "world0";
        this.sceneManager = new RtWorldSceneManager(device);

        this.optGiStrength = readFloatOpt(pack, overrides, "RT_GI_STRENGTH", 1.15f);
        this.optColoredLightsStrength = readFloatOpt(pack, overrides, "RT_COLORED_LIGHTS_STRENGTH", 1.20f);
        this.optMaxReflRoughness = readFloatOpt(pack, overrides, "RT_REFLECTION_MAX_ROUGHNESS", 0.35f);
        this.optRadiusChunks = Math.clamp(Math.round(readFloatOpt(pack, overrides, "RT_RADIUS_CHUNKS", 6.0f)), 3, 10);
        this.optSunSoftness = readFloatOpt(pack, overrides, "RT_SUN_SOFTNESS", 0.024f);
        this.optExposure = readFloatOpt(pack, overrides, "RT_EXPOSURE", 1.12f);
        this.optBloomStrength = readFloatOpt(pack, overrides, "RT_BLOOM_STRENGTH", 0.24f);
        this.optAutoPbr = readBoolOpt(pack, overrides, "RT_AUTO_PBR", true);
        this.optWaterCaustics = readBoolOpt(pack, overrides, "RT_WATER_CAUSTICS", true);

        long t0 = System.nanoTime();
        this.terrainSolidPso = MetalRenderPipeline.compileFromMslWithLayout(
            device, "iridis_rt:gbuf_terrain_solid",
            IridisRtShaders.TERRAIN_GBUF_MSL, "rt_gbuf_terrain_vert",
            IridisRtShaders.TERRAIN_GBUF_MSL, "rt_gbuf_terrain_frag_solid",
            GBUF_COLOR_FMTS, MetalRenderPipeline.BLEND_NONE, MetalConst.FMT_DEPTH32_FLOAT,
            true, MetalConst.COMPARE_LEQUAL, MetalConst.CULL_BACK,
            TERRAIN_INSTANCED_VBS, TERRAIN_INSTANCED_VAS, MetalConst.MATH_FAST
        );
        this.terrainCutoutPso = MetalRenderPipeline.compileFromMslWithLayout(
            device, "iridis_rt:gbuf_terrain_cutout",
            IridisRtShaders.TERRAIN_GBUF_MSL, "rt_gbuf_terrain_vert",
            IridisRtShaders.TERRAIN_GBUF_MSL, "rt_gbuf_terrain_frag_cutout",
            GBUF_COLOR_FMTS, MetalRenderPipeline.BLEND_NONE, MetalConst.FMT_DEPTH32_FLOAT,
            true, MetalConst.COMPARE_LEQUAL, MetalConst.CULL_NONE,
            TERRAIN_INSTANCED_VBS, TERRAIN_INSTANCED_VAS, MetalConst.MATH_FAST
        );
        this.terrainTranslucentPso = MetalRenderPipeline.compileFromMslWithLayout(
            device, "iridis_rt:gbuf_terrain_translucent",
            IridisRtShaders.TERRAIN_GBUF_MSL, "rt_gbuf_terrain_vert",
            IridisRtShaders.TERRAIN_GBUF_MSL, "rt_gbuf_terrain_frag_translucent",
            GBUF_COLOR_FMTS, MetalRenderPipeline.BLEND_NONE, MetalConst.FMT_DEPTH32_FLOAT,
            true, MetalConst.COMPARE_LEQUAL, MetalConst.CULL_NONE,
            TERRAIN_INSTANCED_VBS, TERRAIN_INSTANCED_VAS, MetalConst.MATH_FAST
        );
        this.entityGbufPso = MetalRenderPipeline.compileFromMslWithLayout(
            device, "iridis_rt:gbuf_entity",
            IridisRtShaders.ENTITY_GBUF_MSL, "rt_gbuf_entity_vert",
            IridisRtShaders.ENTITY_GBUF_MSL, "rt_gbuf_entity_frag",
            GBUF_COLOR_FMTS, MetalRenderPipeline.BLEND_NONE, MetalConst.FMT_DEPTH32_FLOAT,
            true, MetalConst.COMPARE_LEQUAL, MetalConst.CULL_NONE,
            GeometryDrawCapture.GENERIC_VBS, GeometryDrawCapture.GENERIC_VAS, MetalConst.MATH_FAST
        );
        this.rtTraceCso = MetalComputePipeline.compileMsl(
            device, "iridis_rt:trace", IridisRtShaders.RT_TRACE_COMPUTE_MSL, "iridis_rt_trace",
            MetalConst.MATH_FAST, 8, 8, 1
        );
        this.fallbackDenoiseCso = MetalComputePipeline.compileMsl(
            device, "iridis_rt:fallback_denoise", IridisRtShaders.FALLBACK_DENOISE_MSL, "rt_denoise_fallback",
            MetalConst.MATH_FAST, 8, 8, 1
        );
        this.depthBlitPso = MetalRenderPipeline.compileFromMsl(
            device, "iridis_rt:depth_blit",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_fs_vert",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_depth_blit_frag",
            new int[0], MetalConst.FMT_DEPTH32_FLOAT, true, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE,
            MetalConst.MATH_FAST
        );
        int[] ovFmts = { MetalConst.FMT_RGBA16_FLOAT };
        this.overlayOpaquePso = MetalRenderPipeline.compileFromMslWithLayout(
            device, "iridis_rt:overlay_opaque",
            IridisRtShaders.HAND_OVERLAY_MSL, "rt_overlay_vert",
            IridisRtShaders.HAND_OVERLAY_MSL, "rt_overlay_frag",
            ovFmts, MetalRenderPipeline.BLEND_NONE, MetalConst.FMT_DEPTH32_FLOAT,
            true, MetalConst.COMPARE_LEQUAL, MetalConst.CULL_NONE,
            GeometryDrawCapture.GENERIC_VBS, GeometryDrawCapture.GENERIC_VAS, MetalConst.MATH_FAST
        );
        this.overlayAlphaPso = MetalRenderPipeline.compileFromMslWithLayout(
            device, "iridis_rt:overlay_alpha",
            IridisRtShaders.HAND_OVERLAY_MSL, "rt_overlay_vert",
            IridisRtShaders.HAND_OVERLAY_MSL, "rt_overlay_frag",
            ovFmts, MetalRenderPipeline.BLEND_ALPHA, MetalConst.FMT_DEPTH32_FLOAT,
            false, MetalConst.COMPARE_LEQUAL, MetalConst.CULL_NONE,
            GeometryDrawCapture.GENERIC_VBS, GeometryDrawCapture.GENERIC_VAS, MetalConst.MATH_FAST
        );
        this.overlayAddPso = MetalRenderPipeline.compileFromMslWithLayout(
            device, "iridis_rt:overlay_add",
            IridisRtShaders.HAND_OVERLAY_MSL, "rt_overlay_vert",
            IridisRtShaders.HAND_OVERLAY_MSL, "rt_overlay_frag",
            ovFmts, MetalRenderPipeline.BLEND_ADDITIVE, MetalConst.FMT_DEPTH32_FLOAT,
            false, MetalConst.COMPARE_LEQUAL, MetalConst.CULL_NONE,
            GeometryDrawCapture.GENERIC_VBS, GeometryDrawCapture.GENERIC_VAS, MetalConst.MATH_FAST
        );
        this.bloomExtractHPso = MetalRenderPipeline.compileFromMsl(
            device, "iridis_rt:bloom_h",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_fs_vert",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_bloom_extract_h",
            ovFmts, MetalConst.FMT_INVALID, false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE,
            MetalConst.MATH_FAST
        );
        this.bloomVPso = MetalRenderPipeline.compileFromMsl(
            device, "iridis_rt:bloom_v",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_fs_vert",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_bloom_v",
            ovFmts, MetalConst.FMT_INVALID, false, MetalConst.COMPARE_ALWAYS, MetalConst.CULL_NONE,
            MetalConst.MATH_FAST
        );
        this.postFinalPso = MetalRenderPipeline.compileFromMsl(
            device, "iridis_rt:post_final_bgra8",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_fs_vert",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_post_final",
            new int[] { MetalConst.FMT_BGRA8_UNORM }, MetalConst.FMT_INVALID, false, MetalConst.COMPARE_ALWAYS,
            MetalConst.CULL_NONE, MetalConst.MATH_FAST
        );
        this.postFinalRgba8Pso = MetalRenderPipeline.compileFromMsl(
            device, "iridis_rt:post_final_rgba8",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_fs_vert",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_post_final",
            new int[] { MetalConst.FMT_RGBA8_UNORM }, MetalConst.FMT_INVALID, false, MetalConst.COMPARE_ALWAYS,
            MetalConst.CULL_NONE, MetalConst.MATH_FAST
        );
        this.fgFlipGuidesPso = MetalRenderPipeline.compileFromMsl(
            device, "iridis_rt:fg_flip_guides",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_fs_vert",
            IridisRtShaders.POST_COMPOSITE_MSL, "rt_fg_flip_guides",
            new int[] { MetalConst.FMT_RG16_FLOAT }, MetalConst.FMT_DEPTH32_FLOAT, true, MetalConst.COMPARE_ALWAYS,
            MetalConst.CULL_NONE, MetalConst.MATH_FAST
        );

        this.nearestClampSmp = device.createMipSampler(
            AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST,
            MetalConst.MIP_NONE, 1, OptionalDouble.empty()
        );
        this.linearClampSmp = device.createMipSampler(
            AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR,
            MetalConst.MIP_NONE, 1, OptionalDouble.empty()
        );
        this.nearestRepeatSmp = device.createMipSampler(
            AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.NEAREST, FilterMode.NEAREST,
            MetalConst.MIP_NONE, 1, OptionalDouble.empty()
        );
        this.linearRepeatSmp = device.createMipSampler(
            AddressMode.REPEAT, AddressMode.REPEAT, FilterMode.LINEAR, FilterMode.LINEAR,
            MetalConst.MIP_NONE, 1, OptionalDouble.empty()
        );

        this.defaultWhiteTex = device.createExtendedTexture(
            "iridis_rt_white", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 1, 1, 1, 1,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
        );
        MetalNative.clearTexture(device.encoder().frame(), defaultWhiteTex.handle(), 0, 0, 1f, 1f, 1f, 1f, 0.0, false);

        // Build a 1-triangle offscreen dummy BLAS/TLAS (mask=0) so slot 1 always binds a valid TLAS even on frame 0.
        this.dummyTriVb = (MetalBuffer) device.createBuffer(
            () -> "iridis_rt_dummy_tri", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_MAP_WRITE, 36L
        );
        ByteBuffer dvb = org.lwjgl.system.MemoryUtil.memByteBuffer(dummyTriVb.contentsAddress(), 36).order(ByteOrder.LITTLE_ENDIAN);
        dvb.putFloat(0, 0f); dvb.putFloat(4, -9999f); dvb.putFloat(8, 0f);
        dvb.putFloat(12, 0.01f); dvb.putFloat(16, -9999f); dvb.putFloat(20, 0f);
        dvb.putFloat(24, 0f); dvb.putFloat(28, -9999f); dvb.putFloat(32, 0.01f);
        if (device.supportsRaytracing()) {
            this.dummyBlasHandle = device.encoder().buildBlas(
                dummyTriVb, 0L, 12, MetalConst.RT_FMT_FLOAT3, null, 0L, 0, 1, true
            );
            float[] id12 = { 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f };
            this.dummyTlasHandle = dummyBlasHandle != 0L
                ? device.encoder().buildTlas(new long[] { dummyBlasHandle }, id12, new int[] { 0 }, new int[] { 0 }, 1)
                : 0L;
        } else {
            this.dummyBlasHandle = 0L;
            this.dummyTlasHandle = 0L;
        }

        long compileMs = (System.nanoTime() - t0) / 1_000_000L;
        LOGGER.info(
            "Iridis RT native {} hardware ray tracing ready ({}) in {} ms (supportsRT={}, supportsMFXDenoiser={}, radius={} chunks)",
            device.metalVersionLabel(), this.dimension, compileMs,
            device.supportsRaytracing(), device.supportsMetalFxDenoiser(), optRadiusChunks
        );
    }

    public RtWorldSceneManager sceneManager() {
        return sceneManager;
    }

    public int rtRadiusChunks() {
        return optRadiusChunks;
    }

    public String activeStatusLabel() {
        return activeStatusLabel;
    }

    public boolean hasPendingFrame() {
        return pendingFrame;
    }

    private void ensureTargets(int workW, int workH, int fullW, int fullH) {
        if (curWorkW == workW && curWorkH == workH && curFullW == fullW && curFullH == fullH && gAlbedo != null) {
            return;
        }
        destroyTargets();
        curWorkW = workW;
        curWorkH = workH;
        curFullW = fullW;
        curFullH = fullH;
        hasHistory = false;

        int rwUsage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_STORAGE;
        int rtUsage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET;

        gAlbedo       = device.createExtendedTexture("rt_gAlbedo",     GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        gSpecular     = device.createExtendedTexture("rt_gSpecular",   GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        gNormal       = device.createExtendedTexture("rt_gNormal",     GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        gRoughness    = device.createExtendedTexture("rt_gRoughness",  GpuFormat.R8_UNORM,    MetalConst.FMT_R16_FLOAT,    workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        gMatInfo      = device.createExtendedTexture("rt_gMatInfo",    GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        gMotion       = device.createExtendedTexture("rt_gMotion",     GpuFormat.RGBA8_UNORM, MetalConst.FMT_RG16_FLOAT,   workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        gReactive     = device.createExtendedTexture("rt_gReactive",   GpuFormat.R8_UNORM,    MetalConst.FMT_R8_UNORM,     workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        gDepth        = device.createExtendedTexture("rt_gDepth",      GpuFormat.D32_FLOAT,   MetalConst.FMT_DEPTH32_FLOAT,workW, workH, 1, 1, MetalConst.TEX_2D, rtUsage);
        rtRadiance    = device.createExtendedTexture("rt_radiance",    GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        rtSpecHitDist = device.createExtendedTexture("rt_specHitDist", GpuFormat.R8_UNORM,    MetalConst.FMT_R16_FLOAT,    workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        denoisedHdr   = device.createExtendedTexture("rt_denoisedHdr", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, fullW, fullH, 1, 1, MetalConst.TEX_2D, rwUsage);

        if (!device.supportsMetalFxDenoiser()) {
            fallbackHistA = device.createExtendedTexture("rt_histA", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
            fallbackHistB = device.createExtendedTexture("rt_histB", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, workW, workH, 1, 1, MetalConst.TEX_2D, rwUsage);
        }

        overlayHdr   = device.createExtendedTexture("rt_overlayHdr",   GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, fullW, fullH, 1, 1, MetalConst.TEX_2D, rtUsage);
        overlayDepth = device.createExtendedTexture("rt_overlayDepth", GpuFormat.D32_FLOAT,   MetalConst.FMT_DEPTH32_FLOAT,fullW, fullH, 1, 1, MetalConst.TEX_2D, rtUsage);

        int bw = Math.max(16, fullW / 2);
        int bh = Math.max(16, fullH / 2);
        bloomH = device.createExtendedTexture("rt_bloomH", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, bw, bh, 1, 1, MetalConst.TEX_2D, rtUsage);
        bloomV = device.createExtendedTexture("rt_bloomV", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, bw, bh, 1, 1, MetalConst.TEX_2D, rtUsage);
    }

    private void destroyTargets() {
        closeTex(gAlbedo); gAlbedo = null;
        closeTex(gSpecular); gSpecular = null;
        closeTex(gNormal); gNormal = null;
        closeTex(gRoughness); gRoughness = null;
        closeTex(gMatInfo); gMatInfo = null;
        closeTex(gMotion); gMotion = null;
        closeTex(gReactive); gReactive = null;
        closeTex(gDepth); gDepth = null;
        closeTex(rtRadiance); rtRadiance = null;
        closeTex(rtSpecHitDist); rtSpecHitDist = null;
        closeTex(denoisedHdr); denoisedHdr = null;
        closeTex(fallbackHistA); fallbackHistA = null;
        closeTex(fallbackHistB); fallbackHistB = null;
        closeTex(overlayHdr); overlayHdr = null;
        closeTex(overlayDepth); overlayDepth = null;
        closeTex(bloomH); bloomH = null;
        closeTex(bloomV); bloomV = null;
        closeTex(fgWorldSnapshot); fgWorldSnapshot = null;
        closeTex(fgFlippedDepth); fgFlippedDepth = null;
        closeTex(fgFlippedMotion); fgFlippedMotion = null;
        fgSnapFmt = MetalConst.FMT_INVALID;
    }

    private static void closeTex(MetalTexture tex) {
        if (tex != null && !tex.isClosed()) {
            tex.close();
        }
    }

    /**
     * Phase A: Executes Primary G-Buffer (terrain + opaque entities), Hardware Ray Tracing compute
     * dispatch, Apple Silicon {@code MTL4FXTemporalDenoisedScaler}, and translucent world overlays.
     */
    public void executePreComposite(
        FrameUniforms uniforms,
        MetalTexture sceneColor,
        TerrainDrawFrame terrain,
        RtWorldSceneManager.FrameScene rtScene,
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> worldTranslucentDraws,
        boolean useMetalFx,
        boolean useFrameGen,
        float renderScale
    ) {
        if (sceneColor == null || terrain == null) return;
        int fullW = sceneColor.getWidth(0);
        int fullH = sceneColor.getHeight(0);
        float scale = (useMetalFx && device.supportsMetalFxDenoiser() && renderScale > 0.45f && renderScale < 0.99f)
            ? renderScale : 1.0f;
        int workW = Math.max(16, Math.round(fullW * scale));
        int workH = Math.max(16, Math.round(fullH * scale));
        ensureTargets(workW, workH, fullW, fullH);

        // Apply 16-phase Halton temporal subpixel jitter for hardware MetalFX Denoised Scaler
        int phase = (uniforms.frameCounter & 15) + 1;
        float jx = FrameUniforms.halton(phase, 2) - 0.5f;
        float jy = FrameUniforms.halton(phase, 3) - 0.5f;
        uniforms.viewWidth = workW;
        uniforms.viewHeight = workH;
        uniforms.aspectRatio = (float) workW / (float) workH;
        uniforms.applyTemporalSubpixelJitter(jx, jy, workW, workH);
        uniforms.recomputeDerivedMatrices();

        double dx = (double) (uniforms.cameraPositionInt.x - uniforms.previousCameraPositionInt.x)
            + (uniforms.cameraPositionFract.x - uniforms.previousCameraPositionFract.x);
        double dy = (double) (uniforms.cameraPositionInt.y - uniforms.previousCameraPositionInt.y)
            + (uniforms.cameraPositionFract.y - uniforms.previousCameraPositionFract.y);
        double dz = (double) (uniforms.cameraPositionInt.z - uniforms.previousCameraPositionInt.z)
            + (uniforms.cameraPositionFract.z - uniforms.previousCameraPositionFract.z);
        double distSq = dx * dx + dy * dy + dz * dz;
        boolean resetHistory = !hasHistory
            || uniforms.frameCounter <= 1
            || distSq > 256.0
            || workW != lastInW || workH != lastInH
            || fullW != lastOutW || fullH != lastOutH;

        MetalCommandEncoder enc = device.encoder();
        var mappedUbo = enc.transientMemory().allocateGpuMapped(
            IridisRtShaders.RT_UNIFORMS_BYTES, 256L, GpuBuffer.USAGE_UNIFORM
        );
        packFrameUniforms(
            mappedUbo.data(), uniforms, terrain, rtScene, workW, workH,
            (float) dx, (float) dy, (float) dz, resetHistory
        );
        MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();
        long uboOff = mappedUbo.slice().offset();
        this.pendingUniformBuf = uboBuf;
        this.pendingUniformOff = uboOff;
        this.pendingResetHistory = resetHistory;
        this.pendingFrameGen = useFrameGen && device.supportsMetalFxFrameGen();

        // 1. Primary G-Buffer Pass: SOLID (HSR) + CUTOUT + TRANSLUCENT water/glass + Opaque Entities
        encodePrimaryGbufferPass(enc, uboBuf, uboOff, uniforms, terrain, captureVertexPool, worldOpaqueDraws, workW, workH);

        // 2. Hardware Ray Tracing Compute Dispatch (MTLAccelerationStructure TLAS)
        encodeRayTracingPass(enc, uboBuf, uboOff, terrain, rtScene, workW, workH);

        // 3. Hardware Apple Silicon MTL4FXTemporalDenoisedScaler (or fallback bilateral denoiser)
        boolean usedHwDenoiser = false;
        if (device.supportsMetalFxDenoiser()) {
            uniforms.modelView.get(tmpWorldToView16);
            tmpUnjitMetalProj.get(tmpViewToClip16);
            usedHwDenoiser = enc.encodeMetalFxDenoised(
                rtRadiance, gDepth, gMotion, gAlbedo, gSpecular, gNormal, gRoughness,
                rtSpecHitDist, gReactive, denoisedHdr,
                tmpWorldToView16, tmpViewToClip16,
                uniforms.jitterOffsetX, uniforms.jitterOffsetY,
                false, resetHistory
            );
        }
        if (!usedHwDenoiser) {
            encodeFallbackDenoise(enc, uboBuf, uboOff, workW, workH);
        }
        this.lastUsedHardwareDenoiser = usedHwDenoiser;
        this.hasHistory = true;
        this.lastInW = workW;
        this.lastInH = workH;
        this.lastOutW = fullW;
        this.lastOutH = fullH;

        // 4. Prepare full-res overlayDepth & clear overlayHdr, then render translucent world overlays
        copyDepthToOverlay(enc, workW, workH, fullW, fullH);
        encodeWorldTranslucentOverlays(enc, uboBuf, uboOff, uniforms, captureVertexPool, worldTranslucentDraws, fullW, fullH);

        String baseLabel = (device.isMetal4Active() ? "Metal 4 RT" : "Metal 3.2 RT")
            + (usedHwDenoiser ? " + MFX Denoiser" : " + Bilateral");
        this.activeStatusLabel = pendingFrameGen ? (baseLabel + " + FG 2x") : baseLabel;
        this.pendingFrame = true;

        if (PROFILE_ENABLED && rtScene != null) {
            profInstancesSum += rtScene.instanceCount();
            profEmittersSum += rtScene.emitterCount();
        }
    }

    /**
     * Phase B: Renders the first-person hand & held item crisply into {@code overlayHdr} using
     * {@code handProjGl} so it never ghosts through the RT temporal denoiser and receives real HDR bloom.
     */
    public void executeHandPass(
        FrameUniforms uniforms,
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> handOpaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> handTranslucentDraws,
        Matrix4f handProjGl
    ) {
        if (!pendingFrame || pendingUniformBuf == null || overlayHdr == null || handProjGl == null) return;
        boolean hasOpaque = handOpaqueDraws != null && !handOpaqueDraws.isEmpty();
        boolean hasTrans = handTranslucentDraws != null && !handTranslucentDraws.isEmpty();
        if (!hasOpaque && !hasTrans) return;

        tmpHandProjMetal.set(GL_TO_METAL_Z).mul(handProjGl);
        MetalCommandEncoder enc = device.encoder();
        encodeOverlayDrawsPass(
            enc, pendingUniformBuf, pendingUniformOff, uniforms,
            captureVertexPool, handOpaqueDraws, handTranslucentDraws,
            tmpHandProjMetal, true, true, curFullW, curFullH
        );
    }

    /**
     * Phase C: Runs separable HDR bloom + AgX filmic tonemapping + final composite into {@code sceneColor},
     * and optionally hands off the clean 3D frame + depth + motion vectors to MetalFX Frame Generation 2x.
     */
    public void finishWorldFrame(FrameUniforms uniforms, MetalTexture sceneColor) {
        if (!pendingFrame || pendingUniformBuf == null || sceneColor == null) return;
        pendingFrame = false;

        MetalCommandEncoder enc = device.encoder();
        int fullW = sceneColor.getWidth(0);
        int fullH = sceneColor.getHeight(0);
        MetalTexture finalHdrSrc = lastUsedHardwareDenoiser
            ? denoisedHdr
            : (fallbackPing ? fallbackHistA : fallbackHistB);

        // 1. Separable half-resolution HDR bloom
        encodeBloomPass(enc, finalHdrSrc);

        // 2. Final AgX Filmic Composite into sceneColor
        MetalRenderPipeline finalPso = (sceneColor.metalFormat() == MetalConst.FMT_RGBA8_UNORM)
            ? postFinalRgba8Pso : postFinalPso;
        long[] cHandles = { sceneColor.handle() };
        int[] cMips = { 0 };
        int[] cLoads = { MetalConst.LOAD_DONT_CARE };
        float[] clear = { 0f, 0f, 0f, 1f };
        long passEnc = MetalNative.passBegin(
            enc.frame(), cHandles, cMips, cLoads, clear,
            0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, fullW, fullH
        );
        if (passEnc != 0L) {
            try {
                MetalNative.passSetPipeline(passEnc, finalPso.psoHandle(), finalPso.depthStateHandle(),
                    MetalConst.CULL_NONE, true, false, 0f, 0f, false);
                MetalNative.passSetViewport(passEnc, 0, 0, fullW, fullH, 0.0, 1.0);
                MetalNative.passSetScissor(passEnc, 0, 0, fullW, fullH);
                MetalNative.passBindBuffer(passEnc, MetalConst.STAGE_FRAGMENT, 0, pendingUniformBuf.handle(), pendingUniformOff);
                MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, finalHdrSrc.handle());
                MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 1, bloomV.handle());
                MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 2, overlayHdr.handle());
                MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 3, gDepth.handle());
                MetalNative.passBindSampler(passEnc, MetalConst.STAGE_FRAGMENT, 0, linearClampSmp.handle());
                MetalNative.passBindSampler(passEnc, MetalConst.STAGE_FRAGMENT, 1, nearestClampSmp.handle());
                MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
            } finally {
                MetalNative.passEnd(passEnc);
            }
        }

        // 3. Optional Apple Silicon Hardware MetalFX Frame Generation 2x handoff
        MetalSurface surf = device.activeSurface();
        if (pendingFrameGen && device.supportsMetalFxFrameGen() && surf != null && gDepth != null && gMotion != null) {
            if (fgWorldSnapshot == null || fgWorldSnapshot.isClosed()
                || fgWorldSnapshot.getWidth(0) != fullW || fgWorldSnapshot.getHeight(0) != fullH
                || fgSnapFmt != sceneColor.metalFormat()) {
                closeTex(fgWorldSnapshot);
                fgSnapFmt = sceneColor.metalFormat();
                fgWorldSnapshot = device.createExtendedTexture(
                    "rt_fgWorldSnap", sceneColor.getFormat(), fgSnapFmt, fullW, fullH, 1, 1,
                    MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
                );
            }
            if (fgFlippedDepth == null || fgFlippedDepth.isClosed()
                || fgFlippedDepth.getWidth(0) != curWorkW || fgFlippedDepth.getHeight(0) != curWorkH) {
                closeTex(fgFlippedDepth);
                closeTex(fgFlippedMotion);
                int rtUsage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET;
                fgFlippedDepth = device.createExtendedTexture("rt_fgDepth", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT, curWorkW, curWorkH, 1, 1, MetalConst.TEX_2D, rtUsage);
                fgFlippedMotion = device.createExtendedTexture("rt_fgMotion", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RG16_FLOAT, curWorkW, curWorkH, 1, 1, MetalConst.TEX_2D, rtUsage);
            }
            // Align depth & motion vertically with OpenGL-oriented sceneColor for MTLFXFrameInterpolator
            long fgPass = MetalNative.passBegin(
                enc.frame(), new long[] { fgFlippedMotion.handle() }, new int[] { 0 }, new int[] { MetalConst.LOAD_DONT_CARE },
                new float[] { 0f, 0f, 0f, 0f }, fgFlippedDepth.handle(), MetalConst.LOAD_DONT_CARE, 1.0,
                MetalConst.LOAD_DONT_CARE, 0, curWorkW, curWorkH
            );
            if (fgPass != 0L) {
                try {
                    MetalNative.passSetPipeline(fgPass, fgFlipGuidesPso.psoHandle(), fgFlipGuidesPso.depthStateHandle(),
                        MetalConst.CULL_NONE, true, false, 0f, 0f, false);
                    MetalNative.passSetViewport(fgPass, 0, 0, curWorkW, curWorkH, 0.0, 1.0);
                    MetalNative.passSetScissor(fgPass, 0, 0, curWorkW, curWorkH);
                    MetalNative.passBindTexture(fgPass, MetalConst.STAGE_FRAGMENT, 0, gDepth.handle());
                    MetalNative.passBindTexture(fgPass, MetalConst.STAGE_FRAGMENT, 1, gMotion.handle());
                    MetalNative.passBindSampler(fgPass, MetalConst.STAGE_FRAGMENT, 0, nearestClampSmp.handle());
                    MetalNative.passDraw(fgPass, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
                } finally {
                    MetalNative.passEnd(fgPass);
                }
            }
            enc.copyTextureToTexture(sceneColor, fgWorldSnapshot, 0, 0, 0, 0, 0, fullW, fullH);
            float fovDeg = (float) Math.toDegrees(2.0 * Math.atan(1.0 / Math.max(0.01f, uniforms.unjitteredProjection.m11())));
            surf.setPendingFrameGenInput(new MetalSurface.FrameGenInput(
                fgWorldSnapshot, fgFlippedDepth, fgFlippedMotion,
                Math.max(0.001f, uniforms.frameTime),
                uniforms.near, uniforms.far, fovDeg, uniforms.aspectRatio,
                false, pendingResetHistory
            ));
        } else if (surf != null) {
            surf.setPendingFrameGenInput(null);
        }

        if (PROFILE_ENABLED) {
            recordProfile(curWorkW, curWorkH, fullW, fullH);
        }
    }

    /**
     * Standalone GPU self-test helper verifying the full RT compute + MetalFX denoiser + AgX post
     * pipeline under {@code MTL_DEBUG_LAYER=1 MTL_SHADER_VALIDATION=1} without needing a live world.
     */
    public void executeStandaloneTestFrame(
        FrameUniforms uniforms,
        MetalTexture outputTarget,
        RtWorldSceneManager.FrameScene rtScene
    ) {
        int fullW = outputTarget.getWidth(0);
        int fullH = outputTarget.getHeight(0);
        int workW = Math.max(16, (fullW * 3) / 4);
        int workH = Math.max(16, (fullH * 3) / 4);
        ensureTargets(workW, workH, fullW, fullH);

        uniforms.viewWidth = workW;
        uniforms.viewHeight = workH;
        uniforms.aspectRatio = (float) workW / (float) workH;
        uniforms.recomputeDerivedMatrices();

        MetalCommandEncoder enc = device.encoder();
        var mappedUbo = enc.transientMemory().allocateGpuMapped(
            IridisRtShaders.RT_UNIFORMS_BYTES, 256L, GpuBuffer.USAGE_UNIFORM
        );
        packFrameUniforms(mappedUbo.data(), uniforms, null, rtScene, workW, workH, 0f, 0f, 0f, !hasHistory);
        MetalBuffer uboBuf = (MetalBuffer) mappedUbo.slice().buffer();
        long uboOff = mappedUbo.slice().offset();
        this.pendingUniformBuf = uboBuf;
        this.pendingUniformOff = uboOff;
        this.pendingResetHistory = !hasHistory;
        this.pendingFrameGen = false;

        // Clear G-Buffer to sky state (depth=1.0, albedo=1, reactive=0.25)
        long[] cHandles = {
            gAlbedo.handle(), gSpecular.handle(), gNormal.handle(),
            gRoughness.handle(), gMatInfo.handle(), gMotion.handle(), gReactive.handle()
        };
        int[] mips = new int[7];
        int[] loads = {
            MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR,
            MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR
        };
        float[] clears = {
            1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f,
            0f, 1f, 0f, 1f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 0f,
            0.25f, 0f, 0f, 0f
        };
        long gPass = MetalNative.passBegin(
            enc.frame(), cHandles, mips, loads, clears,
            gDepth.handle(), MetalConst.LOAD_CLEAR, 1.0, MetalConst.LOAD_DONT_CARE, 0, workW, workH
        );
        if (gPass != 0L) MetalNative.passEnd(gPass);

        encodeRayTracingPass(enc, uboBuf, uboOff, null, rtScene, workW, workH);

        boolean usedHw = false;
        if (device.supportsMetalFxDenoiser()) {
            uniforms.modelView.get(tmpWorldToView16);
            tmpUnjitMetalProj.get(tmpViewToClip16);
            usedHw = enc.encodeMetalFxDenoised(
                rtRadiance, gDepth, gMotion, gAlbedo, gSpecular, gNormal, gRoughness,
                rtSpecHitDist, gReactive, denoisedHdr,
                tmpWorldToView16, tmpViewToClip16, 0f, 0f, false, !hasHistory
            );
        }
        if (!usedHw) {
            encodeFallbackDenoise(enc, uboBuf, uboOff, workW, workH);
        }
        this.lastUsedHardwareDenoiser = usedHw;
        this.hasHistory = true;

        // Clear overlayHdr to transparent black
        long ovPass = MetalNative.passBegin(
            enc.frame(), new long[] { overlayHdr.handle() }, new int[] { 0 }, new int[] { MetalConst.LOAD_CLEAR },
            new float[] { 0f, 0f, 0f, 0f }, 0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, fullW, fullH
        );
        if (ovPass != 0L) MetalNative.passEnd(ovPass);

        this.pendingFrame = true;
        finishWorldFrame(uniforms, outputTarget);
    }

    private void encodePrimaryGbufferPass(
        MetalCommandEncoder enc,
        MetalBuffer uboBuf,
        long uboOff,
        FrameUniforms uniforms,
        TerrainDrawFrame terrain,
        float[] captureVertexPool,
        List<GeometryDrawCapture.CapturedDraw> worldOpaqueDraws,
        int w,
        int h
    ) {
        long[] cHandles = {
            gAlbedo.handle(), gSpecular.handle(), gNormal.handle(),
            gRoughness.handle(), gMatInfo.handle(), gMotion.handle(), gReactive.handle()
        };
        int[] mips = new int[7];
        int[] loads = {
            MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR,
            MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR, MetalConst.LOAD_CLEAR
        };
        // Sky clear defaults: albedo=(1,1,1), normal=(0,1,0), roughness=1.0, reactive=0.25 -> clean MetalFX sky!
        float[] clears = {
            1f, 1f, 1f, 1f,
            0f, 0f, 0f, 0f,
            0f, 1f, 0f, 1f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 0f,
            0.25f, 0f, 0f, 0f
        };

        long passEnc = MetalNative.passBegin(
            enc.frame(), cHandles, mips, loads, clears,
            gDepth.handle(), MetalConst.LOAD_CLEAR, 1.0, MetalConst.LOAD_DONT_CARE, 0, w, h
        );
        if (passEnc == 0L) return;

        try {
            MetalNative.passSetViewport(passEnc, 0, 0, w, h, 0.0, 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, w, h);

            int vfStages = MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT;
            MetalNative.passBindBuffer(passEnc, vfStages, 0, uboBuf.handle(), uboOff);

            long atlasH = terrain.blocksAtlasTexHandle() != 0L ? terrain.blocksAtlasTexHandle() : defaultWhiteTex.handle();
            long normH  = terrain.normalAtlasTexHandle() != 0L ? terrain.normalAtlasTexHandle() : defaultWhiteTex.handle();
            long specH  = terrain.specularAtlasTexHandle() != 0L ? terrain.specularAtlasTexHandle() : defaultWhiteTex.handle();
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, atlasH);
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 1, normH);
            MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 2, specH);
            MetalNative.passBindSampler(passEnc, MetalConst.STAGE_FRAGMENT, 0, nearestClampSmp.handle());

            if (terrain.chunkSectionInfos() != null) {
                MetalNative.passSetVertexBuffer(
                    passEnc, MetalConst.VERTEX_BUFFER_BASE,
                    terrain.chunkSectionInfos().handle(), terrain.chunkSectionInfosOffset()
                );
                if (!terrain.solidBatches().isEmpty()) {
                    MetalNative.passSetPipeline(
                        passEnc, terrainSolidPso.psoHandle(), terrainSolidPso.depthStateHandle(),
                        MetalConst.CULL_BACK, true, false, 0f, 0f, false
                    );
                    drawTerrainBatches(passEnc, terrain.solidBatches());
                }
                if (!terrain.cutoutBatches().isEmpty()) {
                    MetalNative.passSetPipeline(
                        passEnc, terrainCutoutPso.psoHandle(), terrainCutoutPso.depthStateHandle(),
                        MetalConst.CULL_NONE, true, false, 0f, 0f, false
                    );
                    drawTerrainBatches(passEnc, terrain.cutoutBatches());
                }
                // Translucent terrain (water, ice, stained glass, clear glass) writes primary RT surface
                // so iridis_rt_trace evaluates physical reflections + Snell refraction + caustics!
                if (!terrain.translucentBatches().isEmpty()) {
                    MetalNative.passSetPipeline(
                        passEnc, terrainTranslucentPso.psoHandle(), terrainTranslucentPso.depthStateHandle(),
                        MetalConst.CULL_NONE, true, false, 0f, 0f, false
                    );
                    drawTerrainBatches(passEnc, terrain.translucentBatches());
                }
            }

            // Opaque entities, mobs, chests, signs inside the SAME Apple Silicon TBDR pass!
            if (captureVertexPool != null && worldOpaqueDraws != null && !worldOpaqueDraws.isEmpty()) {
                drawEntitiesIntoGbufferPass(enc, passEnc, uniforms, captureVertexPool, worldOpaqueDraws);
            }
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private void drawEntitiesIntoGbufferPass(
        MetalCommandEncoder enc,
        long passEnc,
        FrameUniforms uniforms,
        float[] vertexPool,
        List<GeometryDrawCapture.CapturedDraw> draws
    ) {
        int totalVerts = 0;
        for (var d : draws) {
            if (d.primitiveType() == MetalConst.PRIM_TRIANGLE && d.vertexCount() > 0) {
                totalVerts += d.vertexCount();
            }
        }
        if (totalVerts <= 0) return;

        var mappedVb = enc.transientMemory().allocateGpuMapped(
            (long) totalVerts * GeometryDrawCapture.VERTEX_STRIDE_BYTES, 256L, GpuBuffer.USAGE_VERTEX
        );
        var fb = mappedVb.data().duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        int[] vertOffsets = new int[draws.size()];
        int cursor = 0;
        for (int i = 0; i < draws.size(); i++) {
            var d = draws.get(i);
            vertOffsets[i] = cursor;
            if (d.primitiveType() == MetalConst.PRIM_TRIANGLE && d.vertexCount() > 0) {
                fb.put(vertexPool, d.vertexPoolOffset(), d.vertexCount() * GeometryDrawCapture.VERTEX_FLOATS);
                cursor += d.vertexCount();
            }
        }
        MetalBuffer vbBuf = (MetalBuffer) mappedVb.slice().buffer();
        MetalNative.passSetVertexBuffer(passEnc, MetalConst.VERTEX_BUFFER_BASE, vbBuf.handle(), mappedVb.slice().offset());

        int vfStages = MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT;
        int lastCull = -1;
        long lastTex = -1L;
        long lastSmp = -1L;
        for (int i = 0; i < draws.size(); i++) {
            var d = draws.get(i);
            if (d.primitiveType() != MetalConst.PRIM_TRIANGLE || d.vertexCount() <= 0) continue;

            int cull = d.cullMode();
            if (cull != lastCull) {
                MetalNative.passSetPipeline(
                    passEnc, entityGbufPso.psoHandle(), entityGbufPso.depthStateHandle(),
                    cull, true, false, 0f, 0f, false
                );
                lastCull = cull;
            }

            tmpDrawMv.set(uniforms.bobMatrix).mul(d.modelViewMat());
            var dUbo = enc.transientMemory().allocateGpuMapped(160L, 256L, GpuBuffer.USAGE_UNIFORM);
            ByteBuffer bb = dUbo.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            putMat4(bb, 0, tmpDrawMv);
            putMat4(bb, 64, d.textureMat());
            bb.putFloat(128, d.entityColor().x);
            bb.putFloat(132, d.entityColor().y);
            bb.putFloat(136, d.entityColor().z);
            bb.putFloat(140, d.entityColor().w);
            float emit = (d.category() == GeometryDrawCapture.Category.SPIDER_EYES) ? 2.5f : 0.0f;
            float react = (d.category() == GeometryDrawCapture.Category.BLOCK_ENTITY) ? 0.20f : 0.80f;
            bb.putFloat(144, emit);
            bb.putFloat(148, react);
            bb.putFloat(152, 0.0f);
            bb.putFloat(156, 0.0f);
            MetalNative.passBindBuffer(passEnc, vfStages, 1, ((MetalBuffer) dUbo.slice().buffer()).handle(), dUbo.slice().offset());

            long texH = d.tex0Handle() != 0L ? d.tex0Handle() : defaultWhiteTex.handle();
            long smpH = d.tex0Repeat()
                ? (d.tex0Linear() ? linearRepeatSmp.handle() : nearestRepeatSmp.handle())
                : (d.tex0Linear() ? linearClampSmp.handle() : nearestClampSmp.handle());
            if (texH != lastTex) {
                MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, texH);
                lastTex = texH;
            }
            if (smpH != lastSmp) {
                MetalNative.passBindSampler(passEnc, MetalConst.STAGE_FRAGMENT, 0, smpH);
                lastSmp = smpH;
            }
            MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, vertOffsets[i], d.vertexCount(), 1, 0);
        }
    }

    private void encodeRayTracingPass(
        MetalCommandEncoder enc,
        MetalBuffer uboBuf,
        long uboOff,
        TerrainDrawFrame terrain,
        RtWorldSceneManager.FrameScene rtScene,
        int w,
        int h
    ) {
        long tlasHandle = (rtScene != null && rtScene.isReady()) ? rtScene.tlasHandle() : dummyTlasHandle;
        long instBufH = (rtScene != null && rtScene.instanceMetaBuf() != null) ? rtScene.instanceMetaBuf().handle() : uboBuf.handle();
        long instOff  = (rtScene != null && rtScene.instanceMetaBuf() != null) ? rtScene.instanceMetaOffset() : uboOff;
        long emitBufH = (rtScene != null && rtScene.emitterBuf() != null) ? rtScene.emitterBuf().handle() : uboBuf.handle();
        long emitOff  = (rtScene != null && rtScene.emitterBuf() != null) ? rtScene.emitterOffset() : uboOff;
        long[] residents = (rtScene != null && rtScene.isReady())
            ? rtScene.residentResources()
            : (device.isMetal4Active() || dummyBlasHandle == 0L ? null : new long[] { dummyBlasHandle });

        long atlasH = (terrain != null && terrain.blocksAtlasTexHandle() != 0L)
            ? terrain.blocksAtlasTexHandle() : defaultWhiteTex.handle();

        long[] bufs = { uboBuf.handle(), 0L, instBufH, emitBufH };
        long[] offs = { uboOff, 0L, instOff, emitOff };
        long[] texs = {
            gAlbedo.handle(),       // 0
            gSpecular.handle(),     // 1
            gNormal.handle(),       // 2
            gRoughness.handle(),    // 3
            gMatInfo.handle(),      // 4
            gDepth.handle(),        // 5
            atlasH,                 // 6
            rtRadiance.handle(),    // 7
            rtSpecHitDist.handle(), // 8
            gMotion.handle()        // 9
        };
        long[] smps = { nearestClampSmp.handle() };

        enc.dispatchRayTracingCompute(
            rtTraceCso,
            (w + 7) / 8, (h + 7) / 8, 1,
            tlasHandle, 1,
            residents,
            bufs, offs, texs, smps
        );
    }

    private void encodeFallbackDenoise(
        MetalCommandEncoder enc,
        MetalBuffer uboBuf,
        long uboOff,
        int w,
        int h
    ) {
        if (fallbackHistA == null || fallbackHistB == null) {
            int rwUsage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET | MetalConst.TEX_USAGE_STORAGE;
            fallbackHistA = device.createExtendedTexture("rt_histA", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, rwUsage);
            fallbackHistB = device.createExtendedTexture("rt_histB", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA16_FLOAT, w, h, 1, 1, MetalConst.TEX_2D, rwUsage);
        }
        MetalTexture prevTex = fallbackPing ? fallbackHistA : fallbackHistB;
        MetalTexture nextTex = fallbackPing ? fallbackHistB : fallbackHistA;
        fallbackPing = !fallbackPing;

        enc.dispatchCompute(
            fallbackDenoiseCso,
            (w + 7) / 8, (h + 7) / 8, 1,
            new long[] { uboBuf.handle() },
            new long[] { uboOff },
            new long[] {
                rtRadiance.handle(), prevTex.handle(), gNormal.handle(),
                gDepth.handle(), gMotion.handle(), gReactive.handle(), nextTex.handle()
            },
            new long[] { linearClampSmp.handle() }
        );
    }

    private void copyDepthToOverlay(MetalCommandEncoder enc, int workW, int workH, int fullW, int fullH) {
        if (workW == fullW && workH == fullH) {
            enc.copyTextureToTexture(gDepth, overlayDepth, 0, 0, 0, 0, 0, fullW, fullH);
            return;
        }
        long passEnc = MetalNative.passBegin(
            enc.frame(), new long[0], new int[0], new int[0], new float[0],
            overlayDepth.handle(), MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, fullW, fullH
        );
        if (passEnc != 0L) {
            try {
                MetalNative.passSetPipeline(passEnc, depthBlitPso.psoHandle(), depthBlitPso.depthStateHandle(),
                    MetalConst.CULL_NONE, true, false, 0f, 0f, false);
                MetalNative.passSetViewport(passEnc, 0, 0, fullW, fullH, 0.0, 1.0);
                MetalNative.passSetScissor(passEnc, 0, 0, fullW, fullH);
                MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, gDepth.handle());
                MetalNative.passBindSampler(passEnc, MetalConst.STAGE_FRAGMENT, 0, nearestClampSmp.handle());
                MetalNative.passDraw(passEnc, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
            } finally {
                MetalNative.passEnd(passEnc);
            }
        }
    }

    private void encodeWorldTranslucentOverlays(
        MetalCommandEncoder enc,
        MetalBuffer uboBuf,
        long uboOff,
        FrameUniforms uniforms,
        float[] vertexPool,
        List<GeometryDrawCapture.CapturedDraw> translucentDraws,
        int fullW,
        int fullH
    ) {
        if (vertexPool == null || translucentDraws == null || translucentDraws.isEmpty()) {
            long passEnc = MetalNative.passBegin(
                enc.frame(), new long[] { overlayHdr.handle() }, new int[] { 0 }, new int[] { MetalConst.LOAD_CLEAR },
                new float[] { 0f, 0f, 0f, 0f }, 0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, fullW, fullH
            );
            if (passEnc != 0L) MetalNative.passEnd(passEnc);
            return;
        }
        encodeOverlayDrawsPass(
            enc, uboBuf, uboOff, uniforms, vertexPool,
            List.of(), translucentDraws, tmpUnjitMetalProj, false, false, fullW, fullH
        );
    }

    private void encodeOverlayDrawsPass(
        MetalCommandEncoder enc,
        MetalBuffer uboBuf,
        long uboOff,
        FrameUniforms uniforms,
        float[] vertexPool,
        List<GeometryDrawCapture.CapturedDraw> opaqueDraws,
        List<GeometryDrawCapture.CapturedDraw> transDraws,
        Matrix4f projMetal,
        boolean isHandPass,
        boolean preserveColor,
        int fullW,
        int fullH
    ) {
        int nOp = opaqueDraws != null ? opaqueDraws.size() : 0;
        int nTr = transDraws != null ? transDraws.size() : 0;
        int totalVerts = 0;
        for (int i = 0; i < nOp; i++) totalVerts += Math.max(0, opaqueDraws.get(i).vertexCount());
        for (int i = 0; i < nTr; i++) totalVerts += Math.max(0, transDraws.get(i).vertexCount());

        long passEnc = MetalNative.passBegin(
            enc.frame(),
            new long[] { overlayHdr.handle() },
            new int[] { 0 },
            new int[] { preserveColor ? MetalConst.LOAD_LOAD : MetalConst.LOAD_CLEAR },
            new float[] { 0f, 0f, 0f, 0f },
            overlayDepth.handle(),
            isHandPass ? MetalConst.LOAD_CLEAR : MetalConst.LOAD_LOAD,
            1.0,
            MetalConst.LOAD_DONT_CARE, 0, fullW, fullH
        );
        if (passEnc == 0L) return;
        try {
            if (totalVerts <= 0) return;
            var mappedVb = enc.transientMemory().allocateGpuMapped(
                (long) totalVerts * GeometryDrawCapture.VERTEX_STRIDE_BYTES, 256L, GpuBuffer.USAGE_VERTEX
            );
            var fb = mappedVb.data().duplicate().order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            int[] opOffs = new int[nOp];
            int[] trOffs = new int[nTr];
            int cursor = 0;
            for (int i = 0; i < nOp; i++) {
                var d = opaqueDraws.get(i);
                opOffs[i] = cursor;
                if (d.vertexCount() > 0) {
                    fb.put(vertexPool, d.vertexPoolOffset(), d.vertexCount() * GeometryDrawCapture.VERTEX_FLOATS);
                    cursor += d.vertexCount();
                }
            }
            for (int i = 0; i < nTr; i++) {
                var d = transDraws.get(i);
                trOffs[i] = cursor;
                if (d.vertexCount() > 0) {
                    fb.put(vertexPool, d.vertexPoolOffset(), d.vertexCount() * GeometryDrawCapture.VERTEX_FLOATS);
                    cursor += d.vertexCount();
                }
            }
            MetalBuffer vbBuf = (MetalBuffer) mappedVb.slice().buffer();

            MetalNative.passSetViewport(passEnc, 0, 0, fullW, fullH, 0.0, isHandPass ? 0.125 : 1.0);
            MetalNative.passSetScissor(passEnc, 0, 0, fullW, fullH);
            MetalNative.passSetVertexBuffer(passEnc, MetalConst.VERTEX_BUFFER_BASE, vbBuf.handle(), mappedVb.slice().offset());
            int vfStages = MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT;
            MetalNative.passBindBuffer(passEnc, vfStages, 0, uboBuf.handle(), uboOff);

            if (nOp > 0) {
                emitOverlayDrawList(enc, passEnc, uniforms, opaqueDraws, opOffs, projMetal, isHandPass, false);
            }
            if (nTr > 0) {
                emitOverlayDrawList(enc, passEnc, uniforms, transDraws, trOffs, projMetal, isHandPass, true);
            }
        } finally {
            MetalNative.passEnd(passEnc);
        }
    }

    private void emitOverlayDrawList(
        MetalCommandEncoder enc,
        long passEnc,
        FrameUniforms uniforms,
        List<GeometryDrawCapture.CapturedDraw> draws,
        int[] vertOffsets,
        Matrix4f projMetal,
        boolean isHandPass,
        boolean translucentList
    ) {
        int vfStages = MetalConst.STAGE_VERTEX | MetalConst.STAGE_FRAGMENT;
        long lastPso = 0L;
        long lastDs = 0L;
        int lastCull = -1;
        long lastTex = -1L;
        long lastSmp = -1L;

        for (int i = 0; i < draws.size(); i++) {
            var d = draws.get(i);
            if (d.vertexCount() <= 0) continue;

            MetalRenderPipeline pso;
            if (d.additive()) {
                pso = overlayAddPso;
            } else if (translucentList || d.translucent()) {
                pso = overlayAlphaPso;
            } else {
                pso = overlayOpaquePso;
            }
            boolean depthWrite = isHandPass ? !translucentList : d.depthWrite();
            long dsH = device.depthState(MetalConst.COMPARE_LEQUAL, depthWrite);
            int cull = d.cullMode();
            if (pso.psoHandle() != lastPso || dsH != lastDs || cull != lastCull) {
                MetalNative.passSetPipeline(passEnc, pso.psoHandle(), dsH, cull, true, false, 0f, 0f, false);
                lastPso = pso.psoHandle();
                lastDs = dsH;
                lastCull = cull;
            }

            if (isHandPass) {
                tmpDrawMv.set(d.modelViewMat());
            } else {
                tmpDrawMv.set(uniforms.bobMatrix).mul(d.modelViewMat());
            }

            var dUbo = enc.transientMemory().allocateGpuMapped(224L, 256L, GpuBuffer.USAGE_UNIFORM);
            ByteBuffer bb = dUbo.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
            putMat4(bb, 0, tmpDrawMv);
            putMat4(bb, 64, projMetal);
            putMat4(bb, 128, d.textureMat());
            bb.putFloat(192, d.entityColor().x);
            bb.putFloat(196, d.entityColor().y);
            bb.putFloat(200, d.entityColor().z);
            bb.putFloat(204, d.entityColor().w);

            boolean unlit = d.category() == GeometryDrawCapture.Category.LINE
                || d.category() == GeometryDrawCapture.Category.BEACON_BEAM
                || d.category() == GeometryDrawCapture.Category.LIGHTNING
                || d.category() == GeometryDrawCapture.Category.ARMOR_GLINT;
            float emitBoost = 0.0f;
            if (isHandPass && uniforms.heldBlockLightValue >= 3) {
                emitBoost = 0.95f * (uniforms.heldBlockLightValue / 15.0f);
            } else if (d.category() == GeometryDrawCapture.Category.BEACON_BEAM) {
                emitBoost = 2.8f;
            } else if (d.category() == GeometryDrawCapture.Category.LIGHTNING) {
                emitBoost = 4.0f;
            }
            bb.putFloat(208, emitBoost);
            bb.putFloat(212, isHandPass ? 1.0f : 0.0f);
            bb.putFloat(216, unlit ? 1.0f : 0.0f);
            bb.putFloat(220, 1.0f);
            MetalNative.passBindBuffer(passEnc, vfStages, 1, ((MetalBuffer) dUbo.slice().buffer()).handle(), dUbo.slice().offset());

            long texH = d.tex0Handle() != 0L ? d.tex0Handle() : defaultWhiteTex.handle();
            long smpH = d.tex0Repeat()
                ? (d.tex0Linear() ? linearRepeatSmp.handle() : nearestRepeatSmp.handle())
                : (d.tex0Linear() ? linearClampSmp.handle() : nearestClampSmp.handle());
            if (texH != lastTex) {
                MetalNative.passBindTexture(passEnc, MetalConst.STAGE_FRAGMENT, 0, texH);
                lastTex = texH;
            }
            if (smpH != lastSmp) {
                MetalNative.passBindSampler(passEnc, MetalConst.STAGE_FRAGMENT, 0, smpH);
                lastSmp = smpH;
            }
            MetalNative.passDraw(passEnc, d.primitiveType(), vertOffsets[i], d.vertexCount(), 1, 0);
        }
    }

    private void encodeBloomPass(MetalCommandEncoder enc, MetalTexture hdrSrc) {
        int bw = bloomH.getWidth(0);
        int bh = bloomH.getHeight(0);
        int[] mips = { 0 };
        int[] loads = { MetalConst.LOAD_DONT_CARE };
        float[] clear = { 0f, 0f, 0f, 1f };

        long p1 = MetalNative.passBegin(
            enc.frame(), new long[] { bloomH.handle() }, mips, loads, clear,
            0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, bw, bh
        );
        if (p1 != 0L) {
            try {
                MetalNative.passSetPipeline(p1, bloomExtractHPso.psoHandle(), bloomExtractHPso.depthStateHandle(),
                    MetalConst.CULL_NONE, true, false, 0f, 0f, false);
                MetalNative.passSetViewport(p1, 0, 0, bw, bh, 0.0, 1.0);
                MetalNative.passSetScissor(p1, 0, 0, bw, bh);
                MetalNative.passBindTexture(p1, MetalConst.STAGE_FRAGMENT, 0, hdrSrc.handle());
                MetalNative.passBindTexture(p1, MetalConst.STAGE_FRAGMENT, 1, overlayHdr.handle());
                MetalNative.passBindSampler(p1, MetalConst.STAGE_FRAGMENT, 0, linearClampSmp.handle());
                MetalNative.passDraw(p1, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
            } finally {
                MetalNative.passEnd(p1);
            }
        }

        long p2 = MetalNative.passBegin(
            enc.frame(), new long[] { bloomV.handle() }, mips, loads, clear,
            0L, MetalConst.LOAD_DONT_CARE, 1.0, MetalConst.LOAD_DONT_CARE, 0, bw, bh
        );
        if (p2 != 0L) {
            try {
                MetalNative.passSetPipeline(p2, bloomVPso.psoHandle(), bloomVPso.depthStateHandle(),
                    MetalConst.CULL_NONE, true, false, 0f, 0f, false);
                MetalNative.passSetViewport(p2, 0, 0, bw, bh, 0.0, 1.0);
                MetalNative.passSetScissor(p2, 0, 0, bw, bh);
                MetalNative.passBindTexture(p2, MetalConst.STAGE_FRAGMENT, 0, bloomH.handle());
                MetalNative.passBindSampler(p2, MetalConst.STAGE_FRAGMENT, 0, linearClampSmp.handle());
                MetalNative.passDraw(p2, MetalConst.PRIM_TRIANGLE, 0, 3, 1, 0);
            } finally {
                MetalNative.passEnd(p2);
            }
        }
    }

    private void drawTerrainBatches(long passEnc, List<TerrainDrawFrame.Batch> batches) {
        long lastVb = 0L;
        long lastOff = -1L;
        for (TerrainDrawFrame.Batch b : batches) {
            if (b.drawCount() <= 0 || b.vertexBuffer() == null || b.indexBuffer() == null || b.indirectBuffer() == null) {
                continue;
            }
            long vh = b.vertexBuffer().handle();
            long vo = b.vertexBufferOffset();
            if (vh != lastVb || vo != lastOff) {
                MetalNative.passBindBuffer(
                    passEnc, MetalConst.STAGE_VERTEX, GlslCompatibilityTransformer.TERRAIN_VERTEX_BUFFER_BINDING, vh, vo
                );
                lastVb = vh;
                lastOff = vo;
            }
            MetalNative.passDrawIndexedIndirect(
                passEnc, MetalConst.PRIM_TRIANGLE, b.indexType(),
                b.indexBuffer().handle(), b.indexBufferOffset(),
                b.indirectBuffer().handle(), b.indirectOffset(),
                b.drawCount(), 20
            );
        }
    }

    private void packFrameUniforms(
        ByteBuffer raw,
        FrameUniforms u,
        TerrainDrawFrame terrain,
        RtWorldSceneManager.FrameScene rtScene,
        int workW,
        int workH,
        float camDx,
        float camDy,
        float camDz,
        boolean resetHistory
    ) {
        ByteBuffer bb = raw.duplicate().order(ByteOrder.LITTLE_ENDIAN);

        tmpMetalProj.set(GL_TO_METAL_Z).mul(u.projection);
        Matrix4f unjGl = (u.unjitteredProjection.m00() != 0.0f || u.unjitteredProjection.m11() != 0.0f)
            ? u.unjitteredProjection : u.projection;
        tmpUnjitMetalProj.set(GL_TO_METAL_Z).mul(unjGl);
        Matrix4f prevUnjGl = (u.previousUnjitteredProjection.m00() != 0.0f || u.previousUnjitteredProjection.m11() != 0.0f)
            ? u.previousUnjitteredProjection : unjGl;
        tmpPrevUnjitMetalProj.set(GL_TO_METAL_Z).mul(prevUnjGl);

        tmpViewProj.set(tmpMetalProj).mul(u.modelView);
        tmpViewProj.invert(tmpInvViewProj);
        tmpPrevViewProj.set(tmpPrevUnjitMetalProj).mul(u.previousModelView);

        tmpUnjitMetalProj.invert(tmpInvUnjitProj);
        tmpSkyCurrToPrev.set(tmpPrevUnjitMetalProj).mul(u.previousModelView).mul(u.modelViewInverse).mul(tmpInvUnjitProj);

        putMat4(bb, 0, u.modelView);
        putMat4(bb, 64, u.modelViewInverse);
        putMat4(bb, 128, tmpMetalProj);
        putMat4(bb, 192, tmpUnjitMetalProj);
        putMat4(bb, 256, tmpViewProj);
        putMat4(bb, 320, tmpInvViewProj);
        putMat4(bb, 384, tmpPrevViewProj);

        // 448: cameraPosFractAndTime
        bb.putFloat(448, u.cameraPositionFract.x);
        bb.putFloat(452, u.cameraPositionFract.y);
        bb.putFloat(456, u.cameraPositionFract.z);
        bb.putFloat(460, u.frameTimeCounter);

        // 464: cameraBlockPosAndFrame
        bb.putInt(464, u.cameraPositionInt.x);
        bb.putInt(468, u.cameraPositionInt.y);
        bb.putInt(472, u.cameraPositionInt.z);
        bb.putInt(476, u.frameCounter);

        // 480: cameraDeltaAndReset
        bb.putFloat(480, camDx);
        bb.putFloat(484, camDy);
        bb.putFloat(488, camDz);
        bb.putFloat(492, resetHistory ? 1.0f : 0.0f);

        // 496: world-space sunDir (transform view-space u.sunPosition back to world via modelViewInverse)
        tmpVec4.set(u.sunPosition.x, u.sunPosition.y, u.sunPosition.z, 0.0f).mul(u.modelViewInverse);
        float sLen = (float) Math.sqrt(tmpVec4.x * tmpVec4.x + tmpVec4.y * tmpVec4.y + tmpVec4.z * tmpVec4.z);
        float sx = sLen > 1e-4f ? tmpVec4.x / sLen : 0.35f;
        float sy = sLen > 1e-4f ? tmpVec4.y / sLen : 0.85f;
        float sz = sLen > 1e-4f ? tmpVec4.z / sLen : 0.38f;
        bb.putFloat(496, sx);
        bb.putFloat(500, sy);
        bb.putFloat(504, sz);
        bb.putFloat(508, sy);

        // 512: world-space moonDir
        bb.putFloat(512, -sx);
        bb.putFloat(516, -sy);
        bb.putFloat(520, -sz);
        bb.putFloat(524, u.moonPhase / 8.0f);

        // 528: skyColorAndRain (linearized)
        bb.putFloat(528, (float) Math.pow(Math.max(0.0f, u.skyColor.x), 2.2));
        bb.putFloat(532, (float) Math.pow(Math.max(0.0f, u.skyColor.y), 2.2));
        bb.putFloat(536, (float) Math.pow(Math.max(0.0f, u.skyColor.z), 2.2));
        bb.putFloat(540, u.rainStrength);

        // 544: fogColorAndWetness (linearized)
        bb.putFloat(544, (float) Math.pow(Math.max(0.0f, u.fogColor.x), 2.2));
        bb.putFloat(548, (float) Math.pow(Math.max(0.0f, u.fogColor.y), 2.2));
        bb.putFloat(552, (float) Math.pow(Math.max(0.0f, u.fogColor.z), 2.2));
        bb.putFloat(556, u.wetness);

        // 560: resolutionAndNearFar
        bb.putFloat(560, workW);
        bb.putFloat(564, workH);
        bb.putFloat(568, u.near);
        bb.putFloat(572, u.far);

        // 576: rtOptions1
        bb.putFloat(576, optGiStrength);
        bb.putFloat(580, optColoredLightsStrength);
        bb.putFloat(584, optMaxReflRoughness);
        bb.putFloat(588, optSunSoftness);

        // 592: rtOptions2
        bb.putFloat(592, optExposure);
        bb.putFloat(596, optBloomStrength);
        bb.putFloat(600, optAutoPbr ? 1.0f : 0.0f);
        bb.putFloat(604, optWaterCaustics ? 1.0f : 0.0f);

        // 608: envFlags
        float dimId = "world-1".equals(dimension) ? 1.0f : ("world1".equals(dimension) ? 2.0f : 0.0f);
        bb.putFloat(608, dimId);
        bb.putFloat(612, (float) u.isEyeInWater);
        bb.putFloat(616, u.nightVision);
        bb.putFloat(620, u.thunderStrength);

        // 624: sceneCounts
        bb.putInt(624, (rtScene != null && rtScene.isReady()) ? rtScene.instanceCount() : 0);
        bb.putInt(628, rtScene != null ? rtScene.emitterCount() : 0);
        bb.putInt(632, (terrain != null && terrain.normalAtlasTexHandle() != 0L) ? 1 : 0);
        bb.putInt(636, (terrain != null && terrain.specularAtlasTexHandle() != 0L) ? 1 : 0);

        // 640: heldLightInfo
        int heldLvl = Math.max(u.heldBlockLightValue, u.heldBlockLightValue2);
        int heldMat = u.heldBlockLightValue >= u.heldBlockLightValue2 ? u.heldItemId : u.heldItemId2;
        if (heldLvl > 0) {
            RtMaterialTable.resolveEmitterColor(
                RtMaterialTable.isEmitterId(heldMat) ? heldMat : RtMaterialTable.MAT_EMIT_TORCH,
                heldLvl, tmpHeldRgbi
            );
            bb.putFloat(640, tmpHeldRgbi[0]);
            bb.putFloat(644, tmpHeldRgbi[1]);
            bb.putFloat(648, tmpHeldRgbi[2]);
            bb.putFloat(652, tmpHeldRgbi[3]);
        } else {
            bb.putFloat(640, 0f);
            bb.putFloat(644, 0f);
            bb.putFloat(648, 0f);
            bb.putFloat(652, 0f);
        }

        // 656: skyCurrToPrevClip
        putMat4(bb, 656, tmpSkyCurrToPrev);
    }

    private void recordProfile(int workW, int workH, int fullW, int fullH) {
        long now = System.nanoTime();
        if (profWindowStartNs == 0L) profWindowStartNs = now;
        profFrames++;
        profGpuSumNs += device.lastGpuTimeNs();
        long elapsed = now - profWindowStartNs;
        if (elapsed >= 4_000_000_000L && profFrames > 0) {
            double fps = profFrames / (elapsed / 1e9);
            double gpuMs = profGpuSumNs / (profFrames * 1e6);
            int fgInterp = device.activeSurface() != null ? device.activeSurface().interpolatedFramesPresented() : 0;
            LOGGER.info(String.format(
                "Iridis RT Profile [%dx%d->%dx%d %s]: %.1f FPS | GPU=%.2f ms | TLAS=%d insts, %d emitters | fgInterp=%d",
                workW, workH, fullW, fullH, activeStatusLabel, fps, gpuMs,
                profInstancesSum / profFrames, profEmittersSum / profFrames, fgInterp
            ));
            profWindowStartNs = now;
            profFrames = 0;
            profGpuSumNs = 0L;
            profInstancesSum = 0;
            profEmittersSum = 0;
        }
    }

    private static void putMat4(ByteBuffer bb, int offset, Matrix4f m) {
        if (m == null) {
            for (int i = 0; i < 16; i++) bb.putFloat(offset + i * 4, (i % 5 == 0) ? 1.0f : 0.0f);
            return;
        }
        m.get(offset, bb);
    }

    private static float readFloatOpt(ShaderPack pack, Map<String, String> overrides, String key, float def) {
        String val = overrides != null ? overrides.get(key) : null;
        if (val == null && pack != null) {
            ShaderOption opt = pack.options().get(key);
            if (opt != null) val = opt.defaultValue();
        }
        if (val != null) {
            try {
                return Float.parseFloat(val.strip());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static boolean readBoolOpt(ShaderPack pack, Map<String, String> overrides, String key, boolean def) {
        String val = overrides != null ? overrides.get(key) : null;
        if (val == null && pack != null) {
            ShaderOption opt = pack.options().get(key);
            if (opt != null) val = opt.defaultValue();
        }
        if (val == null) return def;
        String v = val.strip().toLowerCase();
        if ("false".equals(v) || "0".equals(v) || "off".equals(v)) return false;
        if ("true".equals(v) || "1".equals(v) || "on".equals(v)) return true;
        return def;
    }

    @Override
    public void close() {
        destroyTargets();
        sceneManager.close();
        closePso(terrainSolidPso);
        closePso(terrainCutoutPso);
        closePso(terrainTranslucentPso);
        closePso(entityGbufPso);
        if (rtTraceCso != null && !rtTraceCso.isClosed()) rtTraceCso.close();
        if (fallbackDenoiseCso != null && !fallbackDenoiseCso.isClosed()) fallbackDenoiseCso.close();
        closePso(depthBlitPso);
        closePso(overlayOpaquePso);
        closePso(overlayAlphaPso);
        closePso(overlayAddPso);
        closePso(bloomExtractHPso);
        closePso(bloomVPso);
        closePso(postFinalPso);
        closePso(postFinalRgba8Pso);
        closePso(fgFlipGuidesPso);
        if (nearestClampSmp != null) nearestClampSmp.close();
        if (linearClampSmp != null) linearClampSmp.close();
        if (nearestRepeatSmp != null) nearestRepeatSmp.close();
        if (linearRepeatSmp != null) linearRepeatSmp.close();
        closeTex(defaultWhiteTex);
        if (dummyTlasHandle != 0L) {
            long th = dummyTlasHandle;
            device.encoder().deferDestroy(() -> MetalNative.release(th));
        }
        if (dummyBlasHandle != 0L) {
            long bh = dummyBlasHandle;
            device.encoder().deferDestroy(() -> MetalNative.release(bh));
        }
        if (dummyTriVb != null && !dummyTriVb.isClosed()) {
            dummyTriVb.close();
        }
    }

    private static void closePso(MetalRenderPipeline pso) {
        if (pso != null && !pso.isClosed()) {
            pso.close();
        }
    }
}
