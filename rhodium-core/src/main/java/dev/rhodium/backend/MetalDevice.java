package dev.rhodium.backend;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.device.DeviceType;
import com.mojang.renderpearl.api.device.HintsAndWorkarounds;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.GpuSurfaceBackend;
import dev.rhodium.RhodiumCoreMod;
import dev.rhodium.nativebridge.MetalConst;
import dev.rhodium.nativebridge.MetalNative;
import dev.rhodium.upscale.MetalFxUpscaler;
import dev.rhodium.upscale.RenderScaleController;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryUtil;

/**
 * Native Apple Metal implementation of Minecraft 26.4's {@link GpuDeviceBackend}.
 * Also exposes extended Apple Silicon capabilities (MetalFX, compute pipelines, comparison
 * samplers, extended MRT/3D/storage textures, dynamic resolution) for shaderpack mods (e.g. Iridis).
 */
public final class MetalDevice implements GpuDeviceBackend, AutoCloseable {
    private final long context;
    private final boolean debugging;
    private final int appleGpuFamily;
    private final boolean unifiedMemory;
    private final boolean supportsMetalFX;
    private final boolean supportsMetalFxTemporal;
    private final boolean supportsMetalFxFrameGen;
    private final boolean metal4Active;
    private final boolean supportsMetal4;
    private final boolean hasResidencySet;
    private final boolean supportsRaytracing;
    private final boolean supportsMetalFxDenoiser;
    private final DeviceInfo deviceInfo;
    private final MetalCommandEncoder encoder;
    private final MetalFxUpscaler upscaler;
    private final RenderScaleController scaleController = new RenderScaleController();

    public interface DrawInterceptor {
        boolean onDraw(
            MetalRenderPass pass,
            boolean indexed,
            int count,
            int instanceCount,
            int firstIndexOrVertex,
            int vertexOffset,
            int firstInstance
        );
    }

    private final Int2LongOpenHashMap depthStateCache = new Int2LongOpenHashMap();
    private final Map<TexelViewKey, CachedTexelView> texelViews = new HashMap<>();
    private volatile DrawInterceptor drawInterceptor;
    private volatile MetalSurface activeSurface;
    private volatile boolean binaryArchiveLoaded;

    private record TexelViewKey(long bufferHandle, long offset, long length, int format) {}
    private record CachedTexelView(long handle, long lastUsedSubmit) {}

