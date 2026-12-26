package dev.iridis.shaderpack.runtime;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.rhodium.backend.MetalBuffer;
import dev.rhodium.backend.MetalCommandEncoder;
import dev.rhodium.backend.MetalDevice;
import dev.rhodium.backend.MetalTexture;
import dev.rhodium.nativebridge.MetalConst;
import dev.iridis.shaderpack.pack.ShaderPack;
import dev.iridis.shaderpack.pack.ShaderProperties;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages Iris/OptiFine shaderpack MRT color buffers ({@code colortex0..15} with ping-pong
 * front/back textures to prevent tile-memory feedback hazards on Apple Silicon), depth buffers
 * ({@code depthtex0..2}), shadow map targets ({@code shadowtex0..1}, {@code shadowcolor0..1}),
 * procedural tileable {@code noisetex}, custom pack PNG textures, and MetalFX intermediate targets.
 */
public final class PackRenderTargets implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("Iridis/PackTargets");
    public static final int MAX_COLOR_TARGETS = 16;

    private final MetalDevice device;
    private final int[] formats = new int[MAX_COLOR_TARGETS];
    private final boolean[] clearEachFrame = new boolean[MAX_COLOR_TARGETS];
    private final float[][] clearColors = new float[MAX_COLOR_TARGETS][4];
    private final boolean[] mipmapEnabled = new boolean[MAX_COLOR_TARGETS];

    private final MetalTexture[] mainTex = new MetalTexture[MAX_COLOR_TARGETS];
    private final MetalTexture[] altTex = new MetalTexture[MAX_COLOR_TARGETS];
    private final boolean[] flipped = new boolean[MAX_COLOR_TARGETS];
    private final boolean[] persistentCleared = new boolean[MAX_COLOR_TARGETS];
    private final boolean[] mipmapDirty = new boolean[MAX_COLOR_TARGETS];

    private MetalTexture depthTex0;
    private MetalTexture depthTex1;
    private int depthMetalFormat = MetalConst.FMT_DEPTH32_FLOAT;
    private MetalTexture shadowDepthTex0;
    private MetalTexture shadowDepthTex1;
    private MetalTexture shadowColorTex0;
    private MetalTexture shadowColorTex1;
    private MetalTexture noiseTex;
    private MetalTexture defaultNormalTex;
    private MetalTexture defaultSpecularTex;
    private MetalTexture defaultWhiteTex;
    private MetalTexture upscaleInputTex;
    private MetalTexture motionVecTex;
    private MetalTexture reactiveMaskTex;
    private MetalTexture fgWorldColorTex;
    private final Map<String, MetalTexture> customTextures = new LinkedHashMap<>();
    private final Map<String, MetalTexture> stageCustomTextures = new LinkedHashMap<>();
    private final Set<String> atlasAliasSamplers = new HashSet<>();

    private static final class CustomImageSlot {
        final ShaderProperties.CustomImageDecl decl;
        MetalTexture texture;
        boolean clearedOnce;

        CustomImageSlot(ShaderProperties.CustomImageDecl decl, MetalTexture texture) {
            this.decl = decl;
            this.texture = texture;
        }
    }

    private final Map<String, CustomImageSlot> customImages = new LinkedHashMap<>();
    private final Map<String, CustomImageSlot> customImagesByAnyName = new LinkedHashMap<>();
    private final Map<Integer, MetalBuffer> ssboBuffers = new LinkedHashMap<>();
    private final Map<Integer, Boolean> ssboClearEachFrame = new LinkedHashMap<>();
    private final Set<Integer> ssboClearedOnce = new HashSet<>();

    private int width;
    private int height;
    private int shadowResolution = 1024;
    private int noiseResolution = 256;
    private boolean shadowClearedOnce;
    private int storageUsageMask;

    public PackRenderTargets(
        MetalDevice device,
        Map<Integer, Integer> formatOverrides,
        Map<Integer, Boolean> clearOverrides,
        Map<Integer, float[]> clearColorOverrides,
        Map<Integer, Boolean> mipmapOverrides,
        int shadowResolution
    ) {
        this(device, formatOverrides, clearOverrides, clearColorOverrides, mipmapOverrides, shadowResolution, 256);
    }

    public PackRenderTargets(
        MetalDevice device,
        Map<Integer, Integer> formatOverrides,
        Map<Integer, Boolean> clearOverrides,
        Map<Integer, float[]> clearColorOverrides,
        Map<Integer, Boolean> mipmapOverrides,
        int shadowResolution,
        int noiseResolution
    ) {
        this.device = device;
        this.shadowResolution = Math.max(256, shadowResolution);
        this.noiseResolution = Math.clamp(noiseResolution, 16, 1024);
        Arrays.fill(formats, MetalConst.FMT_RGBA8_UNORM);
        Arrays.fill(clearEachFrame, true);

        // OptiFine/Iris default clear colors: colortex0..1 alpha=1 (sky), colortex2+ alpha=0.
        for (int i = 0; i < MAX_COLOR_TARGETS; i++) {
            clearColors[i][0] = 0f;
            clearColors[i][1] = 0f;
            clearColors[i][2] = 0f;
            clearColors[i][3] = i < 2 ? 1f : 0f;
        }
        if (formatOverrides != null) {
            formatOverrides.forEach((k, v) -> { if (k >= 0 && k < MAX_COLOR_TARGETS) formats[k] = v; });
        }
        if (clearOverrides != null) {
            clearOverrides.forEach((k, v) -> { if (k >= 0 && k < MAX_COLOR_TARGETS) clearEachFrame[k] = v; });
        }
        if (clearColorOverrides != null) {
            clearColorOverrides.forEach((k, v) -> {
                if (k >= 0 && k < MAX_COLOR_TARGETS && v.length == 4) {
                    System.arraycopy(v, 0, clearColors[k], 0, 4);
                }
            });
        }
        if (mipmapOverrides != null) {
            mipmapOverrides.forEach((k, v) -> { if (k >= 0 && k < MAX_COLOR_TARGETS) mipmapEnabled[k] = v; });
        }
    }

    public void ensureSize(int newWidth, int newHeight) {
        ensureSize(newWidth, newHeight, depthMetalFormat);
    }

    public void ensureSize(int newWidth, int newHeight, int desiredDepthFormat) {
        int w = Math.max(1, newWidth);
        int h = Math.max(1, newHeight);
        int dFmt = desiredDepthFormat != MetalConst.FMT_INVALID ? desiredDepthFormat : MetalConst.FMT_DEPTH32_FLOAT;
        if (w == width && h == height && depthTex0 != null && dFmt == depthMetalFormat) {
            return;
        }
        closeScreenTargets();
        this.width = w;
        this.height = h;
        this.depthMetalFormat = dFmt;

        GpuFormat rpDepthFmt = dFmt == MetalConst.FMT_DEPTH32_STENCIL8 ? GpuFormat.D32_FLOAT_S8_UINT : GpuFormat.D32_FLOAT;
        int depthUsage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET;
        this.depthTex0 = device.createExtendedTexture(
            "iridis_depthtex0", rpDepthFmt, dFmt, w, h, 1, 1, MetalConst.TEX_2D, depthUsage
        );
        this.depthTex1 = device.createExtendedTexture(
            "iridis_depthtex1", rpDepthFmt, dFmt, w, h, 1, 1, MetalConst.TEX_2D, depthUsage
        );
        if (shadowDepthTex0 == null) {
            this.shadowDepthTex0 = device.createExtendedTexture(
                "iridis_shadowtex0", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT,
                shadowResolution, shadowResolution, 1, 1, MetalConst.TEX_2D, depthUsage
            );
            this.shadowDepthTex1 = device.createExtendedTexture(
                "iridis_shadowtex1", GpuFormat.D32_FLOAT, MetalConst.FMT_DEPTH32_FLOAT,
                shadowResolution, shadowResolution, 1, 1, MetalConst.TEX_2D, depthUsage
            );
            this.shadowColorTex0 = device.createExtendedTexture(
                "iridis_shadowcolor0", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM,
                shadowResolution, shadowResolution, 1, 1, MetalConst.TEX_2D,
                MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
            );
            this.shadowColorTex1 = device.createExtendedTexture(
                "iridis_shadowcolor1", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM,
                shadowResolution, shadowResolution, 1, 1, MetalConst.TEX_2D,
                MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
            );
            this.shadowClearedOnce = false;
        }
        if (noiseTex == null) {
            this.noiseTex = createProceduralNoiseTexture(noiseResolution);
        }
        if (defaultNormalTex == null) {
            this.defaultNormalTex = createSolid1x1("iridis_default_normal", 128, 128, 255, 255);
            this.defaultSpecularTex = createSolid1x1("iridis_default_specular", 0, 0, 0, 0);
            this.defaultWhiteTex = createSolid1x1("iridis_default_white", 255, 255, 255, 255);
        }
        resizeRelativeCustomImages(w, h);
    }

    /** Allocates Iris {@code image.<name>} 1D/2D/3D storage textures and {@code bufferObject.<N>} SSBOs. */
    public void allocateCustomImagesAndBuffers(ShaderProperties activeProps) {
        if (activeProps == null) return;
        for (ShaderProperties.CustomImageDecl decl : activeProps.customImages().values()) {
            MetalTexture tex = createCustomStorageTexture(decl);
            CustomImageSlot slot = new CustomImageSlot(decl, tex);
            customImages.put(decl.imageName(), slot);
            customImagesByAnyName.put(decl.imageName(), slot);
            if (decl.hasSampler()) {
                customImagesByAnyName.put(decl.samplerName(), slot);
            }
        }
        for (ShaderProperties.BufferObjectDecl bo : activeProps.bufferObjects().values()) {
            long bytes = Math.max(16L, bo.sizeBytes());
            MetalBuffer buf = (MetalBuffer) device.createBuffer(
                () -> "iridis_ssbo_" + bo.index(),
                GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_UNIFORM,
                bytes
            );
            ssboBuffers.put(bo.index(), buf);
            ssboClearEachFrame.put(bo.index(), bo.clearEachFrame());
        }
        if (!customImages.isEmpty() || !ssboBuffers.isEmpty()) {
            LOGGER.info(
                "Allocated {} custom storage image(s) and {} SSBO buffer(s)",
                customImages.size(), ssboBuffers.size()
            );
        }
    }

    private MetalTexture createCustomStorageTexture(ShaderProperties.CustomImageDecl decl) {
        int texType = switch (decl.dimensions()) {
            case 1 -> MetalConst.TEX_1D;
            case 3 -> MetalConst.TEX_3D;
            default -> MetalConst.TEX_2D;
        };
        int w, h, d;
        if (decl.dimensions() == 1) {
            w = decl.relative() ? Math.max(1, Math.round(Math.max(1, width) * decl.relScaleX())) : decl.sizeX();
            h = 1;
            d = 1;
        } else if (decl.dimensions() == 3) {
            w = decl.sizeX();
            h = decl.sizeY();
            d = decl.sizeZ();
        } else {
            w = decl.relative() ? Math.max(1, Math.round(Math.max(1, width) * decl.relScaleX())) : decl.sizeX();
            h = decl.relative() ? Math.max(1, Math.round(Math.max(1, height) * decl.relScaleY())) : decl.sizeY();
            d = 1;
        }
        int usage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_STORAGE;
        return device.createExtendedTexture(
            "iridis_img_" + decl.imageName(), GpuFormat.RGBA8_UNORM, decl.metalFormat(),
            w, h, d, 1, texType, usage
        );
    }

    private void resizeRelativeCustomImages(int newW, int newH) {
        if (customImages.isEmpty()) return;
        for (CustomImageSlot slot : customImages.values()) {
            if (!slot.decl.relative()) continue;
            int targetW = Math.max(1, Math.round(newW * slot.decl.relScaleX()));
            int targetH = slot.decl.dimensions() == 1 ? 1 : Math.max(1, Math.round(newH * slot.decl.relScaleY()));
            if (slot.texture != null && slot.texture.getWidth(0) == targetW && slot.texture.getHeight(0) == targetH) {
                continue;
            }
            if (slot.texture != null) {
                slot.texture.close();
            }
            slot.texture = createCustomStorageTexture(slot.decl);
            slot.clearedOnce = false;
        }
    }

    /**
     * Zero-clears newly allocated persistent custom images/SSBOs once and clears every resource
     * declared with {@code clear = true} at the start of each frame directly on the GPU.
     */
    public void clearPerFrameCustomResources(MetalCommandEncoder encoder) {
        for (CustomImageSlot slot : customImages.values()) {
            if (slot.texture != null && (!slot.clearedOnce || slot.decl.clearEachFrame())) {
                encoder.clearStorageTexture(slot.texture);
                slot.clearedOnce = true;
            }
        }
        for (var entry : ssboBuffers.entrySet()) {
            int idx = entry.getKey();
            MetalBuffer buf = entry.getValue();
            boolean perFrame = Boolean.TRUE.equals(ssboClearEachFrame.get(idx));
            if (buf != null && (!ssboClearedOnce.contains(idx) || perFrame)) {
                encoder.fillBufferZero(buf, 0L, buf.size());
                ssboClearedOnce.add(idx);
            }
        }
    }

    public MetalTexture customImageByName(String name) {
        CustomImageSlot slot = customImagesByAnyName.get(name);
        return slot != null ? slot.texture : null;
    }

    public ShaderProperties.CustomImageDecl customImageDecl(String name) {
        CustomImageSlot slot = customImagesByAnyName.get(name);
        return slot != null ? slot.decl : null;
    }

    public MetalBuffer ssboBuffer(int irisIndex) {
        MetalBuffer existing = ssboBuffers.get(irisIndex);
        if (existing != null) return existing;
        // Lazy zero-initialized fallback if a shader references an undeclared SSBO slot.
        MetalBuffer fallback = (MetalBuffer) device.createBuffer(
            () -> "iridis_ssbo_fallback_" + irisIndex,
            GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_UNIFORM,
            4096L
        );
        MemoryUtil.memSet(fallback.contentsAddress(), 0, 4096L);
        ssboBuffers.put(irisIndex, fallback);
        ssboClearedOnce.add(irisIndex);
        return fallback;
    }

    public int customImageCount() { return customImages.size(); }
    public int ssboCount() { return ssboBuffers.size(); }

    /**
     * Loads custom PNG textures declared in evaluated {@code shaders.properties}:
     * {@code texture.noise = ...}, stage-scoped {@code texture.<stage>.<name> = ...}
     * (e.g. {@code texture.deferred.colortex3}, {@code texture.gbuffers.gaux4}), and
     * Iris {@code customTexture.<name> = ...}.
     */
    public void loadCustomTextures(ShaderPack pack) {
        loadCustomTextures(pack, pack != null ? pack.properties() : null);
    }

    public void loadCustomTextures(ShaderPack pack, dev.iridis.shaderpack.pack.ShaderProperties activeProps) {
        if (pack == null || activeProps == null) return;
        Map<String, MetalTexture> uploadedByPath = new LinkedHashMap<>();
        for (var e : activeProps.rawProperties().entrySet()) {
            String key = e.getKey();
            String pathToken = e.getValue().strip().split("\\s+")[0];
            if (pathToken.isEmpty()) continue;

            if (key.equals("texture.noise")) {
                byte[] data = pack.findBinaryAsset(pathToken);
                if (data != null && pathToken.toLowerCase().endsWith(".png")) {
                    MetalTexture uploaded = uploadPngTexture("iridis_custom_noise", data);
                    if (uploaded != null) {
                        if (this.noiseTex != null) this.noiseTex.close();
                        this.noiseTex = uploaded;
                    }
                }
                continue;
            }
            if (key.startsWith("customTexture.")) {
                String samplerName = key.substring("customTexture.".length()).strip();
                if (pathToken.contains("textures/atlas/blocks.png")) {
                    atlasAliasSamplers.add(samplerName);
                    continue;
                }
                MetalTexture tex = loadOrReusePng(pack, uploadedByPath, samplerName, pathToken);
                if (tex != null) customTextures.put(samplerName, tex);
                continue;
            }
            if (!key.startsWith("texture.")) continue;
            String[] parts = key.split("\\.");
            if (parts.length < 3) continue;
            String stage = parts[1].strip().toLowerCase();
            String samplerName = parts[parts.length - 1].strip();
            MetalTexture tex = loadOrReusePng(pack, uploadedByPath, stage + "_" + samplerName, pathToken);
            if (tex != null) {
                stageCustomTextures.put(stage + "." + samplerName, tex);
                int colIdx = dev.iridis.shaderpack.pack.ShaderDirectives.parseColortexIndex(samplerName);
                if (colIdx >= 0) {
                    stageCustomTextures.put(stage + ".colortex" + colIdx, tex);
                } else {
                    // Non-colortex names also register globally so any stage referencing them finds them.
                    customTextures.putIfAbsent(samplerName, tex);
                }
            }
        }
    }

    private MetalTexture loadOrReusePng(
        ShaderPack pack, Map<String, MetalTexture> cache, String label, String pathToken
    ) {
        if (!pathToken.toLowerCase().endsWith(".png")) return null;
        MetalTexture existing = cache.get(pathToken);
        if (existing != null) return existing;
        byte[] data = pack.findBinaryAsset(pathToken);
        if (data == null) return null;
        MetalTexture uploaded = uploadPngTexture("iridis_custom_" + label, data);
        if (uploaded != null) cache.put(pathToken, uploaded);
        return uploaded;
    }

    public MetalTexture customTexture(String samplerName) {
        return customTextures.get(samplerName);
    }

    public MetalTexture stageCustomTexture(dev.iridis.shaderpack.pack.ShaderStage.Phase phase, String samplerName) {
        if (phase != null) {
            int colIdx = dev.iridis.shaderpack.pack.ShaderDirectives.parseColortexIndex(samplerName);
            String stageKey = switch (phase) {
                case SETUP, BEGIN, SHADOW, SHADOW_COMPUTE -> "shadow";
                case GBUFFERS -> "gbuffers";
                case PREPARE -> "prepare";
                case DEFERRED -> "deferred";
                case COMPOSITE, FINAL -> "composite";
            };
            MetalTexture exact = lookupStageCustom(stageKey, samplerName, colIdx);
            if (exact != null) return exact;
            // OptiFine/Iris applies texture.gbuffers.* bindings to shadow passes too (e.g. water caustics in gaux4).
            if (phase == dev.iridis.shaderpack.pack.ShaderStage.Phase.SHADOW) {
                MetalTexture gbuf = lookupStageCustom("gbuffers", samplerName, colIdx);
                if (gbuf != null) return gbuf;
            }
        }
        return customTextures.get(samplerName);
    }

    private MetalTexture lookupStageCustom(String stageKey, String samplerName, int colIdx) {
        MetalTexture exact = stageCustomTextures.get(stageKey + "." + samplerName);
        if (exact != null) return exact;
        if (colIdx >= 0) {
            return stageCustomTextures.get(stageKey + ".colortex" + colIdx);
        }
        return null;
    }

    public boolean isAtlasAlias(String samplerName) {
        return atlasAliasSamplers.contains(samplerName);
    }

    /**
     * Enables {@code MTLTextureUsageShaderWrite} ONLY on specific {@code colortex[i]} targets
     * bound as {@code colorimg*} storage images, preserving Apple Silicon hardware lossless
     * framebuffer compression (DCC) across every other G-buffer, deferred, and composite target!
     */
    public void setStorageUsageMask(int mask) {
        this.storageUsageMask = mask;
    }

    public void setEnableStorageUsage(boolean enabled) {
        this.storageUsageMask = enabled ? ~0 : 0;
    }

    public MetalTexture upscaleInputTarget(int scaledW, int scaledH) {
        int w = Math.max(1, scaledW);
        int h = Math.max(1, scaledH);
        if (upscaleInputTex != null && upscaleInputTex.getWidth(0) == w && upscaleInputTex.getHeight(0) == h) {
            return upscaleInputTex;
        }
        if (upscaleInputTex != null) {
            upscaleInputTex.close();
        }
        // MTLFXSpatialScaler reads colorTexture (never writes it) — omitting ShaderWrite keeps DCC active!
        upscaleInputTex = device.createExtendedTexture(
            "iridis_mfx_in", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
        );
        return upscaleInputTex;
    }

    /** Lazily allocated RG16F per-pixel motion vector buffer for Hardware MetalFX Temporal scaling. */
    public MetalTexture motionVectorTarget(int w, int h) {
        if (motionVecTex != null && motionVecTex.getWidth(0) == w && motionVecTex.getHeight(0) == h) {
            return motionVecTex;
        }
        if (motionVecTex != null) {
            motionVecTex.close();
        }
        motionVecTex = device.createExtendedTexture(
            "iridis_mfx_motion", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RG16_FLOAT, w, h, 1, 1,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
        );
        return motionVecTex;
    }

    /** Lazily allocated R8Unorm reactive mask buffer preventing hand/water/cloud ghosting in MetalFX Temporal. */
    public MetalTexture reactiveMaskTarget(int w, int h) {
        if (reactiveMaskTex != null && reactiveMaskTex.getWidth(0) == w && reactiveMaskTex.getHeight(0) == h) {
            return reactiveMaskTex;
        }
        if (reactiveMaskTex != null) {
            reactiveMaskTex.close();
        }
        reactiveMaskTex = device.createExtendedTexture(
            "iridis_mfx_reactive", GpuFormat.R8_UNORM, MetalConst.FMT_R8_UNORM, w, h, 1, 1,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
        );
        return reactiveMaskTex;
    }

    /**
     * Lazily allocated full-resolution snapshot of pure 3D world + hand color captured strictly BEFORE
     * Minecraft renders the 2D HUD, enabling Apple's hardware {@code MTLFXFrameInterpolator.uiTexture}
     * decompositor to keep hotbar, crosshair, F3, and chat 100% razor-sharp at 2x cadence.
     */
    public MetalTexture frameGenWorldColorTarget(int fullW, int fullH, int metalFmt) {
        int w = Math.max(1, fullW);
        int h = Math.max(1, fullH);
        if (fgWorldColorTex != null
            && fgWorldColorTex.getWidth(0) == w && fgWorldColorTex.getHeight(0) == h
            && fgWorldColorTex.metalFormat() == metalFmt) {
            return fgWorldColorTex;
        }
        if (fgWorldColorTex != null) {
            fgWorldColorTex.close();
        }
        fgWorldColorTex = device.createExtendedTexture(
            "iridis_fg_world_color", GpuFormat.RGBA8_UNORM, metalFmt, w, h, 1, 1,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
        );
        return fgWorldColorTex;
    }

    public void ensureShadowCleared(MetalCommandEncoder encoder) {
        if (!shadowClearedOnce && shadowDepthTex0 != null && shadowColorTex0 != null) {
            shadowClearedOnce = true;
            encoder.clearDepthTexture(shadowDepthTex0, 1.0);
            if (shadowDepthTex1 != null) encoder.clearDepthTexture(shadowDepthTex1, 1.0);
            encoder.clearColorTexture(shadowColorTex0, new org.joml.Vector4f(1f, 1f, 1f, 1f));
            if (shadowColorTex1 != null) encoder.clearColorTexture(shadowColorTex1, new org.joml.Vector4f(0f, 0f, 0f, 1f));
        }
    }

    public MetalTexture readColorTarget(int index) {
        ensureColorAllocated(index);
        return flipped[index] ? altTex[index] : mainTex[index];
    }

    public MetalTexture writeColorTarget(int index) {
        ensureColorAllocated(index);
        return flipped[index] ? mainTex[index] : altTex[index];
    }

    public boolean isColorAllocated(int index) {
        return index >= 0 && index < MAX_COLOR_TARGETS && mainTex[index] != null;
    }

    public void flipColorTarget(int index) {
        if (index >= 0 && index < MAX_COLOR_TARGETS) {
            flipped[index] = !flipped[index];
        }
    }

    public void resetFlipsForFrame() {
        for (int i = 0; i < MAX_COLOR_TARGETS; i++) {
            // Preserve ping-pong orientation for persistent cross-frame buffers (e.g. TAA history colortex2)
            // so frame N+1 reads the exact texture frame N wrote.
            if (clearEachFrame[i]) {
                flipped[i] = false;
            }
        }
    }

    public boolean needsInitialPersistentClear(int index) {
        return index >= 0 && index < MAX_COLOR_TARGETS && !clearEachFrame[index] && !persistentCleared[index];
    }

    public void markPersistentCleared(int index) {
        if (index >= 0 && index < MAX_COLOR_TARGETS) {
            persistentCleared[index] = true;
        }
    }

    public int formatOf(int index) {
        return (index >= 0 && index < MAX_COLOR_TARGETS) ? formats[index] : MetalConst.FMT_RGBA8_UNORM;
    }

    public boolean shouldClear(int index) {
        return index >= 0 && index < MAX_COLOR_TARGETS && clearEachFrame[index];
    }

    public float[] clearColor(int index) {
        return clearColors[index];
    }

    public boolean mipmapEnabled(int index) {
        return index >= 0 && index < MAX_COLOR_TARGETS && mipmapEnabled[index];
    }

    public void markMipmapDirty(int index) {
        if (index >= 0 && index < MAX_COLOR_TARGETS && mipmapEnabled[index]) {
            mipmapDirty[index] = true;
        }
    }

    /** Generates mipmaps lazily right before a pass that explicitly requests mipmapped sampling of {@code colortex[index]}. */
    public boolean ensureMipmapsIfDirty(MetalCommandEncoder encoder, int index) {
        if (index < 0 || index >= MAX_COLOR_TARGETS || !mipmapEnabled[index] || !mipmapDirty[index]) {
            return false;
        }
        mipmapDirty[index] = false;
        MetalTexture tex = readColorTarget(index);
        if (tex != null && tex.getMipLevels() > 1) {
            encoder.generateMipmaps(tex);
            return true;
        }
        return false;
    }

    public MetalTexture depthTex0() { return depthTex0; }
    public MetalTexture depthTex1() { return depthTex1; }
    public int depthMetalFormat() { return depthMetalFormat; }
    public MetalTexture shadowDepthTex0() { return shadowDepthTex0; }
    public MetalTexture shadowDepthTex1() { return shadowDepthTex1; }
    public MetalTexture shadowColorTex0() { return shadowColorTex0; }
    public MetalTexture shadowColorTex1() { return shadowColorTex1; }
    public int shadowResolution() { return shadowResolution; }
    public MetalTexture noiseTex() { return noiseTex; }
    public MetalTexture defaultNormalTex() { return defaultNormalTex; }
    public MetalTexture defaultSpecularTex() { return defaultSpecularTex; }
    public MetalTexture defaultWhiteTex() { return defaultWhiteTex; }
    public int width() { return width; }
    public int height() { return height; }

    private MetalTexture createSolid1x1(String label, int r, int g, int b, int a) {
        MetalTexture tex = device.createExtendedTexture(
            label, GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, 1, 1, 1, 1,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE
        );
        ByteBuffer px = MemoryUtil.memAlloc(4);
        try {
            px.put((byte) r).put((byte) g).put((byte) b).put((byte) a).flip();
            device.encoder().writeToTexture(tex, px, 0, 0, 0, 0, 1, 1);
        } finally {
            MemoryUtil.memFree(px);
        }
        return tex;
    }

    private void ensureColorAllocated(int index) {
        if (index < 0 || index >= MAX_COLOR_TARGETS) {
            throw new IllegalArgumentException("Color target index out of range: " + index);
        }
        if (width <= 0 || height <= 0) {
            ensureSize(1, 1);
        }
        if (mainTex[index] == null) {
            int mips = mipmapEnabled[index] ? (32 - Integer.numberOfLeadingZeros(Math.max(width, height))) : 1;
            // Omit TEX_USAGE_STORAGE unless this specific colortex index is bound as a colorimg*
            // storage target so Apple Silicon keeps hardware lossless framebuffer compression (DCC) active!
            boolean needsStorage = (storageUsageMask & (1 << index)) != 0;
            int usage = MetalConst.TEX_USAGE_SAMPLE | MetalConst.TEX_USAGE_RENDER_TARGET
                | (needsStorage ? MetalConst.TEX_USAGE_STORAGE : 0);
            mainTex[index] = device.createExtendedTexture(
                "iridis_colortex" + index + "_a", GpuFormat.RGBA8_UNORM, formats[index],
                width, height, 1, mips, MetalConst.TEX_2D, usage
            );
            altTex[index] = device.createExtendedTexture(
                "iridis_colortex" + index + "_b", GpuFormat.RGBA8_UNORM, formats[index],
                width, height, 1, mips, MetalConst.TEX_2D, usage
            );
        }
    }

    private MetalTexture createProceduralNoiseTexture(int size) {
        MetalTexture tex = device.createExtendedTexture(
            "iridis_noisetex", GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, size, size, 1, 1,
            MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE
        );
        ByteBuffer pixels = MemoryUtil.memAlloc(size * size * 4);
        try {
            // Deterministic hash-based tileable RGBA noise (R/G fine white noise, B/A smoothed value noise)
            int[] base = new int[size * size];
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    int h = hash2(x, y, 0x9E3779B9);
                    base[y * size + x] = h & 0xFF;
                }
            }
            for (int y = 0; y < size; y++) {
                int ym1 = (y - 1 + size) % size;
                int yp1 = (y + 1) % size;
                for (int x = 0; x < size; x++) {
                    int xm1 = (x - 1 + size) % size;
                    int xp1 = (x + 1) % size;
                    int r = base[y * size + x];
                    int g = hash2(x, y, 0x85EBCA6B) & 0xFF;
                    int b = (base[ym1 * size + xm1] + base[ym1 * size + x] + base[ym1 * size + xp1]
                        + base[y * size + xm1] + base[y * size + x] * 2 + base[y * size + xp1]
                        + base[yp1 * size + xm1] + base[yp1 * size + x] + base[yp1 * size + xp1]) / 10;
                    int a = hash2(x, y, 0xC2B2AE35) & 0xFF;
                    pixels.put((byte) r).put((byte) g).put((byte) b).put((byte) a);
                }
            }
            pixels.flip();
            device.encoder().writeToTexture(tex, pixels, 0, 0, 0, 0, size, size);
        } finally {
            MemoryUtil.memFree(pixels);
        }
        return tex;
    }

    private static int hash2(int x, int y, int seed) {
        int h = x * 374761393 + y * 668265263 + seed;
        h = (h ^ (h >>> 13)) * 1274126177;
        return h ^ (h >>> 16);
    }

    private MetalTexture uploadPngTexture(String label, byte[] pngBytes) {
        if (pngBytes == null || pngBytes.length == 0) return null;
        ByteBuffer encoded = MemoryUtil.memAlloc(pngBytes.length);
        ByteBuffer decoded = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            encoded.put(pngBytes).flip();
            IntBuffer wBuf = stack.mallocInt(1);
            IntBuffer hBuf = stack.mallocInt(1);
            IntBuffer compBuf = stack.mallocInt(1);
            STBImage.stbi_set_flip_vertically_on_load(false);
            decoded = STBImage.stbi_load_from_memory(encoded, wBuf, hBuf, compBuf, 4);
            if (decoded == null) {
                LOGGER.warn("Failed to decode custom texture '{}' via STBImage: {}", label, STBImage.stbi_failure_reason());
                return null;
            }
            int w = Math.max(1, wBuf.get(0));
            int h = Math.max(1, hBuf.get(0));
            MetalTexture tex = device.createExtendedTexture(
                label, GpuFormat.RGBA8_UNORM, MetalConst.FMT_RGBA8_UNORM, w, h, 1, 1,
                MetalConst.TEX_2D, MetalConst.TEX_USAGE_SAMPLE
            );
            device.encoder().writeToTexture(tex, decoded, 0, 0, 0, 0, w, h);
            LOGGER.info("Loaded custom pack texture '{}' ({}x{})", label, w, h);
            return tex;
        } catch (Throwable t) {
            LOGGER.warn("Failed to upload custom texture '{}': {}", label, t.getMessage());
            return null;
        } finally {
            if (decoded != null) STBImage.stbi_image_free(decoded);
            MemoryUtil.memFree(encoded);
        }
    }

    private void closeScreenTargets() {
        for (int i = 0; i < MAX_COLOR_TARGETS; i++) {
            if (mainTex[i] != null) { mainTex[i].close(); mainTex[i] = null; }
            if (altTex[i] != null) { altTex[i].close(); altTex[i] = null; }
            flipped[i] = false;
            persistentCleared[i] = false;
            mipmapDirty[i] = false;
        }
        if (depthTex0 != null) { depthTex0.close(); depthTex0 = null; }
        if (depthTex1 != null) { depthTex1.close(); depthTex1 = null; }
        if (upscaleInputTex != null) { upscaleInputTex.close(); upscaleInputTex = null; }
        if (motionVecTex != null) { motionVecTex.close(); motionVecTex = null; }
        if (reactiveMaskTex != null) { reactiveMaskTex.close(); reactiveMaskTex = null; }
        if (fgWorldColorTex != null) { fgWorldColorTex.close(); fgWorldColorTex = null; }
    }

    @Override
    public void close() {
        closeScreenTargets();
        if (shadowDepthTex0 != null) { shadowDepthTex0.close(); shadowDepthTex0 = null; }
        if (shadowDepthTex1 != null) { shadowDepthTex1.close(); shadowDepthTex1 = null; }
        if (shadowColorTex0 != null) { shadowColorTex0.close(); shadowColorTex0 = null; }
        if (shadowColorTex1 != null) { shadowColorTex1.close(); shadowColorTex1 = null; }
        if (noiseTex != null) { noiseTex.close(); noiseTex = null; }
        if (defaultNormalTex != null) { defaultNormalTex.close(); defaultNormalTex = null; }
        if (defaultSpecularTex != null) { defaultSpecularTex.close(); defaultSpecularTex = null; }
        if (defaultWhiteTex != null) { defaultWhiteTex.close(); defaultWhiteTex = null; }
        if (upscaleInputTex != null) { upscaleInputTex.close(); upscaleInputTex = null; }
        if (motionVecTex != null) { motionVecTex.close(); motionVecTex = null; }
        if (reactiveMaskTex != null) { reactiveMaskTex.close(); reactiveMaskTex = null; }
        java.util.Set<MetalTexture> uniqueCustom = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        uniqueCustom.addAll(customTextures.values());
        uniqueCustom.addAll(stageCustomTextures.values());
        for (MetalTexture ct : uniqueCustom) {
            ct.close();
        }
        customTextures.clear();
        stageCustomTextures.clear();
        atlasAliasSamplers.clear();
        for (CustomImageSlot slot : customImages.values()) {
            if (slot.texture != null) slot.texture.close();
        }
        customImages.clear();
        customImagesByAnyName.clear();
        for (MetalBuffer buf : ssboBuffers.values()) {
            if (buf != null) buf.close();
        }
        ssboBuffers.clear();
        ssboClearEachFrame.clear();
        ssboClearedOnce.clear();
    }
}