    public MetalDevice(long context, boolean debugging) {
        this.context = context;
        this.debugging = debugging;

        String gpuName = MetalNative.contextDeviceName(context);
        long[] limits = MetalNative.contextLimits(context);
        long maxBufferLen = limits[0];
        int maxTexSize = (int) Math.min(Integer.MAX_VALUE, limits[1]);
        this.unifiedMemory = limits[2] != 0L;
        this.appleGpuFamily = (int) limits[3];
        long caps = limits[5];
        this.supportsMetalFX = (caps & (1L << 0)) != 0L;
        this.supportsMetalFxTemporal = (caps & (1L << 1)) != 0L;
        this.supportsMetalFxFrameGen = (caps & (1L << 2)) != 0L;
        this.metal4Active = (caps & (1L << 3)) != 0L;
        this.supportsMetal4 = (caps & (1L << 4)) != 0L;
        this.hasResidencySet = (caps & (1L << 5)) != 0L;
        this.supportsRaytracing = (caps & (1L << 6)) != 0L;
        this.supportsMetalFxDenoiser = (caps & (1L << 7)) != 0L;

        Set<String> extensions = new LinkedHashSet<>();
        extensions.add("MTLGPUFamilyApple" + appleGpuFamily);
        extensions.add(unifiedMemory ? "AppleUnifiedMemory" : "DiscreteMemory");
        if (metal4Active) {
            extensions.add("Metal4");
            if (hasResidencySet) {
                extensions.add("MTLResidencySet");
            }
        }
        if (supportsMetalFX) {
            extensions.add(metal4Active ? "Metal4FX" : "MetalFX");
        }
        if (supportsMetalFxTemporal) {
            extensions.add("MetalFXTemporal");
        }
        if (supportsMetalFxFrameGen) {
            extensions.add("MetalFXFrameGen");
        }
        if (supportsRaytracing) {
            extensions.add("AppleMetalRayTracing");
        }
        if (supportsMetalFxDenoiser) {
            extensions.add("MetalFXDenoiser");
        }
        extensions.add("RhodiumCoreNativeMetal");

        this.deviceInfo = new DeviceInfo(
            gpuName,
            "Apple",
            (metal4Active ? "4.0" : "3.2") + " (Rhodium Core / Apple" + appleGpuFamily + ")",
            true, // Z range [0, 1]
            "Metal",
            1.0F,
            new DeviceLimits(
                16,               // maxAnisotropy
                256,              // minUniformOffsetAlignment
                maxTexSize,       // maxTextureSize
                maxBufferLen,     // maxMemoryAllocationSize
                65536,            // maxMultiDrawDirectInterleavedDrawCount
                65536,            // maxDrawIndirectDrawCount
                128 * 1024 * 1024 // maxTexelBufferElements
            ),
            new DeviceFeatures(
                false, // dxgiSurface
                true,  // wireframeFillMode
                true,  // shaderDrawParameters
                true,  // multiDrawDirectInterleaved
                false, // multiDrawDirectSeparate
                true,  // multiDrawIndirect (native Metal loop in single FFM call)
                true,  // drawIndirect
                true,  // nonZeroFirstInstance
                true   // persistentMapping (Apple Silicon UMA)
            ),
            extensions,
            new HintsAndWorkarounds(
                false, // writeToBufferIsSlow
                false, // anisotropyHasKnownIssues
                true,  // isExplicitDepthRequired (Apple Silicon TBDR invariance)
                false  // multiDrawIndirectHasKnownIssues
            ),
            unifiedMemory ? DeviceType.INTEGRATED : DeviceType.DISCRETE
        );

        this.encoder = new MetalCommandEncoder(this);
        this.upscaler = new MetalFxUpscaler(context);
        java.nio.file.Path cacheDir = RhodiumCoreMod.cacheDir();
        if (cacheDir != null && RhodiumCoreMod.config().binaryArchiveCache()) {
            String archiveName = (metal4Active ? "metal4-pipelines-apple" : "metal-pipelines-apple")
                + appleGpuFamily + ".metallib";
            java.nio.file.Path archivePath = cacheDir.resolve(archiveName);
            if (openBinaryArchive(archivePath)) {
                RhodiumCoreMod.LOGGER.info(
                    "Opened persistent Apple {} binary archive: {}",
                    metal4Active ? "Metal 4" : "Metal 3.2",
                    archivePath.getFileName()
                );
            }
        }
        RhodiumCoreMod.setActiveDevice(this);
    }

    public long context() { return context; }
    public int appleGpuFamily() { return appleGpuFamily; }
    public boolean hasUnifiedMemory() { return unifiedMemory; }
    public boolean isMetal4Active() { return metal4Active; }
    public boolean supportsMetal4() { return supportsMetal4; }
    public boolean hasResidencySet() { return hasResidencySet; }
    public long residencyAllocationCount() { return MetalNative.contextResidencyCount(context); }
    public String metalVersionLabel() { return metal4Active ? "Metal 4.0" : "Metal 3.2"; }
    public boolean supportsMetalFX() { return supportsMetalFX; }
    public boolean supportsMetalFxTemporal() { return supportsMetalFxTemporal; }
    public boolean supportsMetalFxFrameGen() { return supportsMetalFxFrameGen; }
    public boolean supportsRaytracing() { return supportsRaytracing; }
    public boolean supportsMetalFxDenoiser() { return supportsMetalFxDenoiser; }
    public MetalCommandEncoder encoder() { return encoder; }
    public MetalFxUpscaler upscaler() { return upscaler; }
    public RenderScaleController scaleController() { return scaleController; }
    public DrawInterceptor drawInterceptor() { return drawInterceptor; }
    public void setDrawInterceptor(DrawInterceptor interceptor) { this.drawInterceptor = interceptor; }
    public MetalSurface activeSurface() { return activeSurface; }
    void setActiveSurface(MetalSurface surface) { this.activeSurface = surface; }

    public boolean isBinaryArchiveLoaded() { return binaryArchiveLoaded; }

    /** Opens (or creates) a persistent Apple Metal {@code MTLBinaryArchive} for instant PSO reloads. */
    public synchronized boolean openBinaryArchive(java.nio.file.Path archivePath) {
        if (archivePath == null) return false;
        boolean ok = MetalNative.binaryArchiveOpen(context, archivePath.toAbsolutePath().toString());
        this.binaryArchiveLoaded = ok;
        return ok;
    }

    /** Persists newly compiled Metal PSOs into the binary archive on disk (atomic replace). */
    public boolean saveBinaryArchive() {
        if (!binaryArchiveLoaded) return false;
        return MetalNative.binaryArchiveSave(context);
    }

    /** Persists newly compiled Metal PSOs asynchronously on a daemon thread without stalling gameplay. */
    public void saveBinaryArchiveAsync() {
        if (!binaryArchiveLoaded) return;
        Thread t = new Thread(() -> {
            try {
                MetalNative.binaryArchiveSave(context);
            } catch (Throwable ignored) {}
        }, "rhodium-binary-archive-save");
        t.setDaemon(true);
        t.start();
    }

    public synchronized long depthState(int compareFunc, boolean writeEnabled) {
        int key = (compareFunc << 1) | (writeEnabled ? 1 : 0);
        if (depthStateCache.containsKey(key)) {
            return depthStateCache.get(key);
        }
        long handle = MetalNative.depthStateCreate(context, compareFunc, writeEnabled);
        if (handle == 0L) {
            throw new IllegalStateException("Failed to create MTLDepthStencilState");
        }
        depthStateCache.put(key, handle);
        return handle;
    }

    public synchronized long acquireTexelBufferView(MetalBuffer buffer, long offset, long length, int format) {
        TexelViewKey key = new TexelViewKey(buffer.handle(), offset, length, format);
        CachedTexelView existing = texelViews.get(key);
        long submit = encoder.currentSubmitIndex();
        if (existing != null) {
            texelViews.put(key, new CachedTexelView(existing.handle(), submit));
            return existing.handle();
        }
        long handle = MetalNative.textureBufferView(buffer.handle(), offset, length, format);
        if (handle == 0L) {
            throw new IllegalStateException("Failed to create texel buffer texture view");
        }
        texelViews.put(key, new CachedTexelView(handle, submit));
        return handle;
    }

    public synchronized void reclaimTexelViews(long completedSubmit) {
        var it = texelViews.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getValue().lastUsedSubmit() + 4 < completedSubmit) {
                MetalNative.release(entry.getValue().handle());
                it.remove();
            }
        }
    }

    // ---- Extended Creation Helpers for Shaderpack Mods ----

    public MetalTexture createExtendedTexture(
        String label,
        GpuFormat rpFormat,
        int metalFormat,
        int width,
        int height,
        int depthOrLayers,
        int mipLevels,
        int textureType,
        int nativeUsage
    ) {
        int rpUsage = GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST;
        if ((nativeUsage & MetalConst.TEX_USAGE_RENDER_TARGET) != 0) {
            rpUsage |= GpuTexture.USAGE_RENDER_ATTACHMENT;
        }
        return new MetalTexture(
            this, rpUsage, label, rpFormat, metalFormat, width, height, depthOrLayers, mipLevels, textureType, nativeUsage
        );
    }

    public MetalSampler createComparisonSampler(AddressMode addrU, AddressMode addrV, FilterMode filter, int compareFunc) {
        return new MetalSampler(this, addrU, addrV, filter, filter, MetalConst.MIP_NONE, 1, OptionalDouble.of(0.0), compareFunc);
    }

    public MetalSampler createMipSampler(
        AddressMode addrU,
        AddressMode addrV,
        FilterMode minFilter,
        FilterMode magFilter,
        int mipFilter,
        int maxAnisotropy,
        OptionalDouble maxLod
    ) {
        return new MetalSampler(this, addrU, addrV, minFilter, magFilter, mipFilter, maxAnisotropy, maxLod, MetalConst.COMPARE_NONE);
    }

    /** Returns the most recently completed Metal command buffer GPU execution duration in nanoseconds. */
    public long lastGpuTimeNs() {
        return MetalNative.contextLastGpuTimeNs(context);
    }

    // ---- GpuDeviceBackend Implementation ----

    @Override
    public GpuSurfaceBackend createSurface(long windowHandle, BooleanSupplier isIconified, boolean dxgi) {
        return new MetalSurface(this, windowHandle);
    }

    @Override
    public CommandEncoderBackend createCommandEncoder() {
        return encoder;
    }

    @Override
    public GpuSampler createSampler(
        AddressMode addressModeU,
        AddressMode addressModeV,
        FilterMode minFilter,
        FilterMode magFilter,
        int maxAnisotropy,
        OptionalDouble maxLod
    ) {
        return new MetalSampler(this, addressModeU, addressModeV, minFilter, magFilter, maxAnisotropy, maxLod);
    }

    @Override
    public GpuTexture createTexture(
        String label, int usage, GpuFormat format, int width, int height, int depthOrLayers, int mipLevels
    ) {
        int texType;
        if ((usage & GpuTexture.USAGE_CUBEMAP_COMPATIBLE) != 0) {
            texType = MetalConst.TEX_CUBE;
        } else if (depthOrLayers > 1) {
            texType = MetalConst.TEX_2D_ARRAY;
        } else {
            texType = MetalConst.TEX_2D;
        }
        int metalFmt = MetalFormatMapper.toPixelFormat(format);
        // Grant MTLTextureUsageShaderWrite on standard 2D color render attachments so Apple's
        // hardware MetalFX Spatial/Temporal scalers can write directly into Minecraft's mainRenderTarget.
        boolean enableStorage = texType == MetalConst.TEX_2D
            && (usage & GpuTexture.USAGE_RENDER_ATTACHMENT) != 0
            && !format.hasDepthAspect() && !format.hasStencilAspect()
            && (metalFmt == MetalConst.FMT_RGBA8_UNORM || metalFmt == MetalConst.FMT_BGRA8_UNORM
                || metalFmt == MetalConst.FMT_RGBA16_FLOAT || metalFmt == MetalConst.FMT_RG11B10_FLOAT
                || metalFmt == MetalConst.FMT_RGBA16_UNORM);
        int nativeUsage = MetalTexture.toNativeUsage(usage, enableStorage);
        return new MetalTexture(this, usage, label, format, metalFmt, width, height, depthOrLayers, mipLevels, texType, nativeUsage);
    }

    @Override
    public GpuTextureView createTextureView(GpuTexture texture, int baseMipLevel, int mipLevels) {
        return new MetalTextureView(this, (MetalTexture) texture, baseMipLevel, mipLevels);
    }

    @Override
    public GpuBuffer createBuffer(Supplier<String> label, int usage, long size) {
        long handle = MetalNative.bufferCreate(context, size, false);
        if (handle == 0L) {
            throw new IllegalStateException("Failed to allocate Metal buffer of " + size + " bytes");
        }
        if (debugging && label != null) {
            MetalNative.setLabel(handle, label.get());
        }
        return new MetalBuffer(this, handle, usage, size);
    }

    @Override
    public GpuBuffer createBuffer(Supplier<String> label, int usage, ByteBuffer data) {
        int len = data.remaining();
        MetalBuffer buffer = (MetalBuffer) createBuffer(label, usage, len);
        if (len > 0) {
            if (data.isDirect()) {
                MemoryUtil.memCopy(MemoryUtil.memAddress(data), buffer.contentsAddress(), len);
            } else {
                ByteBuffer dst = MemoryUtil.memByteBuffer(buffer.contentsAddress(), len);
                dst.put(data.duplicate());
            }
        }
        return buffer;
    }

    @Override
    public List<String> getLastDebugMessages() {
        return List.of();
    }

    @Override
    public boolean isDebuggingEnabled() {
        return debugging;
    }

    @Override
    public BackendRenderPipeline.Pending compilePipeline(CompiledRenderPipeline.CreateInfo createInfo) {
        MetalRenderPipeline compiled = MetalRenderPipeline.compile(this, createInfo);
        return () -> compiled;
    }

    @Override
    public void close() {
        if (RhodiumCoreMod.activeDevice() == this) {
            RhodiumCoreMod.setActiveDevice(null);
        }
        saveBinaryArchive();
        encoder.destroy();
        upscaler.close();
        synchronized (this) {
            depthStateCache.values().forEach(MetalNative::release);
            depthStateCache.clear();
            for (CachedTexelView tv : texelViews.values()) {
                MetalNative.release(tv.handle());
            }
            texelViews.clear();
        }
        MetalNative.contextDestroy(context);
    }

    @Override
    public GpuQueryPool createTimestampQueryPool(int size) {
        return new MetalFence.QueryPool(size);
    }

    @Override
    public long getTimestampCalibrationOffset() {
        return 0L;
    }

    @Override
    public DeviceInfo getDeviceInfo() {
        return deviceInfo;
    }
}
